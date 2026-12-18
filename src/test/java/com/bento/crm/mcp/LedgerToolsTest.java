package com.bento.crm.mcp;

import com.bento.crm.support.IntegrationTestBase;
import com.fasterxml.jackson.databind.JsonNode;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.ResultActions;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The accounting MCP tools: statements, journal entries, cash, fixed assets, tax deadlines and bank lines. */
class LedgerToolsTest extends IntegrationTestBase {

    private static final AtomicInteger IDS = new AtomicInteger();
    private static final String RIB = "007 780 0001234567890123 45";

    @Test
    void listsTheLedgerTools() throws Exception {
        String token = token(signUpAndLogin(), "[\"ledger:read\"]");
        JsonNode result = result(rpc(token, "tools/list", "{}"));
        List<String> names = new ArrayList<>();
        result.path("tools").forEach(t -> names.add(t.path("name").asText()));
        assertThat(names).contains("ledger_income_statement", "ledger_balance_sheet", "ledger_post_entry", "cash_list",
                "cash_record_entry", "assets_list", "assets_create", "assets_post_depreciation", "tax_deadlines",
                "bank_search_lines", "bank_ignore_line", "bank_unmatch_line", "bank_set_category");
    }

    @Test
    void postsABalancedEntry_refusesAnUnbalancedOne_andTheStatementsShowIt() throws Exception {
        String agent = token(signUpAndLogin(), "[\"ledger:write\"]");

        String entry = text(call(agent, "ledger_post_entry", """
                {"date": "2026-11-15", "description": "Frais bancaires novembre",
                 "lines": [{"account": "6147", "debit": 100},
                           {"account": "5141", "credit": 100, "label": "Banque"}]}
                """));
        assertThat((String) JsonPath.read(entry, "$.journal")).isEqualTo("OD");
        assertThat(JsonPath.read(entry, "$.totalDebit").toString()).startsWith("100");
        assertThat(entry).contains("6147");

        JsonNode unbalanced = result(call(agent, "ledger_post_entry", """
                {"date": "2026-11-15", "description": "Faux",
                 "lines": [{"account": "6147", "debit": 100}, {"account": "5141", "credit": 90}]}
                """));
        assertThat(unbalanced.path("isError").asBoolean()).isTrue();
        assertThat(unbalanced.path("content").path(0).path("text").asText()).contains("does not balance");

        JsonNode unknown = result(call(agent, "ledger_post_entry", """
                {"date": "2026-11-15", "description": "Inconnu",
                 "lines": [{"account": "9999", "debit": 10}, {"account": "5141", "credit": 10}]}
                """));
        assertThat(unknown.path("isError").asBoolean()).isTrue();

        String cpc = text(call(agent, "ledger_income_statement", "{\"from\": \"2026-01-01\", \"to\": \"2026-12-31\"}"));
        assertThat(JsonPath.read(cpc, "$.netResult").toString()).startsWith("-100");
        assertThat((List<?>) JsonPath.read(cpc, "$.sections")).isNotEmpty();

        String bilan = text(call(agent, "ledger_balance_sheet", "{\"date\": \"2026-12-31\"}"));
        assertThat((Boolean) JsonPath.read(bilan, "$.balanced")).isTrue();
        assertThat((List<?>) JsonPath.read(bilan, "$.assets")).isNotEmpty();
        assertThat(JsonPath.read(bilan, "$.netResult").toString()).startsWith("-100");
    }

    @Test
    void recordsCashMovements() throws Exception {
        String agent = token(signUpAndLogin(), "[\"payments:write\"]");
        String in = text(call(agent, "cash_record_entry", """
                {"date": "2026-11-10", "kind": "IN", "amount": 1000, "label": "Retrait banque", "category": "TRANSFER"}
                """));
        assertThat((String) JsonPath.read(in, "$.kind")).isEqualTo("IN");
        text(call(agent, "cash_record_entry", """
                {"date": "2026-11-11", "kind": "out", "amount": 150, "label": "Fournitures", "category": "OFFICE"}
                """));
        JsonNode bad = result(call(agent, "cash_record_entry", """
                {"date": "2026-11-11", "kind": "SIDEWAYS", "amount": 10, "label": "x"}
                """));
        assertThat(bad.path("isError").asBoolean()).isTrue();

        String list = text(call(agent, "cash_list", "{}"));
        assertThat(JsonPath.read(list, "$.balance").toString()).startsWith("850");
        assertThat((List<?>) JsonPath.read(list, "$.movements")).hasSize(2);
    }

