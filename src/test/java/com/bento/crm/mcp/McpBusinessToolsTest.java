package com.bento.crm.mcp;

import com.bento.crm.common.model.UserRole;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The bookkeeping scopes and MCP tools: what each scope opens, the writes, and the guards. */
class McpBusinessToolsTest extends IntegrationTestBase {

    private static final AtomicInteger IDS = new AtomicInteger();

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void eachScopeOpensOnlyItsOwnEndpoints() throws Exception {
        String jwt = signUpAndLogin();
        String invoicesRead = token(jwt, "[\"invoices:read\"]");
        mockMvc.perform(get("/invoices").header("Authorization", "Bearer " + invoicesRead)).andExpect(status().isOk());
        mockMvc.perform(post("/invoices").header("Authorization", "Bearer " + invoicesRead)
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/partners").header("Authorization", "Bearer " + invoicesRead)).andExpect(status().isForbidden());
        mockMvc.perform(get("/ledger/trial-balance").header("Authorization", "Bearer " + invoicesRead))
                .andExpect(status().isForbidden());

        String tasks = token(jwt, "[\"tasks:write\"]");
        mockMvc.perform(get("/tasks").header("Authorization", "Bearer " + tasks)).andExpect(status().isOk());
        mockMvc.perform(delete("/tasks/" + UUID.randomUUID()).header("Authorization", "Bearer " + tasks))
                .andExpect(status().isForbidden());

        String ledger = token(jwt, "[\"ledger:read\"]");
        mockMvc.perform(get("/ledger/trial-balance").header("Authorization", "Bearer " + ledger)).andExpect(status().isOk());
        mockMvc.perform(post("/ledger/years/2025/close").header("Authorization", "Bearer " + ledger))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/payroll-runs").header("Authorization", "Bearer " + ledger)).andExpect(status().isForbidden());
    }

    @Test
    void aTokenCannotGrantMoreThanItsOwnersRole() throws Exception {
        String admin = signUpAndLogin();
        String sales = tokenForNewUser(orgIdOf(admin), UserRole.SALESPERSON);
        mockMvc.perform(post("/api-tokens").header("Authorization", "Bearer " + sales)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\": \"agent\", \"scopes\": [\"payroll:write\"]}"))
                .andExpect(status().isForbidden());
    }

    @Test
    void listsTheBusinessTools() throws Exception {
        String token = token(signUpAndLogin(), "[\"invoices:read\"]");
        JsonNode result = result(rpc(token, "tools/list", "{}"));
        List<String> names = new ArrayList<>();
        result.path("tools").forEach(t -> names.add(t.path("name").asText()));
        assertThat(names).contains("crm_create_partner", "crm_update_partner", "invoices_list", "invoices_get",
                "invoices_aging", "invoices_create_customer_invoice", "invoices_create_vendor_bill", "files_attach",
                "files_list", "tasks_list", "tasks_create", "tasks_update", "payroll_list_employees", "payroll_list_runs",
                "payroll_compute", "payroll_save_run", "ledger_trial_balance", "ledger_vat_summary", "cash_plan");
        // Recording payments was added on request (payments_record_*); nothing deletes or emails an invoice directly.
        assertThat(names).noneMatch(n -> n.contains("delete") || n.contains("send_invoice"));
    }

    @Test
    void booksAVendorBillWithItsOriginal_andRefusesTheSameNumberTwice() throws Exception {
        String jwt = signUpAndLogin();
        String agent = token(jwt, "[\"partners:read\", \"partners:write\", \"invoices:read\", \"invoices:write\", "
                + "\"files:read\", \"files:write\"]");

        String vendor = text(call(agent, "crm_create_partner", """
                {"type": "vendor", "name": "Atlas Fournitures", "email": "factures@atlas.ma"}
                """));
        String vendorId = JsonPath.read(vendor, "$.id");

        String uploaded = mockMvc.perform(multipart("/files")
                        .file(new MockMultipartFile("file", "facture-F-1001.pdf", "application/pdf",
                                "%PDF-1.4 test".getBytes(StandardCharsets.UTF_8)))
                        .param("ownerEntityType", "PARTNER").param("ownerEntityId", vendorId)
                        .header("Authorization", "Bearer " + agent))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        String fileId = JsonPath.read(uploaded, "$.id");

        String bill = text(call(agent, "invoices_create_vendor_bill", """
                {"partnerId": "%s", "invoiceNumber": "F-1001", "invoiceDate": "2026-11-15",
                 "subtotal": 1000, "tax": 200, "total": 1200, "fileId": "%s", "expenseAccount": "6125"}
                """.formatted(vendorId, fileId)));
        String billId = JsonPath.read(bill, "$.id");
        assertThat((String) JsonPath.read(bill, "$.type")).isEqualTo("VENDOR");
        assertThat(JsonPath.read(bill, "$.total").toString()).startsWith("1200");
        assertThat(jdbc.queryForMap("SELECT owner_entity_type, owner_entity_id, partner_id FROM stored_file WHERE id = ?",
                UUID.fromString(fileId)))
                .containsEntry("owner_entity_type", "INVOICE")
                .containsEntry("owner_entity_id", UUID.fromString(billId))
                .containsEntry("partner_id", UUID.fromString(vendorId));

        String detail = text(call(agent, "invoices_get", "{\"invoiceId\": \"%s\"}".formatted(billId)));
        assertThat(detail).contains("facture-F-1001.pdf");

        JsonNode again = result(call(agent, "invoices_create_vendor_bill", """
                {"supplierName": "Atlas Fournitures", "invoiceNumber": "f-1001 ", "total": 1200}
                """));
        assertThat(again.path("isError").asBoolean()).isTrue();
        assertThat(again.path("content").path(0).path("text").asText()).contains("already booked");

        String unpaid = text(call(agent, "invoices_list", "{\"type\": \"VENDOR\", \"unpaidOnly\": true}"));
        assertThat(unpaid).contains("F-1001");
    }

