package com.bento.crm.calendar;

import com.bento.crm.calendar.CalendarDtos.Event;
import com.bento.crm.calendar.CalendarDtos.EventRequest;
import com.bento.crm.calendar.CalendarDtos.Guest;
import com.bento.crm.common.context.TenantContext;
import com.bento.crm.common.exception.ResourceNotFoundException;
import com.bento.crm.common.model.RelatedEntityType;
import com.bento.crm.common.security.CurrentUser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * The organization's own events: what people create in Bento, and what came in from the connected Google calendar.
 * Saving here only marks an event as "to send"; {@link GoogleSyncService} does the sending.
 */
@Service
@RequiredArgsConstructor
public class CalendarEventService {

    /** After this many refusals an event stops being retried until it is edited again. */
    static final int MAX_ATTEMPTS = 8;
    private static final int MAX_GUESTS = 100;
    private static final Pattern EMAIL = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");
    private static final TypeReference<List<Guest>> GUESTS = new TypeReference<>() {};

    static final String SELECT = """
            SELECT e.*, COALESCE(p.name, d.title) AS related_name
            FROM calendar_event e
            LEFT JOIN partner p ON e.related_entity_type = 'PARTNER' AND p.id = e.related_entity_id
            LEFT JOIN deal d ON e.related_entity_type = 'DEAL' AND d.id = e.related_entity_id
            """;

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final GoogleCalendarProperties properties;

    /** An event row with its Google bookkeeping, for the sync. */
    record Row(Event event, UUID organizationId, String googleEventId, String googleEtag, Instant googleUpdated,
               String googlePending, int googleAttempts, Instant deletedAt) {}

    /** Events touching the days {@code from} to {@code to}, both included. */
    public List<Event> list(LocalDate from, LocalDate to) {
        ZoneId zone = zone(null);
        return jdbc.query(SELECT + " WHERE e.organization_id = ? AND e.deleted_at IS NULL AND e.starts_at < ?"
                        // The end is exclusive (an all-day event ends at the next midnight); an event with no length still counts.
                        + " AND (e.ends_at > ? OR e.starts_at >= ?) ORDER BY e.starts_at, e.title",
                (rs, i) -> row(rs).event(), org(), Timestamp.from(to.plusDays(1).atStartOfDay(zone).toInstant()),
                Timestamp.from(from.atStartOfDay(zone).toInstant()), Timestamp.from(from.atStartOfDay(zone).toInstant()));
    }

    public Event get(UUID id) {
        return find(org(), id).event();
    }

    @Transactional
    public Event create(EventRequest r) {
        UUID org = org();
        Fields f = fields(org, r);
        UUID id = UUID.randomUUID();
        jdbc.update("""
                        INSERT INTO calendar_event (id, organization_id, title, description, location, all_day, starts_at, ends_at,
                            start_date, end_date, time_zone, guests, related_entity_type, related_entity_id, origin, google_pending,
                            created_by, updated_by)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, 'BENTO', ?, ?, ?)
                        """,
                id, org, f.title, f.description, f.location, f.allDay, Timestamp.from(f.startsAt), Timestamp.from(f.endsAt),
                f.startDate, f.endDate, f.zone.getId(), json(f.guests), f.relatedType == null ? null : f.relatedType.name(),
                f.relatedId, connected(org) ? "UPSERT" : null, CurrentUser.idOrNull(), CurrentUser.idOrNull());
        return find(org, id).event();
    }