    @Test
    void createsAnAssetAndPostsItsDepreciation() throws Exception {
        String agent = token(signUpAndLogin(), "[\"ledger:write\"]");
        String overview = text(call(agent, "assets_list", "{}"));
        assertThat((List<String>) JsonPath.read(overview, "$.categories[*].code")).contains("IT_EQUIPMENT");

        String asset = text(call(agent, "assets_create", """
                {"name": "Laptop", "category": "IT_EQUIPMENT", "acquisitionDate": "2026-01-01", "cost": 12000}
                """));
        assertThat((Integer) JsonPath.read(asset, "$.usefulLifeMonths")).isEqualTo(60);
        assertThat((String) JsonPath.read(asset, "$.code")).isNotBlank();

        String dep = text(call(agent, "assets_post_depreciation", "{\"upTo\": \"2026-06-30\"}"));
        assertThat((Integer) JsonPath.read(dep, "$.assetMonths")).isEqualTo(6);
        assertThat(JsonPath.read(dep, "$.total").toString()).startsWith("1200");
        String again = text(call(agent, "assets_post_depreciation", "{\"upTo\": \"2026-06-30\"}"));
        assertThat((Integer) JsonPath.read(again, "$.assetMonths")).isZero();

        assertThat((List<?>) JsonPath.read(text(call(agent, "assets_list", "{}")), "$.assets")).hasSize(1);
    }

    @Test
    void answersTaxDeadlines() throws Exception {
        String jwt = signUpAndLogin();
        mockMvc.perform(post("/tax-calendar/profiles").header("Authorization", "Bearer " + jwt)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"vatRegime\": \"MONTHLY\"}"))
                .andExpect(status().isCreated());
        String agent = token(jwt, "[\"payments:read\"]");
        String deadlines = text(call(agent, "tax_deadlines", "{\"companyOnly\": true}"));
        assertThat(deadlines).contains("TVA");

