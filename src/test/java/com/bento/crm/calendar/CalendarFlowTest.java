package com.bento.crm.calendar;

import com.bento.crm.common.model.UserRole;
import com.bento.crm.support.FakeGoogle;
import com.bento.crm.support.IntegrationTestBase;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.util.UriComponentsBuilder;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * The calendar: events on Bento's data alone, the read-only items of the other modules as far as each viewer may read
 * them, and the two-way sync with a Google calendar (Google is {@link FakeGoogle}).
 */
class CalendarFlowTest extends IntegrationTestBase {

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private TokenCipher cipher;

    private JsonNode json(MockHttpServletRequestBuilder req, String token, String body, int expected) throws Exception {
        req.header("Authorization", "Bearer " + token);
        if (body != null) req.contentType(MediaType.APPLICATION_JSON).content(body);
        var res = mockMvc.perform(req).andReturn().getResponse();
        String r = res.getContentAsString();
        assertThat(res.getStatus()).as(r).isEqualTo(expected);
        return r.isEmpty() ? null : objectMapper.readTree(r);
    }

    private static List<String> texts(JsonNode array, String field) {
        List<String> out = new ArrayList<>();
        array.forEach(n -> out.add(n.path(field).asText()));
        return out;
    }

    private static String meeting(String title, String start, String end, String extra) {
        return "{\"title\": \"%s\", \"start\": \"%s\", \"end\": \"%s\"%s}".formatted(title, start, end, extra);
    }

    private JsonNode december(String token) throws Exception {
        return json(get("/calendar/events?from=2026-12-01&to=2026-12-31"), token, null, 200);
    }

    /** Connects the fake mailbox the way the page does: consent URL, then the code and state Google sends back. */
    private JsonNode connect(String admin) throws Exception {
        String url = json(get("/calendar/google/connect-url"), admin, null, 200).get("url").asText();
        var query = UriComponentsBuilder.fromUriString(url).build().getQueryParams();
        assertThat(url).startsWith(fakeGoogle.baseUrl() + "/auth?");
        assertThat(query.getFirst("client_id")).isEqualTo(FakeGoogle.CLIENT_ID);
        assertThat(query.getFirst("access_type")).isEqualTo("offline");
        assertThat(query.getFirst("prompt")).isEqualTo("consent");
        assertThat(java.net.URLDecoder.decode(query.getFirst("scope"), java.nio.charset.StandardCharsets.UTF_8))
                .contains("https://www.googleapis.com/auth/calendar.events").contains("email");
        String state = query.getFirst("state");
        return json(post("/calendar/google/callback"), admin,
                "{\"code\": \"%s\", \"state\": \"%s\"}".formatted(FakeGoogle.GOOD_CODE, state), 200);
    }