    @Transactional
    public Event update(UUID id, EventRequest r) {
        UUID org = org();
        Row before = find(org, id);
        Fields f = fields(org, r);
        // What Google already knows about each guest (accepted, declined) stays with the guests that are kept.
        Map<String, String> responses = new LinkedHashMap<>();
        before.event().guests().forEach(g -> responses.put(g.email(), g.response()));
        List<Guest> guests = f.guests.stream().map(g -> new Guest(g.email(), g.name(), responses.get(g.email()))).toList();
        jdbc.update("""
                        UPDATE calendar_event SET title = ?, description = ?, location = ?, all_day = ?, starts_at = ?, ends_at = ?,
                            start_date = ?, end_date = ?, time_zone = ?, guests = ?::jsonb, related_entity_type = ?,
                            related_entity_id = ?, google_pending = ?, google_attempts = 0, google_error = NULL,
                            updated_at = now(), updated_by = ?, version = version + 1
                        WHERE organization_id = ? AND id = ?
                        """,
                f.title, f.description, f.location, f.allDay, Timestamp.from(f.startsAt), Timestamp.from(f.endsAt), f.startDate,
                f.endDate, f.zone.getId(), json(guests), f.relatedType == null ? null : f.relatedType.name(), f.relatedId,
                connected(org) ? "UPSERT" : null, CurrentUser.idOrNull(), org, id);
        return find(org, id).event();
    }

    /** Removes the event from Bento; when it is also on Google, it is marked to be deleted there. */
    @Transactional
    public void delete(UUID id) {
        UUID org = org();
        Row row = find(org, id);
        jdbc.update("""
                        UPDATE calendar_event SET deleted_at = now(), google_pending = ?, google_attempts = 0, google_error = NULL,
                            updated_at = now(), updated_by = ?, version = version + 1
                        WHERE organization_id = ? AND id = ?
                        """,
                row.googleEventId() != null && connected(org) ? "DELETE" : null, CurrentUser.idOrNull(), org, id);
    }

    Row find(UUID org, UUID id) {
        return jdbc.query(SELECT + " WHERE e.organization_id = ? AND e.id = ? AND e.deleted_at IS NULL", (rs, i) -> row(rs), org, id)
                .stream().findFirst().orElseThrow(() -> new ResourceNotFoundException("Event not found"));
    }

    boolean connected(UUID org) {
        Integer n = jdbc.queryForObject(
                "SELECT count(*) FROM calendar_google_account WHERE organization_id = ? AND status = 'CONNECTED'", Integer.class, org);
        return n != null && n > 0;
    }

    ZoneId zone(String id) {
        try {
            return ZoneId.of(id == null || id.isBlank() ? properties.getTimeZone() : id);
        } catch (DateTimeException e) {
            return ZoneId.of("Africa/Casablanca");
        }
    }

