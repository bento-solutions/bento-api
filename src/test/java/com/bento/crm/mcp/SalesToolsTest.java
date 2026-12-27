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

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The sales document tools: quote, advance, final invoice, issue, credit note, reminders, recurring, delivery. */
class SalesToolsTest extends IntegrationTestBase {

    private static final AtomicInteger IDS = new AtomicInteger();

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void listsTheSalesTools() throws Exception {
        String token = token(signUpAndLogin(), "[\"sales:read\"]");
        JsonNode result = result(rpc(token, "tools/list", "{}"));
        List<String> names = new ArrayList<>();
        result.path("tools").forEach(t -> names.add(t.path("name").asText()));
        assertThat(names).contains("quotes_list", "quotes_create", "invoices_create_advance", "invoices_from_quote",
                "invoices_issue", "invoices_create_credit_note", "invoices_send_reminders", "invoices_create_recurring",
                "delivery_notes_list", "delivery_notes_create");
    }

    @Test
    void signedQuoteToAdvanceToFinalInvoiceToCreditNote() throws Exception {
        String jwt = signUpAndLogin();
        String agent = token(jwt, "[\"partners:write\", \"sales:write\", \"invoices:write\", \"files:write\"]");
        String customerId = JsonPath.read(text(call(agent, "crm_create_partner",
                "{\"type\": \"CUSTOMER\", \"name\": \"Riad Atlas\", \"email\": \"compta@riad-atlas.ma\"}")), "$.id");

        String uploaded = mockMvc.perform(multipart("/files")
                        .file(new MockMultipartFile("file", "devis-signe.pdf", "application/pdf",
                                "%PDF-1.4 signed".getBytes(StandardCharsets.UTF_8)))
                        .param("ownerEntityType", "PARTNER").param("ownerEntityId", customerId)
                        .header("Authorization", "Bearer " + agent))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        String fileId = JsonPath.read(uploaded, "$.id");

        // Quote, signed
        String quote = text(call(agent, "quotes_create", """
                {"partnerId": "%s", "title": "Renovation patio", "amount": 10000, "date": "2026-12-31", "signedFileId": "%s"}
                """.formatted(customerId, fileId)));
        String quoteId = JsonPath.read(quote, "$.id");
        assertThat((String) JsonPath.read(quote, "$.status")).isEqualTo("CONFIRMED");
        assertThat((String) JsonPath.read(quote, "$.signedFileId")).isEqualTo(fileId);
        assertThat(text(call(agent, "quotes_list", "{\"status\": \"CONFIRMED\"}"))).contains(quoteId);

        // Advance of 30 %, then issued
        String advance = text(call(agent, "invoices_create_advance",
                "{\"proposalId\": \"%s\", \"percent\": 30}".formatted(quoteId)));
        String advanceId = JsonPath.read(advance, "$.id");
        assertThat((String) JsonPath.read(advance, "$.kind")).isEqualTo("ADVANCE");
        assertThat((String) JsonPath.read(advance, "$.status")).isEqualTo("DRAFT");
        assertThat(new BigDecimal(JsonPath.read(advance, "$.subtotal").toString())).isEqualByComparingTo("3000");
        String issuedAdvance = text(call(agent, "invoices_issue", "{\"invoiceId\": \"%s\"}".formatted(advanceId)));
        assertThat((String) JsonPath.read(issuedAdvance, "$.status")).isEqualTo("SENT");

        // Final invoice from the quote, advance deducted, then issued
        String fin = text(call(agent, "invoices_from_quote", "{\"proposalId\": \"%s\"}".formatted(quoteId)));
        String finalId = JsonPath.read(fin, "$.id");
        assertThat((String) JsonPath.read(fin, "$.status")).isEqualTo("DRAFT");
        assertThat(new BigDecimal(JsonPath.read(fin, "$.subtotal").toString())).isEqualByComparingTo("7000");
        assertThat((String) JsonPath.read(fin, "$.advancesDeducted[0].advanceInvoiceId")).isEqualTo(advanceId);
        assertThat((String) JsonPath.read(fin, "$.proposalId")).isEqualTo(quoteId);

        String issued = text(call(agent, "invoices_issue", "{\"invoiceId\": \"%s\"}".formatted(finalId)));
        assertThat((String) JsonPath.read(issued, "$.status")).isEqualTo("SENT");
        assertThat((String) JsonPath.read(issued, "$.number")).isNotBlank();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ledger_entry WHERE source_id = ?", Integer.class,
                UUID.fromString(finalId))).isPositive();
        JsonNode again = result(call(agent, "invoices_issue", "{\"invoiceId\": \"%s\"}".formatted(finalId)));
        assertThat(again.path("isError").asBoolean()).isTrue();

        // Reminder for the unpaid invoice
        String reminders = text(call(agent, "invoices_send_reminders",
                "{\"invoiceIds\": [\"%s\"], \"message\": \"Merci de regler\"}".formatted(finalId)));
        assertThat((Integer) JsonPath.read(reminders, "$.remindersSent")).isEqualTo(1);
        assertThat((Boolean) JsonPath.read(reminders, "$.invoices[0].sent")).isTrue();

        // Credit note for the whole invoice
        String cn = text(call(agent, "invoices_create_credit_note",
                "{\"invoiceId\": \"%s\", \"reason\": \"Chantier annule\"}".formatted(finalId)));
        assertThat((String) JsonPath.read(cn, "$.kind")).isEqualTo("CREDIT_NOTE");
        assertThat((String) JsonPath.read(cn, "$.creditedInvoiceId")).isEqualTo(finalId);
        assertThat(new BigDecimal(JsonPath.read(cn, "$.total").toString()))
                .isEqualByComparingTo(new BigDecimal(JsonPath.read(issued, "$.total").toString()));
    }

    @Test
    void aQuoteIsWithVatUnlessAskedWithout() throws Exception {
        String agent = token(signUpAndLogin(), "[\"partners:write\", \"sales:write\", \"invoices:write\"]");
        String customerId = JsonPath.read(text(call(agent, "crm_create_partner",
                "{\"type\": \"CUSTOMER\", \"name\": \"Riad Atlas\"}")), "$.id");

        String usual = text(call(agent, "quotes_create",
                "{\"partnerId\": \"%s\", \"title\": \"Avec\", \"amount\": 1000}".formatted(customerId)));
        assertThat((Boolean) JsonPath.read(usual, "$.withVat")).isTrue();

        String without = text(call(agent, "quotes_create", """
                {"partnerId": "%s", "title": "Sans", "withVat": false,
                 "lines": [{"description": "Conseil", "quantity": 2, "unitPrice": 500, "vatRatePercent": 10}]}
                """.formatted(customerId)));
        String id = JsonPath.read(without, "$.id");
        assertThat((Boolean) JsonPath.read(without, "$.withVat")).isFalse();
        assertThat(new BigDecimal(JsonPath.read(without, "$.amountHt").toString())).isEqualByComparingTo("1000");
        assertThat(jdbc.queryForObject("SELECT with_vat FROM proposal WHERE id = ?", Boolean.class, UUID.fromString(id)))
                .isFalse();
        List<Boolean> listed = JsonPath.read("{\"q\":" + asArray(text(call(agent, "quotes_list", "{}"))) + "}",
                "$.q[?(@.id == '" + id + "')].withVat");
        assertThat(listed).containsExactly(false);
    }

    @Test
    void deliveryNotesAndRecurringInvoices() throws Exception {
        String agent = token(signUpAndLogin(), "[\"partners:write\", \"invoices:write\"]");
        String customerId = JsonPath.read(text(call(agent, "crm_create_partner",
                "{\"type\": \"CUSTOMER\", \"name\": \"Hotel Majorelle\"}")), "$.id");

        String note = text(call(agent, "delivery_notes_create", """
                {"partnerId": "%s", "lines": [{"description": "Chaises teck", "quantity": 12, "unit": "pcs"}],
                 "notes": "Livraison quai B"}
                """.formatted(customerId)));
        String noteId = JsonPath.read(note, "$.id");
        assertThat((String) JsonPath.read(note, "$.status")).isEqualTo("DRAFT");
        assertThat((Integer) JsonPath.read(note, "$.lines")).isEqualTo(1);
        assertThat(text(call(agent, "delivery_notes_list", "{\"partnerId\": \"%s\"}".formatted(customerId)))).contains(noteId);

        String start = LocalDate.now().plusDays(1).toString();
        String recurring = text(call(agent, "invoices_create_recurring", """
                {"partnerId": "%s", "name": "Maintenance mensuelle", "frequency": "monthly", "startDate": "%s",
                 "lines": [{"description": "Maintenance", "quantity": 1, "unitPrice": 1500, "vatRatePercent": 20}]}
                """.formatted(customerId, start)));
        assertThat((String) JsonPath.read(recurring, "$.status")).isEqualTo("ACTIVE");
        assertThat((String) JsonPath.read(recurring, "$.frequency")).isEqualTo("MONTHLY");
        assertThat((Boolean) JsonPath.read(recurring, "$.autoSend")).isFalse();
        assertThat(new BigDecimal(JsonPath.read(recurring, "$.total").toString())).isEqualByComparingTo("1800");
    }

    @Test
    void aReadOnlyTokenCannotWrite() throws Exception {
        String readOnly = token(signUpAndLogin(), "[\"sales:read\", \"invoices:read\"]");
        JsonNode quote = result(call(readOnly, "quotes_create", """
                {"partnerId": "%s", "title": "x", "amount": 1}
                """.formatted(UUID.randomUUID())));
        assertThat(quote.path("isError").asBoolean()).isTrue();
        assertThat(quote.path("content").path(0).path("text").asText()).contains("sales:write");
        JsonNode issue = result(call(readOnly, "invoices_issue", "{\"invoiceId\": \"%s\"}".formatted(UUID.randomUUID())));
        assertThat(issue.path("isError").asBoolean()).isTrue();
        assertThat(issue.path("content").path(0).path("text").asText()).contains("invoices:write");
        JsonNode list = result(call(readOnly, "quotes_list", "{}"));
        assertThat(list.path("isError").asBoolean(false)).as(list.toString()).isFalse();
    }

    /** A list result comes as one JSON array, or as the bare object when it has a single row. */
    private static String asArray(String json) {
        return json.startsWith("[") ? json : "[" + json + "]";
    }

    // --- helpers -------------------------------------------------------------------------------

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