    @Test
    void theCalendarWorksOnBentoDataAloneWhenNoMailboxIsConnected() throws Exception {
        fakeGoogle.reset();
        String admin = signUpAndLogin();
        String viewer = tokenForNewUser(orgIdOf(admin), UserRole.VIEWER);
        String partner = json(post("/partners"), admin, "{\"type\": \"CUSTOMER\", \"name\": \"Atlas SARL\"}", 201).get("id").asText();

        JsonNode status = json(get("/calendar/google"), admin, null, 200);
        assertThat(status.get("configured").asBoolean()).isTrue();
        assertThat(status.get("status").asText()).isEqualTo("NONE");

        JsonNode created = json(post("/calendar/events"), admin, meeting("Kick-off", "2026-12-15T10:00:00+01:00", "2026-12-15T11:30:00+01:00",
                ", \"location\": \"Casablanca\", \"description\": \"Agenda\", \"guests\": [{\"email\": \"Sara@Atlas.test\", \"name\": \"Sara\"},"
                        + " {\"email\": \"sara@atlas.test\"}], \"relatedEntityType\": \"PARTNER\", \"relatedEntityId\": \"" + partner + "\""), 201);
        String id = created.get("id").asText();
        assertThat(created.get("sync").asText()).isEqualTo("LOCAL");
        assertThat(created.get("origin").asText()).isEqualTo("BENTO");
        assertThat(created.get("timeZone").asText()).isEqualTo("Africa/Casablanca");
        assertThat(created.get("relatedName").asText()).isEqualTo("Atlas SARL");
        assertThat(texts(created.get("guests"), "email")).containsExactly("sara@atlas.test");
        assertThat(Instant.parse(created.get("start").asText())).isEqualTo(Instant.parse("2026-12-15T09:00:00Z"));

        // All day: the last day is included, and a day without an end is one day.
        JsonNode closed = json(post("/calendar/events"), admin,
                "{\"title\": \"Office closed\", \"allDay\": true, \"startDate\": \"2026-12-24\", \"endDate\": \"2026-12-25\"}", 201);
        assertThat(closed.get("endDate").asText()).isEqualTo("2026-12-25");
        JsonNode oneDay = json(post("/calendar/events"), admin, "{\"title\": \"Inventory\", \"allDay\": true, \"startDate\": \"2027-01-04\"}", 201);
        assertThat(oneDay.get("endDate").asText()).isEqualTo("2027-01-04");

        assertThat(texts(december(admin), "title")).containsExactly("Kick-off", "Office closed");
        assertThat(texts(json(get("/calendar/events?from=2026-12-25&to=2026-12-25"), admin, null, 200), "title")).containsExactly("Office closed");
        assertThat(json(get("/calendar/events?from=2026-12-26&to=2026-12-31"), admin, null, 200)).isEmpty();

        JsonNode changed = json(put("/calendar/events/" + id), admin, meeting("Kick-off (moved)", "2026-12-16T10:00:00+01:00",
                "2026-12-16T11:00:00+01:00", ""), 200);
        assertThat(changed.get("title").asText()).isEqualTo("Kick-off (moved)");
        assertThat(changed.get("guests")).isEmpty();
        assertThat(changed.hasNonNull("relatedEntityId")).isFalse();
        assertThat(changed.hasNonNull("location")).isFalse();

        // What a person cannot save.
        json(post("/calendar/events"), admin, "{\"title\": \" \", \"start\": \"2026-12-15T10:00:00Z\", \"end\": \"2026-12-15T11:00:00Z\"}", 400);
        json(post("/calendar/events"), admin, meeting("Backwards", "2026-12-15T10:00:00Z", "2026-12-15T09:00:00Z", ""), 400);
        json(post("/calendar/events"), admin, "{\"title\": \"No time\"}", 400);
        json(post("/calendar/events"), admin, "{\"title\": \"No day\", \"allDay\": true}", 400);
        json(post("/calendar/events"), admin, meeting("Bad guest", "2026-12-15T10:00:00Z", "2026-12-15T11:00:00Z",
                ", \"guests\": [{\"email\": \"not-an-address\"}]"), 400);
        json(post("/calendar/events"), admin, meeting("Stranger", "2026-12-15T10:00:00Z", "2026-12-15T11:00:00Z",
                ", \"relatedEntityType\": \"PARTNER\", \"relatedEntityId\": \"" + UUID.randomUUID() + "\""), 404);
        json(post("/calendar/events"), admin, meeting("Wrong link", "2026-12-15T10:00:00Z", "2026-12-15T11:00:00Z",
                ", \"relatedEntityType\": \"TICKET\", \"relatedEntityId\": \"" + UUID.randomUUID() + "\""), 400);
        json(get("/calendar/events?from=2026-01-01&to=2028-01-01"), admin, null, 400);

        // A viewer reads the calendar and changes nothing; another organization sees none of it.
        assertThat(december(viewer)).hasSize(2);
        json(post("/calendar/events"), viewer, meeting("Mine", "2026-12-15T10:00:00Z", "2026-12-15T11:00:00Z", ""), 403);
        json(put("/calendar/events/" + id), viewer, meeting("Mine", "2026-12-15T10:00:00Z", "2026-12-15T11:00:00Z", ""), 403);
        json(delete("/calendar/events/" + id), viewer, null, 403);
        json(get("/calendar/google/connect-url"), viewer, null, 403);
        String stranger = signUpAndLogin();
        assertThat(december(stranger)).isEmpty();
        json(get("/calendar/events/" + id), stranger, null, 404);
        json(delete("/calendar/events/" + id), stranger, null, 404);

        json(delete("/calendar/events/" + id), admin, null, 204);
        json(get("/calendar/events/" + id), admin, null, 404);
        assertThat(texts(december(admin), "title")).containsExactly("Office closed");
        // Nothing went to Google.
        assertThat(fakeGoogle.requests()).isEmpty();
    }