    String json(List<Guest> guests) {
        try {
            return mapper.writeValueAsString(guests);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    Row row(ResultSet rs) throws SQLException {
        List<Guest> guests;
        try {
            guests = mapper.readValue(rs.getString("guests"), GUESTS);
        } catch (JsonProcessingException e) {
            guests = List.of();
        }
        String type = rs.getString("related_entity_type");
        String googleId = rs.getString("google_event_id");
        String pending = rs.getString("google_pending");
        int attempts = rs.getInt("google_attempts");
        String sync = pending != null ? (attempts >= MAX_ATTEMPTS ? "ERROR" : "PENDING") : googleId != null ? "SYNCED" : "LOCAL";
        Event event = new Event(rs.getObject("id", UUID.class), rs.getString("title"), rs.getString("description"),
                rs.getString("location"), rs.getBoolean("all_day"), instant(rs, "starts_at"), instant(rs, "ends_at"),
                rs.getObject("start_date", LocalDate.class), rs.getObject("end_date", LocalDate.class), rs.getString("time_zone"),
                guests, type == null ? null : RelatedEntityType.valueOf(type), rs.getObject("related_entity_id", UUID.class),
                rs.getString("related_name"), rs.getString("origin"), rs.getString("google_link"), sync, rs.getString("google_error"),
                rs.getObject("created_by", UUID.class), instant(rs, "updated_at"));
        return new Row(event, rs.getObject("organization_id", UUID.class), googleId, rs.getString("google_etag"),
                instant(rs, "google_updated"), pending, attempts, instant(rs, "deleted_at"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp t = rs.getTimestamp(column);
        return t == null ? null : t.toInstant();
    }

    private record Fields(String title, String description, String location, boolean allDay, Instant startsAt, Instant endsAt,
                          LocalDate startDate, LocalDate endDate, ZoneId zone, List<Guest> guests, RelatedEntityType relatedType,
                          UUID relatedId) {}

    private Fields fields(UUID org, EventRequest r) {
        if (r == null || r.title() == null || r.title().isBlank()) throw new IllegalArgumentException("Give the event a title");
        String title = r.title().trim();
        if (title.length() > 300) throw new IllegalArgumentException("The title is too long (300 characters at most)");
        String description = blankToNull(r.description());
        if (description != null && description.length() > 8000) {
            throw new IllegalArgumentException("The description is too long (8000 characters at most)");
        }
        String location = blankToNull(r.location());
        if (location != null && location.length() > 500) throw new IllegalArgumentException("The location is too long (500 characters at most)");

        ZoneId zone = zone(r.timeZone());
        boolean allDay = Boolean.TRUE.equals(r.allDay());
        Instant startsAt;
        Instant endsAt;
        LocalDate startDate = null;
        LocalDate endDate = null;
        if (allDay) {
            if (r.startDate() == null) throw new IllegalArgumentException("Choose the day of the event");
            startDate = r.startDate();
            endDate = r.endDate() == null ? startDate : r.endDate();
            if (endDate.isBefore(startDate)) throw new IllegalArgumentException("The event cannot end before it starts");
            if (endDate.isAfter(startDate.plusYears(1))) throw new IllegalArgumentException("An event lasts one year at most");
            startsAt = startDate.atStartOfDay(zone).toInstant();
            endsAt = endDate.plusDays(1).atStartOfDay(zone).toInstant();
        } else {
            if (r.start() == null || r.end() == null) throw new IllegalArgumentException("Choose when the event starts and ends");
            startsAt = r.start().toInstant();
            endsAt = r.end().toInstant();
            if (endsAt.isBefore(startsAt)) throw new IllegalArgumentException("The event cannot end before it starts");
            if (endsAt.isAfter(startsAt.plusSeconds(366L * 86400))) throw new IllegalArgumentException("An event lasts one year at most");
        }

        List<Guest> guests = new ArrayList<>();
        if (r.guests() != null) {
            for (Guest g : r.guests()) {
                if (g == null || g.email() == null || g.email().isBlank()) continue;
                String email = g.email().trim().toLowerCase(Locale.ROOT);
                if (email.length() > 255 || !EMAIL.matcher(email).matches()) {
                    throw new IllegalArgumentException("This is not an e-mail address: " + g.email().trim());
                }
                if (guests.stream().noneMatch(x -> x.email().equals(email))) {
                    String name = blankToNull(g.name());
                    guests.add(new Guest(email, name == null ? null : name.length() > 160 ? name.substring(0, 160) : name, null));
                }
            }
            if (guests.size() > MAX_GUESTS) throw new IllegalArgumentException("An event takes " + MAX_GUESTS + " guests at most");
        }

        RelatedEntityType type = r.relatedEntityId() == null ? null : r.relatedEntityType();
        UUID relatedId = type == null ? null : r.relatedEntityId();
        if (type != null) {
            if (type != RelatedEntityType.PARTNER && type != RelatedEntityType.DEAL) {
                throw new IllegalArgumentException("An event can be linked to a partner or a deal");
            }
            Integer n = jdbc.queryForObject("SELECT count(*) FROM " + (type == RelatedEntityType.PARTNER ? "partner" : "deal")
                    + " WHERE organization_id = ? AND id = ? AND deleted_at IS NULL", Integer.class, org, relatedId);
            if (n == null || n == 0) throw new ResourceNotFoundException(type == RelatedEntityType.PARTNER ? "Partner not found" : "Deal not found");
        }
        return new Fields(title, description, location, allDay, startsAt, endsAt, startDate, endDate, zone, guests, type, relatedId);
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    private static UUID org() {
        return TenantContext.getCurrentOrganizationId();
    }
}
