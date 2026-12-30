package com.bento.crm.calendar;

import com.bento.crm.calendar.CalendarDtos.Event;
import com.bento.crm.calendar.CalendarDtos.GoogleStatus;
import com.bento.crm.calendar.CalendarDtos.Guest;
import com.bento.crm.calendar.CalendarEventService.Row;
import com.bento.crm.calendar.GoogleCalendarClient.GoogleException;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Keeps the organization's events and its connected Google calendar in step, both ways.
 *
 * <ul>
 *   <li><b>To Google</b>: an event saved or deleted in Bento is sent right away and, if that fails, again by the
 *       scheduler. Google sends the invitations, updates and cancellations to the guests.</li>
 *   <li><b>From Google</b>: the scheduler reads what changed since its last run (Google's sync token).</li>
 *   <li><b>Both changed</b>: the last write wins. A Bento change not yet sent gives way when Google's copy was changed
 *       after it; otherwise it is sent and replaces Google's.</li>
 *   <li><b>Deleted</b>: on either side, deleted on the other.</li>
 * </ul>
 *
 * Only events are exchanged. Tasks, deadlines, leave and invoices shown on the calendar never leave Bento.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class GoogleSyncService {

    private static final Duration STATE_LIFETIME = Duration.ofMinutes(10);
    /** A first run reads the calendar from this far back. */
    private static final Duration FIRST_RUN_PAST = Duration.ofDays(90);
    private static final int MAX_PAGES = 80;

    private final JdbcTemplate jdbc;
    private final GoogleCalendarClient google;
    private final GoogleCalendarProperties properties;
    private final TokenCipher cipher;
    private final CalendarEventService events;

    private record Account(UUID organizationId, String email, String calendarId, String status, String refreshTokenEnc,
                           String syncToken) {}

    private record Access(String token, Instant expiresAt) {}

    private final Map<UUID, Access> accessTokens = new ConcurrentHashMap<>();
    private final Map<UUID, ReentrantLock> locks = new ConcurrentHashMap<>();

    // ── Connection ──

    public GoogleStatus status(UUID org) {
        Integer pending = jdbc.queryForObject(
                "SELECT count(*) FROM calendar_event WHERE organization_id = ? AND google_pending IS NOT NULL", Integer.class, org);
        return jdbc.query("SELECT * FROM calendar_google_account WHERE organization_id = ?", (rs, i) -> new GoogleStatus(
                        properties.isConfigured(), rs.getString("status"), rs.getString("email"), instant(rs.getTimestamp("connected_at")),
                        instant(rs.getTimestamp("last_sync_at")), (Boolean) rs.getObject("last_sync_ok"), rs.getString("last_sync_error"),
                        pending == null ? 0 : pending), org)
                .stream().findFirst().orElse(new GoogleStatus(properties.isConfigured(), "NONE", null, null, null, null, null, 0));
    }

    /** Google's consent page for this organization, valid ten minutes. */
    public String connectUrl(UUID org, UUID user) {
        requireConfigured();
        String payload = org + "|" + user + "|" + Instant.now().plus(STATE_LIFETIME).getEpochSecond();
        String encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(payload.getBytes(StandardCharsets.UTF_8));
        return google.consentUrl(encoded + "." + cipher.sign(encoded));
    }

    /**
     * Google sent the person back with a code: it is exchanged for the mailbox's tokens, the refresh token is stored
     * encrypted, and a first sync runs.
     */
    public GoogleStatus connect(UUID org, UUID user, String code, String state) {
        requireConfigured();
        if (code == null || code.isBlank() || state == null || !state.contains(".")) {
            throw new IllegalArgumentException("Google did not confirm the connection; start again");
        }
        String encoded = state.substring(0, state.indexOf('.'));
        if (!cipher.verify(encoded, state.substring(state.indexOf('.') + 1))) {
            throw new IllegalArgumentException("This connection request is not valid; start again");
        }
        String[] parts = new String(Base64.getUrlDecoder().decode(encoded), StandardCharsets.UTF_8).split("\\|");
        if (parts.length != 3 || !parts[0].equals(org.toString()) || !parts[1].equals(String.valueOf(user))
                || Instant.now().getEpochSecond() > Long.parseLong(parts[2])) {
            throw new IllegalArgumentException("This connection request has expired; start again");
        }
        GoogleCalendarClient.Tokens tokens;
        try {
            tokens = google.exchange(code);
        } catch (GoogleException e) {
            throw new IllegalArgumentException("Google refused the connection: " + e.getMessage());
        }
        if (tokens.refreshToken() == null) {
            throw new IllegalArgumentException("Google did not allow offline access; remove Bento from the account's connected apps and start again");
        }
        String email = tokens.email() == null ? "Google" : tokens.email().toLowerCase(Locale.ROOT);

        ReentrantLock lock = lock(org);
        lock.lock();
        try {
            String previous = jdbc.query("SELECT email FROM calendar_google_account WHERE organization_id = ?",
                    (rs, i) -> rs.getString(1), org).stream().findFirst().orElse(null);
            if (previous != null && !previous.equals(email)) {
                // Another mailbox: what was in step with the old one is not in this one.
                jdbc.update("UPDATE calendar_event SET google_event_id = NULL, google_etag = NULL, google_updated = NULL,"
                        + " google_link = NULL, google_pending = NULL, google_attempts = 0, google_error = NULL WHERE organization_id = ?", org);
            }
            jdbc.update("""
                    INSERT INTO calendar_google_account (organization_id, email, status, refresh_token_enc, connected_by, connected_at)
                    VALUES (?, ?, 'CONNECTED', ?, ?, now())
                    ON CONFLICT (organization_id) DO UPDATE SET email = EXCLUDED.email, status = 'CONNECTED',
                        refresh_token_enc = EXCLUDED.refresh_token_enc, connected_by = EXCLUDED.connected_by, connected_at = now(),
                        sync_token = NULL, last_sync_at = NULL, last_sync_ok = NULL, last_sync_error = NULL, updated_at = now()
                    """, org, email, cipher.encrypt(tokens.refreshToken()), user);
            accessTokens.put(org, new Access(tokens.accessToken(), Instant.now().plusSeconds(tokens.expiresIn())));
            // Events written in Bento that Google does not have yet and that are not over.
            jdbc.update("UPDATE calendar_event SET google_pending = 'UPSERT', google_attempts = 0, google_error = NULL"
                    + " WHERE organization_id = ? AND deleted_at IS NULL AND google_event_id IS NULL AND ends_at >= now()", org);
        } finally {
            lock.unlock();
        }
        sync(org);
        return status(org);
    }

    /** Forgets the mailbox's tokens. Events stay in Bento and in Google; they just stop following each other. */
    public GoogleStatus disconnect(UUID org) {
        ReentrantLock lock = lock(org);
        lock.lock();
        try {
            Account account = account(org);
            if (account != null && account.refreshTokenEnc() != null) {
                try {
                    google.revoke(cipher.decrypt(account.refreshTokenEnc()));
                } catch (RuntimeException e) {
                    log.warn("Google token of organization {} not revoked: {}", org, e.getMessage());
                }
            }
            jdbc.update("UPDATE calendar_google_account SET status = 'DISCONNECTED', refresh_token_enc = NULL, sync_token = NULL,"
                    + " updated_at = now() WHERE organization_id = ?", org);
            jdbc.update("UPDATE calendar_event SET google_pending = NULL, google_attempts = 0, google_error = NULL"
                    + " WHERE organization_id = ? AND google_pending IS NOT NULL", org);
            accessTokens.remove(org);
        } finally {
            lock.unlock();
        }
        return status(org);
    }

    // ── Sync ──

    @Scheduled(fixedDelayString = "${app.calendar.google.sync-interval-ms:300000}",
            initialDelayString = "${app.calendar.google.sync-initial-delay-ms:90000}")
    public void scheduled() {
        if (!properties.isConfigured()) return;
        for (UUID org : jdbc.query("SELECT organization_id FROM calendar_google_account WHERE status = 'CONNECTED'",
                (rs, i) -> rs.getObject(1, UUID.class))) {
            try {
                sync(org);
            } catch (RuntimeException e) {
                log.warn("Calendar sync of organization {} failed: {}", org, e.getMessage());
            }
        }
    }

    /** Reads what changed on Google, then sends what is waiting in Bento. Does nothing when no mailbox is connected. */
    public void sync(UUID org) {
        ReentrantLock lock = lock(org);
        lock.lock();
        try {
            Account account = account(org);
            if (account == null || !"CONNECTED".equals(account.status()) || !properties.isConfigured()) return;
            try {
                pull(account);
                for (UUID id : jdbc.query("SELECT id FROM calendar_event WHERE organization_id = ? AND google_pending IS NOT NULL"
                        + " AND google_attempts < ? ORDER BY updated_at", (rs, i) -> rs.getObject(1, UUID.class), org,
                        CalendarEventService.MAX_ATTEMPTS)) {
                    push(account, id);
                }
                jdbc.update("UPDATE calendar_google_account SET last_sync_at = now(), last_sync_ok = TRUE, last_sync_error = NULL,"
                        + " updated_at = now() WHERE organization_id = ?", org);
            } catch (RuntimeException e) {
                jdbc.update("UPDATE calendar_google_account SET last_sync_at = now(), last_sync_ok = FALSE, last_sync_error = ?,"
                        + " updated_at = now() WHERE organization_id = ?", cut(e.getMessage(), 500), org);
                log.warn("Calendar sync of organization {} failed: {}", org, e.getMessage());
            }
        } finally {
            lock.unlock();
        }
    }

    /** Sends one event now, right after it was saved or deleted. A failure is kept on the event and retried later. */
    public void pushNow(UUID org, UUID eventId) {
        ReentrantLock lock = lock(org);
        lock.lock();
        try {
            Account account = account(org);
            if (account == null || !"CONNECTED".equals(account.status()) || !properties.isConfigured()) return;
            push(account, eventId);
        } catch (RuntimeException e) {
            log.warn("Event {} not sent to Google: {}", eventId, e.getMessage());
        } finally {
            lock.unlock();
        }
    }

    private void pull(Account account) {
        UUID org = account.organizationId();
        String token = accessToken(account);
        String syncToken = account.syncToken();
        String page = null;
        String next = null;
        int pages = 0;
        do {
            GoogleCalendarClient.Page result;
            try {
                result = google.list(token, account.calendarId(), syncToken, page, syncToken == null ? Instant.now().minus(FIRST_RUN_PAST) : null);
            } catch (GoogleException e) {
                if (e.status() == 410 && syncToken != null) {
                    // Google no longer accepts the token: start over from a full read.
                    syncToken = null;
                    page = null;
                    jdbc.update("UPDATE calendar_google_account SET sync_token = NULL WHERE organization_id = ?", org);
                    continue;
                }
                throw e;
            }
            for (JsonNode item : result.items()) {
                try {
                    apply(account, item);
                } catch (RuntimeException e) {
                    log.warn("Google event {} of organization {} not read: {}", item.path("id").asText(), org, e.getMessage());
                }
            }
            page = result.nextPageToken();
            if (result.nextSyncToken() != null) next = result.nextSyncToken();
        } while (page != null && ++pages < MAX_PAGES);
        if (next != null) jdbc.update("UPDATE calendar_google_account SET sync_token = ? WHERE organization_id = ?", next, org);
    }

    /** One event as Google has it now. */
    private void apply(Account account, JsonNode item) {
        UUID org = account.organizationId();
        String googleId = item.path("id").asText(null);
        if (googleId == null) return;
        Row existing = jdbc.query(CalendarEventService.SELECT + " WHERE e.organization_id = ? AND e.google_event_id = ?",
                (rs, i) -> events.row(rs), org, googleId).stream().findFirst().orElse(null);

        if ("cancelled".equals(item.path("status").asText())) {
            if (existing != null) {
                jdbc.update("UPDATE calendar_event SET deleted_at = COALESCE(deleted_at, now()), google_pending = NULL, google_attempts = 0,"
                        + " google_error = NULL, updated_at = now(), version = version + 1 WHERE id = ?", existing.event().id());
            }
            return;
        }
        String type = item.path("eventType").asText("default");
        if (type.equals("workingLocation") || type.equals("birthday")) return;
        Parsed g = parse(item, account);
        if (g == null) return;

        if (existing == null) {
            // An event this server created whose answer was lost on the way back: Google carries Bento's id.
            String bentoId = item.path("extendedProperties").path("private").path("bentoId").asText(null);
            if (bentoId != null) {
                try {
                    existing = jdbc.query(CalendarEventService.SELECT + " WHERE e.organization_id = ? AND e.id = ? AND e.google_event_id IS NULL",
                            (rs, i) -> events.row(rs), org, UUID.fromString(bentoId)).stream().findFirst().orElse(null);
                } catch (IllegalArgumentException ignored) {
                    // Not one of ours.
                }
            }
        }
        if (existing == null) {
            jdbc.update("""
                            INSERT INTO calendar_event (organization_id, title, description, location, all_day, starts_at, ends_at, start_date,
                                end_date, time_zone, guests, origin, google_event_id, google_etag, google_updated, google_link)
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, 'GOOGLE', ?, ?, ?, ?)
                            """,
                    org, g.title, g.description, g.location, g.allDay, Timestamp.from(g.startsAt), Timestamp.from(g.endsAt), g.startDate,
                    g.endDate, g.zone, events.json(g.guests), googleId, g.etag, timestamp(g.updated), g.link);
            return;
        }
        if (existing.deletedAt() != null) return; // deleted in Bento: the deletion is on its way to Google
        if (g.etag != null && g.etag.equals(existing.googleEtag())) return; // our own change coming back
        if ("UPSERT".equals(existing.googlePending()) && g.updated != null && existing.event().updatedAt().isAfter(g.updated)) {
            return; // Bento's change is the later one: it is sent after this read
        }
        jdbc.update("""
                        UPDATE calendar_event SET title = ?, description = ?, location = ?, all_day = ?, starts_at = ?, ends_at = ?,
                            start_date = ?, end_date = ?, time_zone = ?, guests = ?::jsonb, google_event_id = ?, google_etag = ?,
                            google_updated = ?, google_link = ?, google_pending = NULL, google_attempts = 0, google_error = NULL,
                            updated_at = now(), version = version + 1
                        WHERE id = ?
                        """,
                g.title, g.description, g.location, g.allDay, Timestamp.from(g.startsAt), Timestamp.from(g.endsAt), g.startDate, g.endDate,
                g.zone, events.json(g.guests), googleId, g.etag, timestamp(g.updated), g.link, existing.event().id());
    }

    private void push(Account account, UUID eventId) {
        UUID org = account.organizationId();
        Row row = jdbc.query(CalendarEventService.SELECT + " WHERE e.organization_id = ? AND e.id = ?", (rs, i) -> events.row(rs), org, eventId)
                .stream().findFirst().orElse(null);
        if (row == null || row.googlePending() == null) return;
        Event e = row.event();
        try {
            String token = accessToken(account);
            if ("DELETE".equals(row.googlePending())) {
                try {
                    google.delete(token, account.calendarId(), row.googleEventId());
                } catch (GoogleException gone) {
                    if (!gone.gone()) throw gone; // already deleted there: nothing left to do
                }
                jdbc.update("UPDATE calendar_event SET google_pending = NULL, google_attempts = 0, google_error = NULL WHERE id = ?", eventId);
                return;
            }
            JsonNode saved;
            if (row.googleEventId() == null) {
                saved = google.insert(token, account.calendarId(), body(e));
            } else {
                try {
                    saved = google.patch(token, account.calendarId(), row.googleEventId(), body(e));
                } catch (GoogleException gone) {
                    if (!gone.gone()) throw gone;
                    // Deleted on Google meanwhile: deleted here too.
                    jdbc.update("UPDATE calendar_event SET deleted_at = now(), google_pending = NULL, google_attempts = 0, google_error = NULL,"
                            + " updated_at = now(), version = version + 1 WHERE id = ?", eventId);
                    return;
                }
            }
            Instant updated = instantOf(saved.path("updated").asText(null));
            // Edited again while it was being sent: it stays "to send", and only Google's id is kept.
            jdbc.update("""
                            UPDATE calendar_event SET google_event_id = ?, google_etag = ?, google_updated = ?, google_link = ?,
                                google_attempts = 0, google_error = NULL,
                                google_pending = CASE WHEN updated_at = ? THEN NULL ELSE google_pending END
                            WHERE id = ?
                            """,
                    saved.path("id").asText(row.googleEventId()), saved.path("etag").asText(null), timestamp(updated),
                    saved.path("htmlLink").asText(null), Timestamp.from(e.updatedAt()), eventId);
        } catch (GoogleException ex) {
            if (ex.status() == 401) accessTokens.remove(org);
            jdbc.update("UPDATE calendar_event SET google_attempts = google_attempts + 1, google_error = ? WHERE id = ?",
                    cut(ex.getMessage(), 500), eventId);
            log.warn("Event {} refused by Google ({}): {}", eventId, ex.status(), ex.getMessage());
        }
    }

    /** The event in Google's shape. Empty strings, not nulls: a change must be able to clear a field. */
    private Map<String, Object> body(Event e) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("summary", e.title());
        body.put("description", e.description() == null ? "" : e.description());
        body.put("location", e.location() == null ? "" : e.location());
        if (e.allDay()) {
            // Google's last day is excluded.
            body.put("start", Map.of("date", e.startDate().toString()));
            body.put("end", Map.of("date", e.endDate().plusDays(1).toString()));
        } else {
            ZoneId zone = events.zone(e.timeZone());
            body.put("start", Map.of("dateTime", e.start().atZone(zone).toOffsetDateTime().toString(), "timeZone", zone.getId()));
            body.put("end", Map.of("dateTime", e.end().atZone(zone).toOffsetDateTime().toString(), "timeZone", zone.getId()));
        }
        List<Map<String, Object>> attendees = new ArrayList<>();
        for (Guest g : e.guests()) {
            Map<String, Object> a = new LinkedHashMap<>();
            a.put("email", g.email());
            if (g.name() != null) a.put("displayName", g.name());
            if (g.response() != null) a.put("responseStatus", g.response());
            attendees.add(a);
        }
        body.put("attendees", attendees);
        body.put("extendedProperties", Map.of("private", Map.of("bentoId", e.id().toString())));
        return body;
    }

    private record Parsed(String title, String description, String location, boolean allDay, Instant startsAt, Instant endsAt,
                          LocalDate startDate, LocalDate endDate, String zone, List<Guest> guests, String etag, Instant updated,
                          String link) {}

    private Parsed parse(JsonNode item, Account account) {
        JsonNode start = item.path("start");
        JsonNode end = item.path("end");
        String zone = start.path("timeZone").asText(properties.getTimeZone());
        ZoneId zoneId = events.zone(zone);
        boolean allDay = start.hasNonNull("date");
        Instant startsAt;
        Instant endsAt;
        LocalDate startDate = null;
        LocalDate endDate = null;
        try {
            if (allDay) {
                startDate = LocalDate.parse(start.get("date").asText());
                LocalDate endExclusive = end.hasNonNull("date") ? LocalDate.parse(end.get("date").asText()) : startDate.plusDays(1);
                endDate = endExclusive.isAfter(startDate) ? endExclusive.minusDays(1) : startDate;
                startsAt = startDate.atStartOfDay(zoneId).toInstant();
                endsAt = endDate.plusDays(1).atStartOfDay(zoneId).toInstant();
            } else if (start.hasNonNull("dateTime")) {
                startsAt = OffsetDateTime.parse(start.get("dateTime").asText()).toInstant();
                endsAt = end.hasNonNull("dateTime") ? OffsetDateTime.parse(end.get("dateTime").asText()).toInstant() : startsAt;
                if (endsAt.isBefore(startsAt)) endsAt = startsAt;
            } else {
                return null;
            }
        } catch (DateTimeParseException e) {
            return null;
        }
        List<Guest> guests = new ArrayList<>();
        for (JsonNode a : item.path("attendees")) {
            // The mailbox itself and meeting rooms are not guests.
            if (a.path("self").asBoolean(false) || a.path("resource").asBoolean(false) || !a.hasNonNull("email")) continue;
            String email = a.get("email").asText().toLowerCase(Locale.ROOT);
            if (email.equalsIgnoreCase(account.email()) || guests.stream().anyMatch(x -> x.email().equals(email))) continue;
            guests.add(new Guest(email, a.path("displayName").asText(null), a.path("responseStatus").asText(null)));
        }
        return new Parsed(cut(item.path("summary").asText(""), 300), cut(item.path("description").asText(null), 8000),
                cut(item.path("location").asText(null), 500), allDay, startsAt, endsAt, startDate, endDate, zoneId.getId(), guests,
                item.path("etag").asText(null), instantOf(item.path("updated").asText(null)), cut(item.path("htmlLink").asText(null), 1000));
    }

    // ── Tokens ──

    private String accessToken(Account account) {
        UUID org = account.organizationId();
        Access cached = accessTokens.get(org);
        if (cached != null && cached.expiresAt().isAfter(Instant.now().plusSeconds(60))) return cached.token();
        if (account.refreshTokenEnc() == null) throw new GoogleException(401, "no_token", "The Google account must be connected again");
        try {
            GoogleCalendarClient.Tokens tokens = google.refresh(cipher.decrypt(account.refreshTokenEnc()));
            accessTokens.put(org, new Access(tokens.accessToken(), Instant.now().plusSeconds(tokens.expiresIn())));
            return tokens.accessToken();
        } catch (GoogleException e) {
            if ("invalid_grant".equals(e.code())) {
                // Access was withdrawn on Google's side, or the token expired: only a person can give it back.
                jdbc.update("UPDATE calendar_google_account SET status = 'NEEDS_RECONNECT', updated_at = now() WHERE organization_id = ?", org);
                accessTokens.remove(org);
            }
            throw e;
        }
    }

    private Account account(UUID org) {
        return jdbc.query("SELECT * FROM calendar_google_account WHERE organization_id = ?", (rs, i) -> new Account(
                rs.getObject("organization_id", UUID.class), rs.getString("email"), rs.getString("calendar_id"), rs.getString("status"),
                rs.getString("refresh_token_enc"), rs.getString("sync_token")), org).stream().findFirst().orElse(null);
    }

    private void requireConfigured() {
        if (!properties.isConfigured()) throw new IllegalStateException("Google Calendar is not set up on this server");
    }

    private ReentrantLock lock(UUID org) {
        return locks.computeIfAbsent(org, k -> new ReentrantLock());
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    private static Timestamp timestamp(Instant i) {
        return i == null ? null : Timestamp.from(i);
    }

    private static Instant instantOf(String text) {
        try {
            return text == null ? null : OffsetDateTime.parse(text).toInstant();
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static String cut(String s, int max) {
        return s == null ? null : s.length() > max ? s.substring(0, max) : s;
    }
}
