package com.bento.crm.ledger;

import com.bento.crm.support.IntegrationTestBase;
import com.fasterxml.jackson.databind.JsonNode;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** A supplier bill posts on its own expense account, the supplier's usual one, or its groups' as before. */
class BillExpenseAccountTest extends IntegrationTestBase {

    @Autowired
    JdbcTemplate jdbc;

    private String token;

    private JsonNode call(MockHttpServletRequestBuilder req, String body, int expected) throws Exception {
        req.header("Authorization", "Bearer " + token);
        if (body != null) req.contentType(MediaType.APPLICATION_JSON).content(body);
        String r = mockMvc.perform(req).andExpect(status().is(expected)).andReturn().getResponse().getContentAsString();
        return r.isEmpty() ? null : objectMapper.readTree(r);
    }

    private String supplier(String name) throws Exception {
        return call(post("/partners"), "{\"type\": \"VENDOR\", \"name\": \"" + name + "\"}", 201).get("id").asText();
    }

    private String account(String code) throws Exception {
        for (JsonNode a : call(get("/invoices/expense-accounts"), null, 200)) {
            if (a.get("code").asText().equals(code)) return a.get("id").asText();
        }
        throw new AssertionError("No account " + code);
    }

    private JsonNode bill(String partnerId, String number, String lines, String extra) throws Exception {
        return call(post("/invoices"), """
                {"type": "VENDOR", "partnerId": "%s", "status": "SENT", "invoiceNumber": "%s", "invoiceDate": "2026-11-10",
                 "subtotal": 3000, "tax": 0, "total": 3000, "lines": %s %s}
                """.formatted(partnerId, number, lines, extra), 201);
    }

    private static final String DESIGN = """
            [{"description": "Direction artistique", "qty": 1, "unitPrice": 3000, "taxRate": 0, "vatCode": "TVA0"}]""";

    /** What class 6 accounts carry for a document, over every entry posted for it, reversals included. */
    private Map<String, BigDecimal> expenses(String... documentIds) {
        Map<String, BigDecimal> out = new java.util.TreeMap<>();
        for (String id : documentIds) {
            UUID doc = UUID.fromString(id);
            jdbc.query("SELECT a.code, l.debit - l.credit FROM ledger_entry_line l JOIN ledger_account a ON a.id = l.account_id"
                    + " WHERE a.account_class = 6 AND l.entry_id IN (SELECT id FROM ledger_entry WHERE source_id = ?"
                    + " OR reversal_of_id IN (SELECT id FROM ledger_entry WHERE source_id = ?))", rs -> {
                out.merge(rs.getString(1), rs.getBigDecimal(2), BigDecimal::add);
            }, doc, doc);
        }
        out.values().removeIf(v -> v.signum() == 0);
        return out;
    }

    @Test
    void aBillPostsOnItsAccountAndTheSupplierKeepsIt() throws Exception {
        token = signUpAndLogin();
        String jihane = supplier("Jihane");
        String fees = account("6136");

        // Neither the bill nor the supplier has an account: as before.
        JsonNode old = bill(jihane, "A-1", DESIGN, "");
        assertThat(old.hasNonNull("expenseAccountId")).isFalse();
        assertThat(expenses(old.get("id").asText())).containsOnlyKeys("6125");

        JsonNode chosen = bill(jihane, "A-2", DESIGN, ", \"expenseAccountId\": \"" + fees + "\"");
        assertThat(chosen.get("expenseAccountCode").asText()).isEqualTo("6136");
        assertThat(expenses(chosen.get("id").asText())).containsOnlyKeys("6136");

        // The next one needs no choice, and the earlier one did not move.
        JsonNode next = bill(jihane, "A-3", DESIGN, "");
        assertThat(next.get("expenseAccountCode").asText()).isEqualTo("6136");
        assertThat(expenses(next.get("id").asText())).containsOnlyKeys("6136");
        assertThat(expenses(old.get("id").asText())).containsOnlyKeys("6125");

        // A one-off choice leaves the supplier's usual account alone.
        bill(jihane, "A-4", DESIGN, ", \"expenseAccountId\": \"" + account("6144") + "\"");
        assertThat(bill(jihane, "A-5", "[]", "").get("expenseAccountCode").asText()).isEqualTo("6136");
    }