    @Test
    void theFeedShowsEachModuleOnlyToThoseWhoMayReadIt() throws Exception {
        String admin = signUpAndLogin();
        UUID org = orgIdOf(admin);
        LocalDate day = LocalDate.now().plusDays(5);
        String from = LocalDate.now().toString();
        String to = LocalDate.now().plusDays(30).toString();

        String customer = json(post("/partners"), admin, "{\"type\": \"CUSTOMER\", \"name\": \"Hotel Zagora\"}", 201).get("id").asText();
        String vendor = json(post("/partners"), admin, "{\"type\": \"VENDOR\", \"name\": \"Papeterie Atlas\"}", 201).get("id").asText();
        String who = ", \"status\": \"TODO\", \"assignedByUserId\": \"" + userIdOf(admin) + "\"}";
        json(post("/tasks"), admin, "{\"title\": \"Call the bank\", \"dueDate\": \"" + day + "\"" + who, 201);
        json(post("/tasks"), admin, "{\"title\": \"No date\"" + who, 201);
        json(post("/missions"), admin, "{\"partnerId\": \"" + customer + "\", \"name\": \"Annual accounts\", \"dueDate\": \"" + day + "\"}", 201);
        json(post("/tax-calendar/profiles"), admin, "{\"vatRegime\": \"MONTHLY\"}", 201);
        String line = "\"lines\": [{\"description\": \"Service\", \"qty\": 1, \"unitPrice\": 1000, \"vatRate\": 0}]";
        json(post("/invoices"), admin, "{\"type\": \"CUSTOMER\", \"partnerId\": \"%s\", \"status\": \"SENT\", \"dueDate\": \"%s\", %s}"
                .formatted(customer, day, line), 201);
        json(post("/invoices"), admin, "{\"type\": \"VENDOR\", \"partnerId\": \"%s\", \"status\": \"SENT\", \"dueDate\": \"%s\", %s}"
                .formatted(vendor, day, line), 201);
        json(post("/invoices"), admin, "{\"type\": \"CUSTOMER\", \"partnerId\": \"%s\", \"status\": \"DRAFT\", \"dueDate\": \"%s\", %s}"
                .formatted(customer, day, line), 201);

        UUID employee = UUID.randomUUID();
        UUID leaveType = UUID.randomUUID();
        jdbc.update("INSERT INTO employee (id, organization_id, first_name, last_name, hire_date) VALUES (?, ?, 'Karim', 'Idrissi', ?)",
                employee, org, LocalDate.now().minusYears(2));
        jdbc.update("INSERT INTO hr_leave_type (id, organization_id, code, name, kind, paid_by) VALUES (?, ?, 'TEST', 'Congé payé', 'ANNUAL', 'EMPLOYER')",
                leaveType, org);
        jdbc.update("INSERT INTO hr_leave_request (organization_id, employee_id, type_id, start_date, end_date, days, status) VALUES (?, ?, ?, ?, ?, 3, 'APPROVED')",
                org, employee, leaveType, day.minusDays(10), day.minusDays(4)); // its last day is in the range
        jdbc.update("INSERT INTO hr_leave_request (organization_id, employee_id, type_id, start_date, end_date, days, status) VALUES (?, ?, ?, ?, ?, 1, 'PENDING')",
                org, employee, leaveType, day, day);
        jdbc.update("INSERT INTO hr_sick_leave (organization_id, employee_id, start_date, end_date, status) VALUES (?, ?, ?, ?, 'ACTIVE')",
                org, employee, day, day.plusDays(2));

        JsonNode all = json(get("/calendar/feed?from=" + from + "&to=" + to), admin, null, 200);
        assertThat(texts(all, "source")).contains("TASK", "MISSION", "TAX", "LEAVE", "SICK_LEAVE", "INVOICE", "BILL");
        assertThat(all).filteredOn(i -> i.get("source").asText().equals("TASK")).singleElement()
                .satisfies(i -> assertThat(i.get("title").asText()).isEqualTo("Call the bank"));
        assertThat(all).filteredOn(i -> i.get("source").asText().equals("MISSION")).singleElement()
                .satisfies(i -> assertThat(i.get("partnerName").asText()).isEqualTo("Hotel Zagora"));
        // Only the approved leave, with the employee and the leave type; the invoice still in draft is not a due date yet.
        assertThat(all).filteredOn(i -> i.get("source").asText().equals("LEAVE")).singleElement().satisfies(i -> {
            assertThat(i.get("person").asText()).isEqualTo("Karim Idrissi");
            assertThat(i.get("kind").asText()).isEqualTo("Congé payé");
            assertThat(i.get("end").asText()).isEqualTo(day.minusDays(4).toString());
        });
        assertThat(all).filteredOn(i -> i.get("source").asText().equals("INVOICE")).singleElement()
                .satisfies(i -> assertThat(i.get("amount").decimalValue()).isEqualByComparingTo("1000"));
        assertThat(all).filteredOn(i -> i.get("source").asText().equals("BILL")).singleElement()
                .satisfies(i -> assertThat(i.get("partnerName").asText()).isEqualTo("Papeterie Atlas"));
        assertThat(all).filteredOn(i -> i.get("source").asText().equals("TAX")).isNotEmpty()
                .allSatisfy(i -> assertThat(i.hasNonNull("kind")).isTrue());

        // A salesperson and a viewer read tasks and projects, not leave, tax or invoices.
        JsonNode sales = json(get("/calendar/feed?from=" + from + "&to=" + to), tokenForNewUser(org, UserRole.SALESPERSON), null, 200);
        assertThat(texts(sales, "source")).containsOnly("TASK", "MISSION");
        JsonNode viewer = json(get("/calendar/feed?from=" + from + "&to=" + to), tokenForNewUser(org, UserRole.VIEWER), null, 200);
        assertThat(texts(viewer, "source")).containsOnly("TASK", "MISSION");
        // Another organization: nothing.
        assertThat(json(get("/calendar/feed?from=" + from + "&to=" + to), signUpAndLogin(), null, 200)).isEmpty();
        // Nothing of the feed is ever written to Google or to the events.
        assertThat(json(get("/calendar/events?from=" + from + "&to=" + to), admin, null, 200)).isEmpty();
    }

