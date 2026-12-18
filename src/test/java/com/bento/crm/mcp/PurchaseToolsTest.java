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
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Payments, expenses, expense reports, purchase orders and products through MCP. */
class PurchaseToolsTest extends IntegrationTestBase {

    private static final AtomicInteger IDS = new AtomicInteger();

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void listsThePurchaseTools() throws Exception {
        String token = token(signUpAndLogin(), "[\"payments:read\"]");
        JsonNode result = result(rpc(token, "tools/list", "{}"));
        List<String> names = new ArrayList<>();
        result.path("tools").forEach(t -> names.add(t.path("name").asText()));
        assertThat(names).contains("payments_record_received", "payments_record_to_supplier", "expenses_list",
                "expenses_create", "expense_reports_create", "purchase_orders_list", "purchase_orders_create",
                "products_list", "products_create", "products_update");
    }

    @Test
    void aCustomerInvoiceIsPaidInTwoPayments() throws Exception {
        String jwt = signUpAndLogin();
        String agent = token(jwt, "[\"payments:write\", \"invoices:read\"]");
        String customer = partner(jwt, "CUSTOMER", "Riad Bleu");
        String invoice = invoice(jwt, "CUSTOMER", customer, 1000);

        String part = text(call(agent, "payments_record_received", """
                {"invoiceId": "%s", "amount": 400, "date": "2026-12-01", "method": "cheque", "reference": "CHQ 123"}
                """.formatted(invoice)));
        assertThat((String) JsonPath.read(part, "$.invoiceStatus")).isEqualTo("PARTIALLY_PAID");
        assertThat((String) JsonPath.read(part, "$.method")).isEqualTo("CHECK");
        assertThat(new BigDecimal(JsonPath.read(part, "$.remainingDue").toString())).isEqualByComparingTo("600");

        JsonNode tooMuch = result(call(agent, "payments_record_received",
                "{\"invoiceId\": \"%s\", \"amount\": 700}".formatted(invoice)));
        assertThat(tooMuch.path("isError").asBoolean()).isTrue();
        assertThat(tooMuch.path("content").path(0).path("text").asText()).contains("600");

        String rest = text(call(agent, "payments_record_received", "{\"invoiceId\": \"%s\"}".formatted(invoice)));
        assertThat((String) JsonPath.read(rest, "$.invoiceStatus")).isEqualTo("PAID");
        assertThat(new BigDecimal(JsonPath.read(rest, "$.amount").toString())).isEqualByComparingTo("600");
        assertThat(jdbc.queryForObject("SELECT status FROM invoice WHERE id = ?", String.class, UUID.fromString(invoice)))
                .isEqualTo("PAID");

        JsonNode wrong = result(call(agent, "payments_record_to_supplier", "{\"invoiceId\": \"%s\"}".formatted(invoice)));
        assertThat(wrong.path("isError").asBoolean()).isTrue();
    }

    @Test
    void aVendorBillIsPaid() throws Exception {
        String jwt = signUpAndLogin();
        String agent = token(jwt, "[\"payments:write\"]");
        String vendor = partner(jwt, "VENDOR", "Atlas Fournitures");
        String bill = invoice(jwt, "VENDOR", vendor, 2500);
        String paid = text(call(agent, "payments_record_to_supplier", """
                {"invoiceId": "%s", "method": "transfer", "reference": "VIR-77"}
                """.formatted(bill)));
        assertThat((String) JsonPath.read(paid, "$.invoiceStatus")).isEqualTo("PAID");
        assertThat((String) JsonPath.read(paid, "$.invoiceType")).isEqualTo("VENDOR");
        assertThat(new BigDecimal(JsonPath.read(paid, "$.amount").toString())).isEqualByComparingTo("2500");
    }

