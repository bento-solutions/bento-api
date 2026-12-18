package com.bento.crm.mcp;

import com.bento.crm.support.IntegrationTestBase;
import com.fasterxml.jackson.databind.JsonNode;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.ResultActions;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The tools that give an agent a record's context and a document's content: the whole contact file,
 * its legal card (merged, never wiped), its people and history; a stored file read in parts; the
 * modules other tools do not reach; and quotes with their lines.
 */
class McpContextToolsTest extends IntegrationTestBase {

    private static final AtomicInteger IDS = new AtomicInteger(1000);

    @Test
    void theOverviewGathersTheWholeContactFile_andTheLegalCardIsMerged() throws Exception {
        String jwt = signUpAndLogin();
        String agent = token(jwt, "[\"partners:read\", \"partners:write\", \"tasks:read\", \"tasks:write\", \"invoices:read\"]");

        String partner = text(call(agent, "crm_create_partner", """
                {"type": "LEAD", "name": "Atlas Distribution", "city": "Casablanca", "stage": "QUALIFIED", "source": "REFERRAL",
                 "temperature": "HOT", "priority": "HIGH", "score": 70, "estimatedDealValue": 48000, "probability": 60,
                 "expectedCloseDate": "2027-02-28", "comments": "Wants a yearly contract"}
                """));
        String id = JsonPath.read(partner, "$.id");

        text(call(agent, "crm_save_customer_card", """
                {"partnerId": "%s", "legalName": "ATLAS DISTRIBUTION SARL", "ice": "001 234 567 000 089", "rc": "345678",
                 "rcCity": "Casablanca", "addressStreet": "12 Rue Ibnou Mounir", "addressCity": "Casablanca", "addressPostalCode": "20000"}
                """.formatted(id)));
        // A second document adds the IF: what was there stays.
        text(call(agent, "crm_save_customer_card", "{\"partnerId\": \"%s\", \"ifNumber\": \"40123456\"}".formatted(id)));
        // A wrong ICE is refused.
        JsonNode bad = result(call(agent, "crm_save_customer_card", "{\"partnerId\": \"%s\", \"ice\": \"12345\"}".formatted(id)));
        assertThat(bad.path("isError").asBoolean()).isTrue();
        assertThat(bad.toString()).contains("ICE has 15 digits");

        text(call(agent, "crm_add_contact", "{\"partnerId\": \"%s\", \"name\": \"Karim Alaoui\", \"jobTitle\": \"DAF\", \"email\": \"karim@atlas.example\"}"
                .formatted(id)));
        text(call(agent, "crm_log_activity", "{\"partnerId\": \"%s\", \"type\": \"CALL\", \"summary\": \"Discussed the renewal\", \"followUpDate\": \"2027-01-10\"}"
                .formatted(id)));
        text(call(agent, "tasks_create", "{\"title\": \"Send the price list\", \"relatedEntityType\": \"PARTNER\", \"relatedEntityId\": \"%s\"}"
                .formatted(id)));
        JsonNode wrongType = result(call(agent, "crm_log_activity", "{\"partnerId\": \"%s\", \"type\": \"PARTY\", \"summary\": \"x\"}".formatted(id)));
        assertThat(wrongType.path("isError").asBoolean()).isTrue();

        String overview = text(call(agent, "crm_partner_overview", "{\"partnerId\": \"%s\"}".formatted(id)));
        assertThat((String) JsonPath.read(overview, "$.partner.stage")).isEqualTo("QUALIFIED");
        assertThat((String) JsonPath.read(overview, "$.partner.source")).isEqualTo("REFERRAL");
        assertThat((String) JsonPath.read(overview, "$.partner.temperature")).isEqualTo("HOT");
        assertThat((String) JsonPath.read(overview, "$.partner.comments")).isEqualTo("Wants a yearly contract");
        assertThat((String) JsonPath.read(overview, "$.partner.expectedCloseDate")).isEqualTo("2027-02-28");
        assertThat((String) JsonPath.read(overview, "$.legalCard.legalName")).isEqualTo("ATLAS DISTRIBUTION SARL");
        assertThat((String) JsonPath.read(overview, "$.legalCard.ice")).isEqualTo("001234567000089");
        assertThat((String) JsonPath.read(overview, "$.legalCard.ifNumber")).isEqualTo("40123456");
        assertThat((String) JsonPath.read(overview, "$.legalCard.rc")).isEqualTo("345678");
        assertThat((String) JsonPath.read(overview, "$.legalCard.addresses[0].streetAddress")).isEqualTo("12 Rue Ibnou Mounir");
        assertThat((String) JsonPath.read(overview, "$.contactPersons[0].name")).isEqualTo("Karim Alaoui");
        assertThat((String) JsonPath.read(overview, "$.latestActivities[0].summary")).isEqualTo("Discussed the renewal");
        assertThat((String) JsonPath.read(overview, "$.openTasks[0].title")).isEqualTo("Send the price list");
        assertThat(overview).contains("unpaidInvoices");

        // crm_get_partner gives the whole record too, and an update changes only what it names.
        text(call(agent, "crm_update_partner", "{\"partnerId\": \"%s\", \"stage\": \"PROPOSAL_SENT\", \"probability\": 75}".formatted(id)));
        String record = text(call(agent, "crm_get_partner", "{\"partnerId\": \"%s\"}".formatted(id)));
        assertThat((String) JsonPath.read(record, "$.stage")).isEqualTo("PROPOSAL_SENT");
        assertThat((Integer) JsonPath.read(record, "$.probability")).isEqualTo(75);
        assertThat((String) JsonPath.read(record, "$.temperature")).isEqualTo("HOT");
        assertThat((String) JsonPath.read(record, "$.city")).isEqualTo("Casablanca");
    }