    @Test
    void aBillWithoutAnAccountIsRefusedUntilTheSupplierHasOne() throws Exception {
        String agent = token(signUpAndLogin(), "[\"partners:write\", \"invoices:read\", \"invoices:write\"]");
        String args = """
                {"supplierName": "Jihane Lahlou", "invoiceNumber": "%s", "total": 3000, "subtotal": 3000, "tax": 0,
                 "lines": [{"description": "Direction artistique", "quantity": 1, "unitPrice": 3000, "vatRatePercent": 0}] %s}
                """;
        JsonNode refused = result(call(agent, "invoices_create_vendor_bill", args.formatted("J-1", "")));
        assertThat(refused.path("isError").asBoolean()).isTrue();
        assertThat(refused.path("content").path(0).path("text").asText()).contains("6136");

        String booked = text(call(agent, "invoices_create_vendor_bill", args.formatted("J-1", ", \"expenseAccount\": \"6136\"")));
        assertThat((String) JsonPath.read(booked, "$.expenseAccount")).startsWith("6136");
        // The supplier keeps it: the next bill needs no account.
        String next = text(call(agent, "invoices_create_vendor_bill", args.formatted("J-2", "")));
        assertThat((String) JsonPath.read(next, "$.expenseAccount")).startsWith("6136");

        String moved = text(call(agent, "invoices_set_expense_account",
                "{\"invoiceId\": \"%s\", \"expenseAccount\": \"6144\"}".formatted((String) JsonPath.read(next, "$.id"))));
        assertThat((String) JsonPath.read(moved, "$.expenseAccount")).startsWith("6144");
    }