    @Test
    void anExpenseIsRecordedWithItsReceipt_andListed() throws Exception {
        String jwt = signUpAndLogin();
        String agent = token(jwt, "[\"payments:write\", \"files:write\"]");
        String uploaded = mockMvc.perform(multipart("/files")
                        .file(new MockMultipartFile("file", "ticket.pdf", "application/pdf",
                                "%PDF-1.4 test".getBytes(StandardCharsets.UTF_8)))
                        .param("ownerEntityType", "PARTNER").param("ownerEntityId", partner(jwt, "VENDOR", "Afriquia"))
                        .header("Authorization", "Bearer " + jwt))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        String fileId = JsonPath.read(uploaded, "$.id");

        String expense = text(call(agent, "expenses_create", """
                {"amount": 120, "vatAmount": 20, "category": "fuel", "date": "2026-12-03", "method": "cash",
                 "vendorName": "Afriquia", "receiptFileId": "%s"}
                """.formatted(fileId)));
        String expenseId = JsonPath.read(expense, "$.id");
        assertThat((String) JsonPath.read(expense, "$.category")).isEqualTo("FUEL");
        assertThat((String) JsonPath.read(expense, "$.costCenter")).isEqualTo("ADM");
        assertThat((String) JsonPath.read(expense, "$.paymentMethod")).isEqualTo("CASH");
        assertThat(jdbc.queryForMap("SELECT owner_entity_type, owner_entity_id FROM stored_file WHERE id = ?",
                UUID.fromString(fileId)))
                .containsEntry("owner_entity_type", "EXPENSE")
                .containsEntry("owner_entity_id", UUID.fromString(expenseId));

        String list = text(call(agent, "expenses_list", "{\"category\": \"FUEL\"}"));
        assertThat(list).contains(expenseId).contains("Afriquia");
    }

    @Test
    void anExpenseReportIsCreatedWithItsLines() throws Exception {
        String agent = token(signUpAndLogin(), "[\"payments:write\"]");
        String report = text(call(agent, "expense_reports_create", """
                {"employeeName": "Karim Alami", "title": "Mission Tanger", "periodFrom": "2026-12-01",
                 "periodTo": "2026-12-05", "costCenter": "COM",
                 "lines": [{"date": "2026-12-02", "category": "MEALS", "description": "Déjeuner client", "amount": 240},
                           {"date": "2026-12-03", "category": "TRAVEL", "description": "Taxi", "amount": 100, "vatAmount": 0}]}
                """));
        assertThat((String) JsonPath.read(report, "$.status")).isEqualTo("DRAFT");
        assertThat((Integer) JsonPath.read(report, "$.lines")).isEqualTo(2);
        assertThat(new BigDecimal(JsonPath.read(report, "$.totalTtc").toString())).isEqualByComparingTo("340");
        assertThat(new BigDecimal(JsonPath.read(report, "$.totalVat").toString())).isEqualByComparingTo("40");
    }

