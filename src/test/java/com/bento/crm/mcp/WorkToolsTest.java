package com.bento.crm.mcp;

import com.bento.crm.support.IntegrationTestBase;
import com.fasterxml.jackson.databind.JsonNode;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.ResultActions;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The work tools: deals, missions, tickets, checklists, drive and automation, and their scope guards. */
class WorkToolsTest extends IntegrationTestBase {

    private static final AtomicInteger IDS = new AtomicInteger();

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void listsTheWorkTools() throws Exception {
        String token = token(signUpAndLogin(), "[\"sales:read\"]");
        JsonNode result = result(rpc(token, "tools/list", "{}"));
        List<String> names = new ArrayList<>();
        result.path("tools").forEach(t -> names.add(t.path("name").asText()));
        assertThat(names).contains("deals_list", "deals_create", "deals_update", "deals_log_activity", "missions_list",
                "missions_create", "missions_update", "tickets_list", "tickets_create", "tickets_reply", "tickets_close",
                "checklists_list", "checklists_create", "checklists_check_item", "drive_search", "drive_create_folder",
                "drive_move_file", "automation_list", "automation_create", "automation_set_enabled");
    }

    @Test
    void dealsAreCreatedMovedAndLogged() throws Exception {
        String jwt = signUpAndLogin();
        String agent = token(jwt, "[\"partners:write\", \"sales:write\"]");
        String partnerId = customer(agent, "Riad Bleu");
        String owner = userIdOf(jwt).toString();

        String deal = text(call(agent, "deals_create", """
                {"partnerId": "%s", "title": "Site web", "amount": 15000, "currency": "MAD"}
                """.formatted(partnerId)));
        String dealId = JsonPath.read(deal, "$.id");
        assertThat((String) JsonPath.read(deal, "$.stage")).isEqualTo("OPEN");
        assertThat((String) JsonPath.read(deal, "$.partnerName")).isEqualTo("Riad Bleu");

        String moved = text(call(agent, "deals_update", """
                {"dealId": "%s", "stage": "closed_lost", "amount": 18000, "expectedDeliveryDate": "2027-01-15", "ownerUserId": "%s"}
                """.formatted(dealId, owner)));
        assertThat((String) JsonPath.read(moved, "$.stage")).isEqualTo("CLOSED_LOST");
        assertThat(JsonPath.read(moved, "$.amount").toString()).startsWith("18000");
        assertThat((String) JsonPath.read(moved, "$.expectedDeliveryDate")).isEqualTo("2027-01-15");
        assertThat((String) JsonPath.read(moved, "$.ownerUserId")).isEqualTo(owner);
        assertThat((String) JsonPath.read(moved, "$.title")).isEqualTo("Site web");

        String activity = text(call(agent, "deals_log_activity", """
                {"dealId": "%s", "type": "call", "notes": "Budget trop serré", "date": "2026-12-10", "durationMinutes": 15}
                """.formatted(dealId)));
        assertThat((String) JsonPath.read(activity, "$.type")).isEqualTo("CALL");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM deal_activity WHERE deal_id = ?", Integer.class,
                UUID.fromString(dealId))).isEqualTo(1);

        String listed = text(call(agent, "deals_list", "{\"stage\": \"CLOSED_LOST\"}"));
        assertThat(listed).contains(dealId);
    }

    @Test
    void missionsAreCreatedAndUpdated() throws Exception {
        String agent = token(signUpAndLogin(), "[\"partners:write\"]");
        String partnerId = customer(agent, "Atlas SARL");
        String mission = text(call(agent, "missions_create", """
                {"partnerId": "%s", "name": "Bilan 2026", "dueDate": "2027-03-31", "feeAmount": 8000}
                """.formatted(partnerId)));
        String missionId = JsonPath.read(mission, "$.id");
        assertThat((String) JsonPath.read(mission, "$.status")).isEqualTo("PLANNED");

        String updated = text(call(agent, "missions_update", """
                {"missionId": "%s", "status": "in_progress", "startDate": "2027-01-05"}
                """.formatted(missionId)));
        assertThat((String) JsonPath.read(updated, "$.status")).isEqualTo("IN_PROGRESS");
        assertThat((String) JsonPath.read(updated, "$.startDate")).isEqualTo("2027-01-05");
        assertThat((String) JsonPath.read(updated, "$.name")).isEqualTo("Bilan 2026");

        assertThat(text(call(agent, "missions_list", "{\"status\": \"IN_PROGRESS\"}"))).contains(missionId);
    }

    @Test
    void ticketsAreOpenedAnsweredAndClosed() throws Exception {
        String agent = token(signUpAndLogin(), "[\"partners:write\", \"tickets:write\"]");
        String partnerId = customer(agent, "Client Ticket");
        String ticket = text(call(agent, "tickets_create", """
                {"title": "Facture introuvable", "priority": "high", "partnerId": "%s"}
                """.formatted(partnerId)));
        String ticketId = JsonPath.read(ticket, "$.id");
        assertThat((String) JsonPath.read(ticket, "$.status")).isEqualTo("OPEN");

        String reply = text(call(agent, "tickets_reply", """
                {"ticketId": "%s", "content": "Nous vous la renvoyons aujourd'hui."}
                """.formatted(ticketId)));
        assertThat((Boolean) JsonPath.read(reply, "$.internal")).isFalse();

        String closed = text(call(agent, "tickets_close", """
                {"ticketId": "%s", "resolution": "Facture renvoyée"}
                """.formatted(ticketId)));
        assertThat((String) JsonPath.read(closed, "$.status")).isEqualTo("CLOSED");
        assertThat((String) JsonPath.read(closed, "$.resolution")).isEqualTo("Facture renvoyée");
        assertThat((String) JsonPath.read(closed, "$.priority")).isEqualTo("HIGH");
        assertThat((String) JsonPath.read(closed, "$.relatedEntityId")).isEqualTo(partnerId);

        assertThat(text(call(agent, "tickets_list", "{\"status\": \"CLOSED\"}"))).contains(ticketId);
    }

    @Test
    void checklistItemsAreTickedOff() throws Exception {
        String agent = token(signUpAndLogin(), "[\"partners:write\"]");
        String partnerId = customer(agent, "Client Pièces");
        String checklist = text(call(agent, "checklists_create", """
                {"partnerId": "%s", "title": "Pièces de novembre", "documents": ["Relevé bancaire", "Factures d'achat"]}
                """.formatted(partnerId)));
        String checklistId = JsonPath.read(checklist, "$.id");
        List<String> items = JsonPath.read(checklist, "$.documents[*].id");
        assertThat(items).hasSize(2);

        JsonNode reject = result(call(agent, "checklists_check_item",
                "{\"itemId\": \"%s\", \"decision\": \"REJECTED\", \"note\": \"illisible\"}".formatted(items.get(0))));
        assertThat(reject.path("isError").asBoolean()).isTrue();

        String one = text(call(agent, "checklists_check_item", "{\"itemId\": \"%s\"}".formatted(items.get(0))));
        assertThat((String) JsonPath.read(one, "$.status")).isEqualTo("OPEN");
        String two = text(call(agent, "checklists_check_item",
                "{\"itemId\": \"%s\", \"note\": \"reçu par email\"}".formatted(items.get(1))));
        assertThat((String) JsonPath.read(two, "$.status")).isEqualTo("COMPLETE");

        String listed = text(call(agent, "checklists_list", "{\"checklistId\": \"%s\"}".formatted(checklistId)));
        assertThat(listed).contains("ACCEPTED").doesNotContain("MISSING");
    }

    @Test
    void driveFoldersAreCreatedAndFilesMoved() throws Exception {
        String jwt = signUpAndLogin();
        String agent = token(jwt, "[\"files:read\", \"files:write\"]");
        String folder = text(call(agent, "drive_create_folder", "{\"name\": \"Contrats 2026\"}"));
        String folderId = JsonPath.read(folder, "$.id");

        String uploaded = mockMvc.perform(multipart("/drive/files")
                        .file(new MockMultipartFile("file", "contrat-atlas.pdf", "application/pdf",
                                "%PDF-1.4 test".getBytes(StandardCharsets.UTF_8)))
                        .header("Authorization", "Bearer " + jwt))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        String fileId = JsonPath.read(uploaded, "$.id");

        String found = text(call(agent, "drive_search", "{\"query\": \"atlas\", \"type\": \"pdf\"}"));
        assertThat(found).contains(fileId);
        assertThat(text(call(agent, "drive_search", "{\"query\": \"atlas\", \"type\": \"xlsx\"}"))).doesNotContain(fileId);
        assertThat(text(call(agent, "drive_search", "{\"query\": \"contrats\"}"))).contains(folderId);

        String moved = text(call(agent, "drive_move_file",
                "{\"fileId\": \"%s\", \"folderId\": \"%s\"}".formatted(fileId, folderId)));
        assertThat((String) JsonPath.read(moved, "$.folderId")).isEqualTo(folderId);
        assertThat(text(call(agent, "drive_search", "{\"folderId\": \"%s\"}".formatted(folderId)))).contains(fileId);
    }

    @Test
    void automationRulesAreCreatedAndSwitchedOff() throws Exception {
        String agent = token(signUpAndLogin(), "[\"automation:write\"]");
        String rule = text(call(agent, "automation_create", """
                {"name": "Relance gros deals", "trigger": "deal_created", "taskTitle": "Appeler le client",
                 "conditions": [{"field": "stage", "operator": "equals", "value": "OPEN"}]}
                """));
        String ruleId = JsonPath.read(rule, "$.id");
        assertThat((Boolean) JsonPath.read(rule, "$.enabled")).isTrue();
        assertThat((String) JsonPath.read(rule, "$.actions.createTask.title")).isEqualTo("Appeler le client");

        String off = text(call(agent, "automation_set_enabled", "{\"ruleId\": \"%s\", \"enabled\": false}".formatted(ruleId)));
        assertThat((Boolean) JsonPath.read(off, "$.enabled")).isFalse();
        assertThat((String) JsonPath.read(off, "$.trigger")).isEqualTo("DEAL_CREATED");
        assertThat((String) JsonPath.read(off, "$.conditions.conditions[0].field")).isEqualTo("stage");

        assertThat(text(call(agent, "automation_list", "{}"))).contains(ruleId);
    }

    @Test
    void aReadOnlyTokenCannotWrite() throws Exception {
        String jwt = signUpAndLogin();
        String writer = token(jwt, "[\"partners:write\"]");
        String partnerId = customer(writer, "Client RO");
        String readOnly = token(jwt, "[\"sales:read\", \"tickets:read\", \"partners:read\", \"files:read\", \"automation:read\"]");
        String id = UUID.randomUUID().toString();
        String[][] writes = {
                {"deals_create", "{\"partnerId\": \"%s\", \"title\": \"x\"}".formatted(partnerId), "sales:write"},
                {"deals_update", "{\"dealId\": \"%s\", \"stage\": \"OPEN\"}".formatted(id), "sales:write"},
                {"deals_log_activity", "{\"dealId\": \"%s\", \"type\": \"NOTE\", \"notes\": \"x\"}".formatted(id), "sales:write"},
                {"missions_create", "{\"partnerId\": \"%s\", \"name\": \"x\"}".formatted(partnerId), "partners:write"},
                {"missions_update", "{\"missionId\": \"%s\", \"status\": \"DONE\"}".formatted(id), "partners:write"},
                {"tickets_create", "{\"title\": \"x\"}", "tickets:write"},
                {"tickets_reply", "{\"ticketId\": \"%s\", \"content\": \"x\"}".formatted(id), "tickets:write"},
                {"tickets_close", "{\"ticketId\": \"%s\"}".formatted(id), "tickets:write"},
                {"checklists_create", "{\"partnerId\": \"%s\", \"documents\": [\"x\"], \"title\": \"x\"}".formatted(partnerId), "partners:write"},
                {"checklists_check_item", "{\"itemId\": \"%s\"}".formatted(id), "partners:write"},
                {"drive_create_folder", "{\"name\": \"x\"}", "files:write"},
                {"drive_move_file", "{\"fileId\": \"%s\"}".formatted(id), "files:write"},
                {"automation_create", "{\"name\": \"x\", \"trigger\": \"DEAL_CREATED\", \"taskTitle\": \"x\"}", "automation:write"},
                {"automation_set_enabled", "{\"ruleId\": \"%s\", \"enabled\": true}".formatted(id), "automation:write"}};
        for (String[] w : writes) {
            JsonNode r = result(call(readOnly, w[0], w[1]));
            assertThat(r.path("isError").asBoolean()).as(w[0] + ": " + r).isTrue();
            assertThat(r.path("content").path(0).path("text").asText()).as(w[0]).contains(w[2]);
        }
        for (String[] c : List.of(new String[]{"deals_list", "{}"}, new String[]{"missions_list", "{}"},
                new String[]{"tickets_list", "{}"}, new String[]{"checklists_list", "{}"},
                new String[]{"drive_search", "{}"}, new String[]{"automation_list", "{}"})) {
            JsonNode r = result(call(readOnly, c[0], c[1]));
            assertThat(r.path("isError").asBoolean(false)).as(c[0] + ": " + r).isFalse();
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM deal WHERE partner_id = ?", Integer.class,
                UUID.fromString(partnerId))).isZero();
    }

    // --- helpers -------------------------------------------------------------------------------

    private String customer(String token, String name) throws Exception {
        return JsonPath.read(text(call(token, "crm_create_partner",
                "{\"type\": \"CUSTOMER\", \"name\": \"%s\"}".formatted(name))), "$.id");
    }

    private ResultActions rpc(String bearer, String method, String params) throws Exception {
        return mockMvc.perform(post("/mcp")
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM)
                .header("Authorization", "Bearer " + bearer)
                .content("{\"jsonrpc\": \"2.0\", \"id\": %d, \"method\": \"%s\", \"params\": %s}"
                        .formatted(IDS.incrementAndGet(), method, params)));
    }

    private ResultActions call(String token, String tool, String arguments) throws Exception {
        return rpc(token, "tools/call", "{\"name\": \"%s\", \"arguments\": %s}".formatted(tool, arguments));
    }

    private JsonNode result(ResultActions actions) throws Exception {
        String body = actions.andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        JsonNode json = objectMapper.readTree(body);
        assertThat(json.has("error")).as("JSON-RPC error: " + body).isFalse();
        return json.path("result");
    }

    private String text(ResultActions actions) throws Exception {
        JsonNode r = result(actions);
        assertThat(r.path("isError").asBoolean(false)).as(r.toString()).isFalse();
        return r.path("content").path(0).path("text").asText();
    }

    private String token(String jwt, String scopes) throws Exception {
        return JsonPath.read(mockMvc.perform(post("/api-tokens").header("Authorization", "Bearer " + jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\": \"agent\", \"scopes\": %s}".formatted(scopes)))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString(), "$.token");
    }
}