    @Test
    void customerInvoicesAreDraftsUnlessIssued() throws Exception {
        String jwt = signUpAndLogin();
        String agent = token(jwt, "[\"partners:write\", \"invoices:write\"]");
        String customerId = JsonPath.read(text(call(agent, "crm_create_partner",
                "{\"type\": \"CUSTOMER\", \"name\": \"Riad Bleu\"}")), "$.id");

        String draft = text(call(agent, "invoices_create_customer_invoice", """
                {"partnerId": "%s", "lines": [{"description": "Conseil", "quantity": 2, "unitPrice": 500, "vatRatePercent": 20}]}
                """.formatted(customerId)));
        assertThat((String) JsonPath.read(draft, "$.status")).isEqualTo("DRAFT");
        assertThat(JsonPath.read(draft, "$.total").toString()).startsWith("1200");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ledger_entry WHERE source_id = ?", Integer.class,
                UUID.fromString(JsonPath.read(draft, "$.id")))).isZero();
    }

    @Test
    void missingScopeOrRoleIsAToolError_andOtherOrganizationsStayHidden() throws Exception {
        String jwt = signUpAndLogin();
        String readOnly = token(jwt, "[\"invoices:read\", \"payroll:read\"]");
        JsonNode denied = result(call(readOnly, "invoices_create_customer_invoice",
                "{\"partnerId\": \"%s\", \"lines\": [{\"unitPrice\": 1}]}".formatted(UUID.randomUUID())));
        assertThat(denied.path("isError").asBoolean()).isTrue();
        assertThat(denied.path("content").path(0).path("text").asText()).contains("invoices:write");
        JsonNode save = result(call(readOnly, "payroll_save_run", "{\"period\": \"2026-11\"}"));
        assertThat(save.path("isError").asBoolean()).isTrue();

        String other = token(signUpAndLogin(), "[\"partners:write\", \"invoices:write\"]");
        String foreignCustomer = JsonPath.read(text(call(other, "crm_create_partner",
                "{\"type\": \"CUSTOMER\", \"name\": \"Secret Client\"}")), "$.id");
        String foreignInvoice = JsonPath.read(text(call(other, "invoices_create_customer_invoice", """
                {"partnerId": "%s", "lines": [{"description": "x", "unitPrice": 10}]}
                """.formatted(foreignCustomer))), "$.id");
        JsonNode hidden = result(call(readOnly, "invoices_get", "{\"invoiceId\": \"%s\"}".formatted(foreignInvoice)));
        assertThat(hidden.path("isError").asBoolean()).isTrue();
        assertThat(hidden.toString()).doesNotContain("Secret Client");
    }

    @Test
    void tasksCanBeCreatedAndUpdated() throws Exception {
        String agent = token(signUpAndLogin(), "[\"tasks:write\"]");
        String task = text(call(agent, "tasks_create", """
                {"title": "Relancer Atlas", "dueDate": "2026-12-20", "priority": "urgent"}
                """));
        String taskId = JsonPath.read(task, "$.id");
        String updated = text(call(agent, "tasks_update", "{\"taskId\": \"%s\", \"status\": \"DONE\"}".formatted(taskId)));
        assertThat((String) JsonPath.read(updated, "$.status")).isEqualTo("DONE");
        assertThat((String) JsonPath.read(updated, "$.title")).isEqualTo("Relancer Atlas");
        assertThat((String) JsonPath.read(updated, "$.priority")).isEqualTo("URGENT");
    }

    @Test
    void readOnlyFiguresAnswer() throws Exception {
        String agent = token(signUpAndLogin(), "[\"ledger:read\", \"cashplan:read\", \"payroll:read\"]");
        for (String[] c : List.of(
                new String[]{"ledger_trial_balance", "{}"},
                new String[]{"ledger_vat_summary", "{\"from\": \"2026-10-01\", \"to\": \"2026-10-31\"}"},
                new String[]{"cash_plan", "{\"months\": 2}"},
                new String[]{"payroll_list_employees", "{}"},
                new String[]{"payroll_compute", "{\"period\": \"2026-11\"}"})) {
            JsonNode r = result(call(agent, c[0], c[1]));
            assertThat(r.path("isError").asBoolean(false)).as(c[0] + ": " + r).isFalse();
        }
    }

    @Test
    void aPayrollTokenReadsTheLedgerAndNeverWritesIt() throws Exception {
        String payroll = token(signUpAndLogin(), "[\"payroll:read\"]");
        JsonNode read = result(call(payroll, "ledger_trial_balance", "{}"));
        assertThat(read.path("isError").asBoolean(false)).as(read.toString()).isFalse();
        JsonNode write = result(call(payroll, "ledger_post_entry",
                "{\"date\": \"2026-12-01\", \"lines\": [{\"accountCode\": \"6171\", \"debit\": 1}, {\"accountCode\": \"4432\", \"credit\": 1}]}"));
        assertThat(write.path("isError").asBoolean()).as(write.toString()).isTrue();
        assertThat(write.toString()).contains("ledger:write");
    }

    @Test
    void aPayrollWriteTokenSavesTheMonthAndPostsItsEntry() throws Exception {
        String jwt = signUpAndLogin();
        mockMvc.perform(post("/employees").header("Authorization", "Bearer " + jwt).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"firstName\": \"Leila\", \"lastName\": \"Amrani\", \"hireDate\": \"2024-01-01\", \"monthlyGross\": 9000}"))
                .andExpect(status().isCreated());
        String agent = token(jwt, "[\"payroll:write\"]");

        String run = text(call(agent, "payroll_save_run", "{\"period\": \"2026-11\"}"));
        assertThat((String) JsonPath.read(run, "$.period")).isEqualTo("2026-11");
        assertThat(JsonPath.read(run, "$.grossSalaries").toString()).startsWith("9000");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ledger_entry WHERE organization_id = ? AND source_type = 'PAYROLL'",
                Integer.class, orgIdOf(jwt))).isEqualTo(1);

        JsonNode again = result(call(agent, "payroll_save_run", "{\"period\": \"2026-11\"}"));
        assertThat(again.path("isError").asBoolean()).isTrue();
        assertThat(again.toString()).contains("already saved");
    }

    @Test
    void anOldPayrollTokenOfALedgerOnlyUserReadsNoSalary() throws Exception {
        String admin = signUpAndLogin();
        // A manager reads the ledger, not the payroll or HR. Their token dates from when the ledger right granted the scope.
        String manager = tokenForNewUser(orgIdOf(admin), UserRole.MANAGER);
        String agent = token(manager, "[\"ledger:read\"]");
        assertThat(jdbc.update("UPDATE api_token SET scopes = '[\"payroll:read\"]'::jsonb WHERE user_id = ?", userIdOf(manager))).isEqualTo(1);

        assertThat(result(call(agent, "ledger_trial_balance", "{}")).path("isError").asBoolean(false)).isFalse();
        for (String[] c : List.of(
                new String[]{"payroll_list_employees", "{}"},
                new String[]{"payroll_list_runs", "{}"},
                new String[]{"payroll_compute", "{\"period\": \"2026-11\"}"})) {
            JsonNode r = result(call(agent, c[0], c[1]));
            assertThat(r.path("isError").asBoolean()).as(c[0] + ": " + r).isTrue();
            assertThat(r.toString()).as(c[0]).contains("PAYROLL_READ");
        }
        mockMvc.perform(get("/employees").header("Authorization", "Bearer " + agent)).andExpect(status().isForbidden());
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