    @Test
    void movingABookedBillRepostsItAndItsCreditNote() throws Exception {
        token = signUpAndLogin();
        String jihane = supplier("Jihane");
        String id = bill(jihane, "B-1", DESIGN, "").get("id").asText();
        String creditNote = call(post("/invoices/" + id + "/credit-note"), """
                {"reason": "Remise", "lines": [{"description": "Remise", "qty": 1, "unitPrice": 500, "taxRate": 0, "vatCode": "TVA0"}]}
                """, 201).get("id").asText();

        JsonNode moved = call(patch("/invoices/" + id + "/expense-account"),
                "{\"accountId\": \"" + account("6136") + "\"}", 200);
        assertThat(moved.get("expenseAccountCode").asText()).isEqualTo("6136");
        assertThat(moved.get("total").decimalValue()).isEqualByComparingTo("3000");
        JsonNode trial = call(get("/ledger/trial-balance?from=2026-01-01&to=2026-12-31"), null, 200);
        List<String> net = JsonPath.read(trial.toString(), "$.rows[?(@.accountClass == 6 && @.closingDebit > 0)].code");
        assertThat(net).containsExactly("6136");
        Map<String, BigDecimal> after = expenses(id, creditNote);
        assertThat(after).containsOnlyKeys("6136");
        assertThat(after.get("6136")).isEqualByComparingTo("2500");

        // An edit that does not name the account keeps it.
        JsonNode edited = call(patch("/invoices/" + id), """
                {"type": "VENDOR", "partnerId": "%s", "status": "SENT", "invoiceNumber": "B-1", "invoiceDate": "2026-11-10",
                 "dueDate": "2027-01-10", "lines": %s}""".formatted(jihane, DESIGN), 200);
        assertThat(edited.get("expenseAccountCode").asText()).isEqualTo("6136");
    }

    @Test
    void onlyAnExpenseAccountOfTheOrganizationIsAccepted() throws Exception {
        token = signUpAndLogin();
        String foreign = account("6136");
        token = signUpAndLogin();
        String id = bill(supplier("Jihane"), "C-1", DESIGN, "").get("id").asText();
        call(patch("/invoices/" + id + "/expense-account"), "{\"accountId\": \"" + foreign + "\"}", 400);
        UUID bank = jdbc.queryForObject("SELECT a.id FROM ledger_account a JOIN invoice i ON i.organization_id = a.organization_id"
                + " WHERE i.id = ? AND a.code = '5141'", UUID.class, UUID.fromString(id));
        call(patch("/invoices/" + id + "/expense-account"), "{\"accountId\": \"" + bank + "\"}", 400);
        assertThat(expenses(id)).containsOnlyKeys("6125");
    }

    @Test
    void suggestsTheSuppliersAccountThenTheWordsThenNothing() throws Exception {
        token = signUpAndLogin();
        String jihane = supplier("Jihane");
        String ask = "{\"partnerId\": \"" + jihane + "\", \"text\": \"%s\"}";
        JsonNode words = call(post("/invoices/expense-accounts/suggest"), ask.formatted("Direction artistique"), 200);
        assertThat(words.get("code").asText()).isEqualTo("6136");
        assertThat(words.get("source").asText()).isEqualTo("TEXT");
        call(post("/invoices/expense-accounts/suggest"), ask.formatted("Divers"), 204);

        bill(jihane, "D-1", DESIGN, ", \"expenseAccountId\": \"" + account("6144") + "\"");
        JsonNode usual = call(post("/invoices/expense-accounts/suggest"), ask.formatted("Direction artistique"), 200);
        assertThat(usual.get("code").asText()).isEqualTo("6144");
        assertThat(usual.get("source").asText()).isEqualTo("SUPPLIER");
    }
}