        // ledger:read alone is not one of this tool's scopes.
        JsonNode refused = result(call(token(jwt, "[\"ledger:read\"]"), "tax_deadlines", "{}"));
        assertThat(refused.path("isError").asBoolean()).isTrue();
    }

    @Test
    void ignoresUnmatchesAndCategorizesBankLines() throws Exception {
        String jwt = signUpAndLogin();
        String customer = JsonPath.read(mockMvc.perform(post("/partners").header("Authorization", "Bearer " + jwt)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"type\": \"CUSTOMER\", \"name\": \"Atlas Distribution\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString(), "$.id");
        String invoice = mockMvc.perform(post("/invoices").header("Authorization", "Bearer " + jwt)
                        .contentType(MediaType.APPLICATION_JSON).content("""
                                {"type": "CUSTOMER", "partnerId": "%s", "status": "SENT", "dueDate": "%s",
                                 "lines": [{"description": "Prestation", "qty": 1, "unitPrice": 1000, "vatRate": 0}]}
                                """.formatted(customer, LocalDate.now().plusDays(10))))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        String number = JsonPath.read(invoice, "$.invoiceNumber");
        String account = JsonPath.read(mockMvc.perform(post("/bank/accounts").header("Authorization", "Bearer " + jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\": \"Attijari\", \"accountNumber\": \"" + RIB + "\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString(), "$.id");
        mockMvc.perform(multipart("/bank/accounts/" + account + "/statements")
                        .file(new MockMultipartFile("file", "releve.csv", "text/csv", csv(number)))
                        .header("Authorization", "Bearer " + jwt))
                .andExpect(status().isCreated());

        String agent = token(jwt, "[\"bank:write\"]");
        String matched = text(call(agent, "bank_search_lines",
                "{\"accountId\": \"%s\", \"status\": \"MATCHED\"}".formatted(account)));
        String matchedId = JsonPath.read(matched, "$[0].id");
        String card = text(call(agent, "bank_search_lines", "{\"text\": \"BUREAU PLUS\"}"));
        String cardId = JsonPath.read(card, "$[0].id");
        String fees = text(call(agent, "bank_search_lines", "{\"text\": \"FRAIS\"}"));
        String feesId = JsonPath.read(fees, "$[0].id");

        String unmatched = text(call(agent, "bank_unmatch_line", "{\"transactionId\": \"%s\"}".formatted(matchedId)));
        assertThat((String) JsonPath.read(unmatched, "$.status")).isEqualTo("UNMATCHED");

        String categorized = text(call(agent, "bank_set_category",
                "{\"transactionId\": \"%s\", \"category\": \"office\"}".formatted(cardId)));
        assertThat((String) JsonPath.read(categorized, "$.category")).isEqualTo("OFFICE");
        JsonNode badCategory = result(call(agent, "bank_set_category",
                "{\"transactionId\": \"%s\", \"category\": \"PIZZA\"}".formatted(cardId)));
        assertThat(badCategory.path("isError").asBoolean()).isTrue();

        String ignored = text(call(agent, "bank_ignore_line", "{\"transactionId\": \"%s\"}".formatted(feesId)));
        assertThat((String) JsonPath.read(ignored, "$.status")).isEqualTo("IGNORED");
        String restored = text(call(agent, "bank_ignore_line",
                "{\"transactionId\": \"%s\", \"restore\": true}".formatted(feesId)));
        assertThat((String) JsonPath.read(restored, "$.status")).isEqualTo("UNMATCHED");

        // A read-only token cannot change a line.
        JsonNode refused = result(call(token(jwt, "[\"bank:read\"]"), "bank_ignore_line",
                "{\"transactionId\": \"%s\"}".formatted(feesId)));
        assertThat(refused.path("isError").asBoolean()).isTrue();
        assertThat(refused.path("content").path(0).path("text").asText()).contains("bank:write");
    }

    @Test
    void aReadOnlyTokenCannotWrite() throws Exception {
        String reader = token(signUpAndLogin(), "[\"ledger:read\"]");
        JsonNode r = result(call(reader, "ledger_post_entry", """
                {"date": "2026-11-15", "description": "x",
                 "lines": [{"account": "6147", "debit": 1}, {"account": "5141", "credit": 1}]}
                """));
        assertThat(r.path("isError").asBoolean()).isTrue();
        assertThat(r.path("content").path(0).path("text").asText()).contains("ledger:write");
        assertThat(result(call(reader, "assets_create", """
                {"name": "x", "category": "IT_EQUIPMENT", "acquisitionDate": "2026-01-01", "cost": 1}
                """)).path("isError").asBoolean()).isTrue();
        assertThat(result(call(reader, "cash_record_entry", """
                {"date": "2026-11-10", "kind": "IN", "amount": 1, "label": "x"}
                """)).path("isError").asBoolean()).isTrue();
    }

    // --- helpers -------------------------------------------------------------------------------

    /** An Attijariwafa-style export, as in BankTest. */
    private static byte[] csv(String invoiceNumber) {
        String text = """
                ATTIJARIWAFA BANK
                Relevé de compte;;;;;
                RIB : %s;;;;;
                Date opération;Date valeur;Libellé;Débit;Crédit;Solde
                ;;SOLDE INITIAL;;;10 000,00
                02/10/2026;02/10/2026;VIR RECU CLIENT ATLAS FACT %s;;1 000,00;11 000,00
                05/10/2026;05/10/2026;PRLV CNSS SEPTEMBRE;300,00;;10 700,00
                06/10/2026;06/10/2026;FRAIS TENUE DE COMPTE;50,00;;10 650,00
                08/10/2026;08/10/2026;PAIEMENT CARTE BUREAU PLUS;120,00;;10 530,00
                ;;SOLDE FINAL;;;10 530,00
                """.formatted(RIB, invoiceNumber);
        return text.getBytes(StandardCharsets.ISO_8859_1);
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