    @Test
    void aStoredFileIsReadInParts() throws Exception {
        String jwt = signUpAndLogin();
        // The file belongs to a contact: reading it takes the contacts scope as well.
        String agent = token(jwt, "[\"files:read\", \"partners:read\"]");
        StringBuilder long_ = new StringBuilder("CONTRAT DE MAINTENANCE\n");
        while (long_.length() < 26_000) long_.append("Article ").append(long_.length()).append(" : le prestataire intervient sous 48 heures.\n");
        String owner = JsonPath.read(mockMvc.perform(post("/partners").header("Authorization", "Bearer " + jwt)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"type\": \"CUSTOMER\", \"name\": \"Atlas\"}"))
                .andExpect(status().is2xxSuccessful()).andReturn().getResponse().getContentAsString(), "$.id");
        String uploaded = mockMvc.perform(multipart("/files")
                        .file(new MockMultipartFile("file", "contrat.txt", "text/plain", long_.toString().getBytes(StandardCharsets.UTF_8)))
                        .param("ownerEntityType", "PARTNER").param("ownerEntityId", owner)
                        .header("Authorization", "Bearer " + jwt))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        String fileId = JsonPath.read(uploaded, "$.id");

        String first = text(call(agent, "files_read", "{\"fileId\": \"%s\"}".formatted(fileId)));
        assertThat((String) JsonPath.read(first, "$.text")).startsWith("CONTRAT DE MAINTENANCE").hasSize(20_000);
        assertThat((Boolean) JsonPath.read(first, "$.more")).isTrue();
        int next = JsonPath.read(first, "$.nextFromChar");
        String rest = text(call(agent, "files_read", "{\"fileId\": \"%s\", \"fromChar\": %d}".formatted(fileId, next)));
        assertThat((Boolean) JsonPath.read(rest, "$.more")).isFalse();
        assertThat((String) JsonPath.read(rest, "$.text")).endsWith("48 heures.");

        // Another organization's agent cannot read it.
        String stranger = token(signUpAndLogin(), "[\"files:read\", \"partners:read\"]");
        assertThat(result(call(stranger, "files_read", "{\"fileId\": \"%s\"}".formatted(fileId))).path("isError").asBoolean()).isTrue();
    }

    @Test
    void paymentsStockReceivedDocumentsCampaignsAndStatementsAreReadable_andQuotesKeepTheirLines() throws Exception {
        String jwt = signUpAndLogin();
        String agent = token(jwt, "[\"partners:read\", \"partners:write\", \"payments:read\", \"purchases:read\", \"invoices:read\", "
                + "\"whatsapp:read\", \"sales:read\", \"sales:write\"]");
        String id = JsonPath.read(text(call(agent, "crm_create_partner", "{\"type\": \"CUSTOMER\", \"name\": \"Souss Agri\"}")), "$.id");

        assertThat(text(call(agent, "payments_list", "{\"partnerId\": \"%s\"}".formatted(id)))).isEqualTo("[]");
        assertThat(text(call(agent, "stock_levels", "{\"lowOnly\": true}"))).isEqualTo("[]");
        assertThat(text(call(agent, "inbound_documents_list", "{\"status\": \"NEEDS_REVIEW\"}"))).isEqualTo("[]");
        // No token scope grants reading campaigns: refused, with the reason.
        assertThat(result(call(agent, "campaigns_list", "{}")).toString()).contains("CAMPAIGNS_READ");
        String statement = text(call(agent, "crm_partner_statement", "{\"partnerId\": \"%s\"}".formatted(id)));
        assertThat(statement).contains("totals").contains("transactionCount");

        // A quote with its lines: the amount is their total, and the lines are kept.
        String quote = text(call(agent, "quotes_create", """
                {"partnerId": "%s", "title": "Irrigation goutte-à-goutte", "introduction": "Suite à notre visite du 3 décembre.",
                 "lines": [{"description": "Pompe 5 CV", "quantity": 2, "unitPrice": 4500, "vatRatePercent": 20},
                           {"description": "Pose", "quantity": 1, "unitPrice": 1500}]}
                """.formatted(id)));
        assertThat(new java.math.BigDecimal(JsonPath.read(quote, "$.amountHt").toString())).isEqualByComparingTo("10500");
        String quoteId = JsonPath.read(quote, "$.id");
        String stored = mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/proposals/" + quoteId)
                        .header("Authorization", "Bearer " + jwt))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(stored).contains("Pompe 5 CV").contains("Suite à notre visite du 3 décembre.");
        // Neither lines nor an amount: refused.
        assertThat(result(call(agent, "quotes_create", "{\"partnerId\": \"%s\", \"title\": \"Empty\"}".formatted(id)))
                .path("isError").asBoolean()).isTrue();
    }

    // ── helpers ──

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

    /** The successful tool result's JSON text. */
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