    @Test
    void eventsFollowTheConnectedGoogleCalendarBothWays() throws Exception {
        fakeGoogle.reset();
        String admin = signUpAndLogin();
        UUID org = orgIdOf(admin);
        String manager = tokenForNewUser(org, UserRole.MANAGER);

        // An event written before the mailbox is connected, and one already in the mailbox.
        json(post("/calendar/events"), admin, meeting("Before Google", "2030-01-10T10:00:00+01:00", "2030-01-10T11:00:00+01:00", ""), 201);
        String theirs = fakeGoogle.remoteSave(null, "Dentist", "2030-01-12T15:00:00+01:00", "2030-01-12T16:00:00+01:00", Instant.now(), "friend@example.test");

        // Only an administrator connects, and only with what Google sent back for this request.
        json(get("/calendar/google/connect-url"), manager, null, 403);
        json(post("/calendar/google/callback"), manager, "{\"code\": \"good-code\", \"state\": \"x.y\"}", 403);
        json(post("/calendar/google/callback"), admin, "{\"code\": \"good-code\", \"state\": \"forged.signature\"}", 400);
        String url = json(get("/calendar/google/connect-url"), admin, null, 200).get("url").asText();
        String state = UriComponentsBuilder.fromUriString(url).build().getQueryParams().getFirst("state");
        json(post("/calendar/google/callback"), admin, "{\"code\": \"wrong-code\", \"state\": \"" + state + "\"}", 400);
        json(post("/calendar/google/callback"), signUpAndLogin(), "{\"code\": \"good-code\", \"state\": \"" + state + "\"}", 400);

        JsonNode status = connect(admin);
        assertThat(status.get("status").asText()).isEqualTo("CONNECTED");
        assertThat(status.get("email").asText()).isEqualTo(FakeGoogle.MAILBOX);
        assertThat(status.get("lastSyncOk").asBoolean()).isTrue();
        assertThat(status.get("pending").asInt()).isZero();
        // The refresh token is stored encrypted, and never returned.
        String stored = jdbc.queryForObject("SELECT refresh_token_enc FROM calendar_google_account WHERE organization_id = ?", String.class, org);
        assertThat(stored).doesNotContain(FakeGoogle.REFRESH_TOKEN);
        assertThat(cipher.decrypt(stored)).isEqualTo(FakeGoogle.REFRESH_TOKEN);
        assertThat(status.toString()).doesNotContain(FakeGoogle.REFRESH_TOKEN).doesNotContain("access-");

        // The first sync brought Google's event in and sent Bento's out.
        JsonNode january = json(get("/calendar/events?from=2030-01-01&to=2030-01-31"), admin, null, 200);
        assertThat(texts(january, "title")).containsExactly("Before Google", "Dentist");
        assertThat(texts(january, "origin")).containsExactly("BENTO", "GOOGLE");
        assertThat(texts(january, "sync")).containsOnly("SYNCED");
        assertThat(texts(january.get(1).get("guests"), "email")).containsExactly("friend@example.test");
        assertThat(texts(january.get(1).get("guests"), "response")).containsExactly("accepted");
        assertThat(fakeGoogle.liveEvents()).extracting(e -> e.get("summary").asText()).containsExactlyInAnyOrder("Dentist", "Before Google");

        // Created in Bento: created in Google, guests invited by Google.
        JsonNode created = json(post("/calendar/events"), manager, meeting("Demo", "2030-01-20T09:00:00+01:00", "2030-01-20T10:00:00+01:00",
                ", \"location\": \"Rabat\", \"guests\": [{\"email\": \"client@example.test\", \"name\": \"Client\"}]"), 201);
        String demo = created.get("id").asText();
        assertThat(created.get("sync").asText()).isEqualTo("SYNCED");
        assertThat(created.get("googleLink").asText()).startsWith("https://calendar.example.test/");
        FakeGoogle.Request insert = fakeGoogle.writes().get(fakeGoogle.writes().size() - 1);
        assertThat(insert.method()).isEqualTo("POST");
        assertThat(insert.query()).containsEntry("sendUpdates", "all");
        assertThat(insert.body().get("summary").asText()).isEqualTo("Demo");
        assertThat(insert.body().get("location").asText()).isEqualTo("Rabat");
        assertThat(insert.body().get("start").get("timeZone").asText()).isEqualTo("Africa/Casablanca");
        assertThat(Instant.from(java.time.OffsetDateTime.parse(insert.body().get("start").get("dateTime").asText())))
                .isEqualTo(Instant.parse("2030-01-20T08:00:00Z"));
        assertThat(insert.body().get("attendees").get(0).get("email").asText()).isEqualTo("client@example.test");
        String demoGoogleId = jdbc.queryForObject("SELECT google_event_id FROM calendar_event WHERE id = ?", String.class, UUID.fromString(demo));

        // An all-day event: Google's last day is excluded.
        json(post("/calendar/events"), admin, "{\"title\": \"Fair\", \"allDay\": true, \"startDate\": \"2030-01-22\", \"endDate\": \"2030-01-23\"}", 201);
        JsonNode fair = fakeGoogle.writes().get(fakeGoogle.writes().size() - 1).body();
        assertThat(fair.get("start").get("date").asText()).isEqualTo("2030-01-22");
        assertThat(fair.get("end").get("date").asText()).isEqualTo("2030-01-24");

        // Changed in Bento: changed in Google.
        json(put("/calendar/events/" + demo), admin, meeting("Demo v2", "2030-01-20T09:00:00+01:00", "2030-01-20T10:00:00+01:00", ""), 200);
        FakeGoogle.Request patch = fakeGoogle.writes().get(fakeGoogle.writes().size() - 1);
        assertThat(patch.method()).isEqualTo("PATCH");
        assertThat(patch.path()).endsWith("/" + demoGoogleId);
        assertThat(patch.query()).containsEntry("sendUpdates", "all");
        assertThat(patch.body().get("attendees")).isEmpty();
        assertThat(patch.body().get("location").asText()).isEmpty();
        assertThat(fakeGoogle.event(demoGoogleId).get("summary").asText()).isEqualTo("Demo v2");

        // Changed in Google: changed in Bento at the next sync, and not sent back.
        int writes = fakeGoogle.writes().size();
        fakeGoogle.remoteSave(demoGoogleId, "Demo v3 (from Google)", "2030-01-21T09:00:00+01:00", "2030-01-21T10:00:00+01:00", Instant.now(), "boss@example.test");
        String lunch = fakeGoogle.remoteSave(null, "Lunch", "2030-01-25T12:00:00+01:00", "2030-01-25T13:00:00+01:00", Instant.now());
        assertThat(json(post("/calendar/google/sync"), manager, null, 200).get("lastSyncOk").asBoolean()).isTrue();
        JsonNode pulled = json(get("/calendar/events/" + demo), admin, null, 200);
        assertThat(pulled.get("title").asText()).isEqualTo("Demo v3 (from Google)");
        assertThat(Instant.parse(pulled.get("start").asText())).isEqualTo(Instant.parse("2030-01-21T08:00:00Z"));
        assertThat(texts(pulled.get("guests"), "email")).containsExactly("boss@example.test");
        assertThat(pulled.get("origin").asText()).isEqualTo("BENTO");
        assertThat(texts(json(get("/calendar/events?from=2030-01-25&to=2030-01-25"), admin, null, 200), "title")).containsExactly("Lunch");
        assertThat(fakeGoogle.writes()).hasSize(writes);
        // The incremental read used the sync token.
        assertThat(fakeGoogle.requests().stream().filter(r -> r.method().equals("GET") && r.query().containsKey("syncToken"))).isNotEmpty();

        // Both changed. Google refuses Bento's change for now, so it waits...
        fakeGoogle.failNextWrites(1);
        JsonNode waiting = json(put("/calendar/events/" + demo), admin, meeting("Demo v4 (from Bento)", "2030-01-21T09:00:00+01:00",
                "2030-01-21T10:00:00+01:00", ""), 200);
        assertThat(waiting.get("sync").asText()).isEqualTo("PENDING");
        assertThat(waiting.get("syncError").asText()).isEqualTo("Backend Error");
        assertThat(json(get("/calendar/google"), admin, null, 200).get("pending").asInt()).isEqualTo(1);
        // ...and Google's copy was changed before it: Bento's later change wins and replaces it.
        fakeGoogle.remoteSave(demoGoogleId, "Demo (older Google edit)", "2030-01-21T09:00:00+01:00", "2030-01-21T10:00:00+01:00",
                Instant.now().minusSeconds(3600));
        json(post("/calendar/google/sync"), admin, null, 200);
        assertThat(json(get("/calendar/events/" + demo), admin, null, 200).get("title").asText()).isEqualTo("Demo v4 (from Bento)");
        assertThat(json(get("/calendar/events/" + demo), admin, null, 200).get("sync").asText()).isEqualTo("SYNCED");
        assertThat(fakeGoogle.event(demoGoogleId).get("summary").asText()).isEqualTo("Demo v4 (from Bento)");
        // The other way round: Google's change is the later one, so Bento's waiting change gives way.
        fakeGoogle.failNextWrites(1);
        json(put("/calendar/events/" + demo), admin, meeting("Demo v5 (from Bento)", "2030-01-21T09:00:00+01:00", "2030-01-21T10:00:00+01:00", ""), 200);
        fakeGoogle.remoteSave(demoGoogleId, "Demo v6 (later Google edit)", "2030-01-21T09:00:00+01:00", "2030-01-21T10:00:00+01:00",
                Instant.now().plusSeconds(3600));
        json(post("/calendar/google/sync"), admin, null, 200);
        assertThat(json(get("/calendar/events/" + demo), admin, null, 200).get("title").asText()).isEqualTo("Demo v6 (later Google edit)");
        assertThat(fakeGoogle.event(demoGoogleId).get("summary").asText()).isEqualTo("Demo v6 (later Google edit)");
        assertThat(json(get("/calendar/google"), admin, null, 200).get("pending").asInt()).isZero();

        // Deleted in Google: gone from Bento. Deleted in Bento: cancelled in Google.
        fakeGoogle.remoteCancel(lunch);
        json(post("/calendar/google/sync"), admin, null, 200);
        assertThat(json(get("/calendar/events?from=2030-01-25&to=2030-01-25"), admin, null, 200)).isEmpty();
        json(delete("/calendar/events/" + demo), admin, null, 204);
        FakeGoogle.Request removal = fakeGoogle.writes().get(fakeGoogle.writes().size() - 1);
        assertThat(removal.method()).isEqualTo("DELETE");
        assertThat(removal.query()).containsEntry("sendUpdates", "all");
        assertThat(fakeGoogle.event(demoGoogleId).get("status").asText()).isEqualTo("cancelled");
        json(post("/calendar/google/sync"), admin, null, 200);
        json(get("/calendar/events/" + demo), admin, null, 404);
        // An event deleted on Google while Bento changes it: deleted here too.
        fakeGoogle.remoteCancel(theirs);
        String dentist = january.get(1).get("id").asText();
        json(put("/calendar/events/" + dentist), admin, meeting("Dentist (moved)", "2030-01-13T15:00:00+01:00", "2030-01-13T16:00:00+01:00", ""), 404);

        // Google forgets its sync tokens: a full read, and nothing is lost or doubled.
        fakeGoogle.expireSyncTokens();
        assertThat(json(post("/calendar/google/sync"), admin, null, 200).get("lastSyncOk").asBoolean()).isTrue();
        assertThat(texts(json(get("/calendar/events?from=2030-01-01&to=2030-01-31"), admin, null, 200), "title"))
                .containsExactly("Before Google", "Fair");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM calendar_event WHERE organization_id = ? AND deleted_at IS NULL", Integer.class, org))
                .isEqualTo(2);

        // Access withdrawn on Google's side: the sync stops and says a person must connect again.
        fakeGoogle.withdrawAccess();
        JsonNode broken = json(post("/calendar/google/sync"), admin, null, 200);
        assertThat(broken.get("status").asText()).isEqualTo("NEEDS_RECONNECT");
        assertThat(broken.get("lastSyncOk").asBoolean()).isFalse();
        // The calendar keeps working on its own.
        assertThat(json(post("/calendar/events"), admin, meeting("Offline", "2030-01-28T09:00:00+01:00", "2030-01-28T10:00:00+01:00", ""), 201)
                .get("sync").asText()).isEqualTo("LOCAL");

        // Disconnecting forgets the token and keeps the events.
        json(delete("/calendar/google"), manager, null, 403);
        JsonNode off = json(delete("/calendar/google"), admin, null, 200);
        assertThat(off.get("status").asText()).isEqualTo("DISCONNECTED");
        assertThat(jdbc.queryForObject("SELECT refresh_token_enc FROM calendar_google_account WHERE organization_id = ?", String.class, org)).isNull();
        assertThat(texts(json(get("/calendar/events?from=2030-01-01&to=2030-01-31"), admin, null, 200), "title"))
                .containsExactly("Before Google", "Fair", "Offline");
        int before = fakeGoogle.requests().size();
        json(post("/calendar/events"), admin, meeting("After", "2030-01-29T09:00:00+01:00", "2030-01-29T10:00:00+01:00", ""), 201);
        json(post("/calendar/google/sync"), admin, null, 200);
        assertThat(fakeGoogle.requests()).hasSize(before);
    }