    @Test
    void aPurchaseOrderIsCreatedAndListed() throws Exception {
        String jwt = signUpAndLogin();
        String agent = token(jwt, "[\"purchases:write\"]");
        String vendor = partner(jwt, "VENDOR", "Maroc Hardware");
        String customer = partner(jwt, "CUSTOMER", "Riad Bleu");
        String deal = objectMapper.readTree(mockMvc.perform(post("/deals")
                        .header("Authorization", "Bearer " + jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"partnerId\": \"" + customer + "\", \"title\": \"Équipement\", \"stage\": \"OPEN\", \"amount\": 5000}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).get("id").asText();

        String po = text(call(agent, "purchase_orders_create", """
                {"vendorPartnerId": "%s", "dealId": "%s",
                 "lines": [{"product": "Écrans", "quantity": 4, "unitCost": 1000}]}
                """.formatted(vendor, deal)));
        assertThat((String) JsonPath.read(po, "$.status")).isEqualTo("DRAFT");
        assertThat((String) JsonPath.read(po, "$.orderNumber")).isNotBlank();
        assertThat((String) JsonPath.read(po, "$.vendorName")).isEqualTo("Maroc Hardware");
        assertThat(new BigDecimal(JsonPath.read(po, "$.subtotalHt").toString())).isEqualByComparingTo("4000");
        assertThat(new BigDecimal(JsonPath.read(po, "$.totalTtc").toString())).isEqualByComparingTo("4800");

        String list = text(call(agent, "purchase_orders_list", "{}"));
        assertThat(list).contains((String) JsonPath.read(po, "$.id"));
    }

    @Test
    void aProductIsCreatedThenRepriced() throws Exception {
        String agent = token(signUpAndLogin(), "[\"partners:write\"]");
        String created = text(call(agent, "products_create", """
                {"name": "Câble HDMI", "unitPrice": 80, "costPrice": 35, "category": "Accessoires"}
                """));
        String productId = JsonPath.read(created, "$.id");
        assertThat((String) JsonPath.read(created, "$.sku")).startsWith("CABLE-HDMI-");
        assertThat(new BigDecimal(JsonPath.read(created, "$.vatRatePercent").toString())).isEqualByComparingTo("20");

        String updated = text(call(agent, "products_update", """
                {"productId": "%s", "unitPrice": 95, "vatRatePercent": 10}
                """.formatted(productId)));
        assertThat(new BigDecimal(JsonPath.read(updated, "$.unitPriceHt").toString())).isEqualByComparingTo("95");
        assertThat(new BigDecimal(JsonPath.read(updated, "$.costPriceHt").toString())).isEqualByComparingTo("35");
        assertThat(new BigDecimal(JsonPath.read(updated, "$.vatRatePercent").toString())).isEqualByComparingTo("10");
        assertThat((String) JsonPath.read(updated, "$.name")).isEqualTo("Câble HDMI");

        String list = text(call(agent, "products_list", "{\"search\": \"hdmi\"}"));
        assertThat(list).contains(productId);
    }

    @Test
    void aReadOnlyTokenCannotWrite() throws Exception {
        String jwt = signUpAndLogin();
        String readOnly = token(jwt, "[\"payments:read\", \"purchases:read\", \"partners:read\"]");
        String customer = partner(jwt, "CUSTOMER", "Riad Bleu");
        String invoice = invoice(jwt, "CUSTOMER", customer, 1000);
        JsonNode denied = result(call(readOnly, "payments_record_received", "{\"invoiceId\": \"%s\"}".formatted(invoice)));
        assertThat(denied.path("isError").asBoolean()).isTrue();
        assertThat(denied.path("content").path(0).path("text").asText()).contains("payments:write");
        assertThat(result(call(readOnly, "expenses_create", "{\"amount\": 10, \"category\": \"OTHER\"}"))
                .path("isError").asBoolean()).isTrue();
        assertThat(result(call(readOnly, "products_create", "{\"name\": \"X\", \"unitPrice\": 1}"))
                .path("isError").asBoolean()).isTrue();
        assertThat(jdbc.queryForObject("SELECT status FROM invoice WHERE id = ?", String.class, UUID.fromString(invoice)))
                .isEqualTo("SENT");
        // Reads still work.
        assertThat(result(call(readOnly, "products_list", "{}")).path("isError").asBoolean(false)).isFalse();
        assertThat(result(call(readOnly, "purchase_orders_list", "{}")).path("isError").asBoolean(false)).isFalse();
    }

    // --- helpers -------------------------------------------------------------------------------

    private String partner(String jwt, String type, String name) throws Exception {
        return objectMapper.readTree(mockMvc.perform(post("/partners").header("Authorization", "Bearer " + jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"type\": \"" + type + "\", \"name\": \"" + name + "\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).get("id").asText();
    }

    /** An issued invoice or bill of {@code amount} MAD with no VAT. */
    private String invoice(String jwt, String type, String partnerId, int amount) throws Exception {
        return objectMapper.readTree(mockMvc.perform(post("/invoices").header("Authorization", "Bearer " + jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"type": "%s", "partnerId": "%s", "status": "SENT", "dueDate": "2099-01-31",
                                 "lines": [{"description": "Service", "qty": 1, "unitPrice": %d, "vatRate": 0}]}
                                """.formatted(type, partnerId, amount)))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).get("id").asText();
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