    @Test
    void anApiTokenReadsOrWritesTheCalendarByItsScope() throws Exception {
        String admin = signUpAndLogin();
        String reader = json(post("/api-tokens"), admin, "{\"name\": \"reader\", \"scopes\": [\"calendar:read\"]}", 201).get("token").asText();
        String writer = json(post("/api-tokens"), admin, "{\"name\": \"writer\", \"scopes\": [\"calendar:write\"]}", 201).get("token").asText();
        String other = json(post("/api-tokens"), admin, "{\"name\": \"tasks\", \"scopes\": [\"tasks:read\"]}", 201).get("token").asText();
        String body = meeting("By an agent", "2031-03-03T10:00:00Z", "2031-03-03T11:00:00Z", "");

        json(post("/calendar/events"), reader, body, 403);
        String id = json(post("/calendar/events"), writer, body, 201).get("id").asText();
        assertThat(json(get("/calendar/events?from=2031-03-01&to=2031-03-31"), reader, null, 200)).hasSize(1);
        json(get("/calendar/feed?from=2031-03-01&to=2031-03-31"), reader, null, 200);
        json(get("/calendar/events?from=2031-03-01&to=2031-03-31"), other, null, 403);
        // Connecting a mailbox is never a token's business.
        json(get("/calendar/google/connect-url"), writer, null, 403);
        json(delete("/calendar/events/" + id), reader, null, 403);
        json(delete("/calendar/events/" + id), writer, null, 204);
    }

    @Test
    void aStoredTokenIsUnreadableWithoutTheKeyAndAStateCannotBeForged() {
        String sealed = cipher.encrypt("secret-value");
        assertThat(sealed).doesNotContain("secret-value");
        assertThat(cipher.encrypt("secret-value")).isNotEqualTo(sealed); // a fresh nonce each time
        assertThat(cipher.decrypt(sealed)).isEqualTo("secret-value");
        String tampered = sealed.substring(0, sealed.length() - 4) + (sealed.endsWith("AAAA") ? "BBBB" : "AAAA");
        assertThatThrownBy(() -> cipher.decrypt(tampered)).isInstanceOf(IllegalStateException.class);
        assertThat(cipher.verify("payload", cipher.sign("payload"))).isTrue();
        assertThat(cipher.verify("payload2", cipher.sign("payload"))).isFalse();
    }
}
