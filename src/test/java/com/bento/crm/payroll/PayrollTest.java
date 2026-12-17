package com.bento.crm.payroll;

import com.bento.crm.common.context.TenantContext;
import com.bento.crm.common.model.UserRole;
import com.bento.crm.support.IntegrationTestBase;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

class PayrollTest extends IntegrationTestBase {

    private static final String RIB = "007780000123456789012345";

    @AfterEach
    void clear() {
        TenantContext.clear();
    }

    private JsonNode json(MockHttpServletRequestBuilder req, String token, String body, int expected) throws Exception {
        req.header("Authorization", "Bearer " + token);
        if (body != null) req.contentType(MediaType.APPLICATION_JSON).content(body);
        var res = mockMvc.perform(req).andReturn().getResponse();
        String r = res.getContentAsString();
        assertThat(res.getStatus()).as(r).isEqualTo(expected);
        return r.isEmpty() ? null : objectMapper.readTree(r);
    }

    /** Debit minus credit per account code of an entry; lines split by cost center are summed. */
    private Map<String, BigDecimal> byAccount(JsonNode entry) {
        Map<String, BigDecimal> m = new HashMap<>();
        for (JsonNode l : entry.get("lines")) {
            m.merge(l.get("accountCode").asText(), l.get("debit").decimalValue().subtract(l.get("credit").decimalValue()), BigDecimal::add);
        }
        return m;
    }

    @Test
    void employeesAreListedValidatedAndKeptToTheLedgerRights() throws Exception {
        String token = signUpAndLogin();
        String it = costCenter(token, "IT");
        JsonNode e = json(post("/employees"), token, """
                {"firstName": " Salma ", "lastName": "Bennani", "cin": "bk123456", "cnssNumber": "123456789",
                 "jobTitle": "Développeuse", "contractType": "cdi", "hireDate": "2025-03-01", "monthlyGross": 12000.5,
                 "costCenterId": "%s"}
                """.formatted(it), 201);
        assertThat(e.get("firstName").asText()).isEqualTo("Salma");
        assertThat(e.get("cin").asText()).isEqualTo("BK123456");
        assertThat(e.get("contractType").asText()).isEqualTo("CDI");
        assertThat(e.get("costCenterCode").asText()).isEqualTo("IT");
        assertThat(e.get("monthlyGross").decimalValue()).isEqualByComparingTo("12000.50");
        assertThat(e.get("active").asBoolean()).isTrue();

        json(post("/employees"), token, "{\"firstName\": \"Omar\", \"lastName\": \"Alaoui\", \"cin\": \"BK123456\", \"hireDate\": \"2025-01-01\"}", 400);
        json(post("/employees"), token, "{\"firstName\": \"Omar\", \"lastName\": \"Alaoui\"}", 400);
        json(post("/employees"), token, "{\"firstName\": \"Omar\", \"lastName\": \"Alaoui\", \"hireDate\": \"2025-01-01\", \"exitDate\": \"2024-12-31\"}", 400);
        json(post("/employees"), token, "{\"firstName\": \"Omar\", \"lastName\": \"Alaoui\", \"hireDate\": \"2025-01-01\", \"contractType\": \"FREELANCE\"}", 400);

        String id = e.get("id").asText();
        JsonNode left = json(put("/employees/" + id), token, """
                {"firstName": "Salma", "lastName": "Bennani", "cin": "BK123456", "hireDate": "2025-03-01",
                 "exitDate": "%s", "monthlyGross": 12000.5}
                """.formatted(LocalDate.now().minusDays(1)), 200);
        assertThat(left.get("active").asBoolean()).isFalse();
        assertThat(json(get("/employees"), token, null, 200)).hasSize(1);

        String seller = tokenForNewUser(orgIdOf(token), UserRole.SALESPERSON);
        json(get("/employees"), seller, null, 403);
        json(get("/payroll-runs"), seller, null, 403);

        json(delete("/employees/" + id), token, null, 204);
        assertThat(json(get("/employees"), token, null, 200)).isEmpty();
    }

    @Test
    void aRunPostsOneOdEntryAndSavingAgainOrDeletingReversesIt() throws Exception {
        String token = signUpAndLogin();
        String it = costCenter(token, "IT");
        String com = costCenter(token, "COM");
        JsonNode run = json(post("/payroll-runs"), token, """
                {"period": "2026-10", "grossSalaries": 30000, "employeeSocial": 1344, "incomeTax": 2500.25,
                 "otherDeductions": 155.75, "employerSocial": 6390,
                 "costCenterAllocations": [{"costCenterId": "%s", "percent": 60}, {"costCenterId": "%s", "percent": 33.33}]}
                """.formatted(it, com), 201);
        assertThat(run.get("date").asText()).isEqualTo("2026-10-31");
        assertThat(run.get("netPay").decimalValue()).isEqualByComparingTo("26000");
        assertThat(run.get("costCenterAllocations")).hasSize(2);

        JsonNode entry = json(get("/ledger/entries/" + run.get("entryId").asText()), token, null, 200);
        assertThat(entry.get("journalCode").asText()).isEqualTo("OD");
        assertThat(entry.get("sourceType").asText()).isEqualTo("PAYROLL");
        assertThat(entry.get("totalDebit").decimalValue()).isEqualByComparingTo("36390");
        Map<String, BigDecimal> a = byAccount(entry);
        assertThat(a.get("6171")).isEqualByComparingTo("30000");
        assertThat(a.get("6174")).isEqualByComparingTo("6390");
        assertThat(a.get("4441")).isEqualByComparingTo("-7734");
        assertThat(a.get("4452")).isEqualByComparingTo("-2500.25");
        assertThat(a.get("4432")).isEqualByComparingTo("-26155.75");
        // 6171: 18 000 on IT, 9 999 on COM, 2 001 without cost center.
        BigDecimal onIt = BigDecimal.ZERO, onNone = BigDecimal.ZERO;
        for (JsonNode l : entry.get("lines")) {
            if (!l.get("accountCode").asText().equals("6171")) continue;
            if (!l.hasNonNull("costCenterId")) onNone = onNone.add(l.get("debit").decimalValue());
            else if (l.get("costCenterId").asText().equals(it)) onIt = onIt.add(l.get("debit").decimalValue());
        }
        assertThat(onIt).isEqualByComparingTo("18000");
        assertThat(onNone).isEqualByComparingTo("2001");

        // One run per period, and the amounts must hold together.
        json(post("/payroll-runs"), token, "{\"period\": \"2026-10\", \"grossSalaries\": 1000}", 400);
        json(post("/payroll-runs"), token, "{\"period\": \"2026-11\", \"grossSalaries\": 1000, \"incomeTax\": 1200}", 400);
        json(post("/payroll-runs"), token, "{\"period\": \"2026-13\", \"grossSalaries\": 1000}", 400);
        json(post("/payroll-runs"), token, "{\"period\": \"2026-11\", \"grossSalaries\": 0}", 400);
        json(post("/payroll-runs"), token, """
                {"period": "2026-11", "grossSalaries": 1000, "costCenterAllocations": [{"costCenterId": "%s", "percent": 70}, {"costCenterId": "%s", "percent": 40}]}
                """.formatted(it, com), 400);

        // Saving again reverses the old entry and posts a new one.
        String id = run.get("id").asText();
        String first = run.get("entryId").asText();
        JsonNode again = json(put("/payroll-runs/" + id), token, "{\"period\": \"2026-10\", \"date\": \"2026-10-30\", \"grossSalaries\": 20000}", 200);
        assertThat(again.get("entryId").asText()).isNotEqualTo(first);
        assertThat(again.get("costCenterAllocations")).isEmpty();
        assertThat(json(get("/ledger/entries/" + first), token, null, 200).hasNonNull("reversedById")).isTrue();
        Map<String, BigDecimal> b = byAccount(json(get("/ledger/entries/" + again.get("entryId").asText()), token, null, 200));
        assertThat(b.get("6171")).isEqualByComparingTo("20000");
        assertThat(b.get("4432")).isEqualByComparingTo("-20000");
        assertThat(b).doesNotContainKeys("6174", "4441", "4452");

        assertThat(json(get("/payroll-runs?year=2026"), token, null, 200)).hasSize(1);
        assertThat(json(get("/payroll-runs?year=2025"), token, null, 200)).isEmpty();
        json(delete("/payroll-runs/" + id), token, null, 204);
        assertThat(json(get("/ledger/entries/" + again.get("entryId").asText()), token, null, 200).hasNonNull("reversedById")).isTrue();
        assertThat(json(get("/payroll-runs?year=2026"), token, null, 200)).isEmpty();
    }

    @Test
    void onceThePayrollIsRecordedSalaryAndCnssBankLinesClearWhatIsOwed() throws Exception {
        String token = signUpAndLogin();
        assertThat(json(get("/ledger/posting-setup"), token, null, 200).get("payrollActive").asBoolean()).isFalse();
        String bank = json(post("/bank/accounts"), token, "{\"name\": \"Attijari\", \"accountNumber\": \"" + RIB + "\"}", 201)
                .get("id").asText();
        String d = LocalDate.now().format(DateTimeFormatter.ofPattern("dd/MM/yyyy"));
        String csv = """
                ATTIJARIWAFA BANK
                Relevé de compte;;;;;
                RIB : %1$s;;;;;
                Date opération;Date valeur;Libellé;Débit;Crédit;Solde
                ;;SOLDE INITIAL;;;50 000,00
                %2$s;%2$s;VIR MASSE SALAIRES OCTOBRE;26 000,00;;24 000,00
                %2$s;%2$s;PRLV CNSS OCTOBRE;7 734,00;;16 266,00
                %2$s;%2$s;PAIEMENT DGI IR OCTOBRE;2 656,00;;13 610,00
                %2$s;%2$s;PRLV CIMR NOVEMBRE;1 200,00;;12 410,00
                %2$s;%2$s;TELEPAIEMENT IR SUR SALAIRES NOVEMBRE;2 700,00;;9 710,00
                %2$s;%2$s;VIREMENT SALAIRES NOVEMBRE;5 000,00;;4 710,00
                ;;SOLDE FINAL;;;4 710,00
                """.formatted(RIB, d);
        mockMvc.perform(multipart("/bank/accounts/" + bank + "/statements")
                .file(new MockMultipartFile("file", "releve.csv", "text/csv", csv.getBytes(StandardCharsets.ISO_8859_1)))
                .header("Authorization", "Bearer " + token)).andReturn();
        Map<String, String> before = proposed(token, bank);
        assertThat(before.get("VIR MASSE SALAIRES OCTOBRE")).isEqualTo("6171");
        assertThat(before.get("PRLV CNSS OCTOBRE")).isEqualTo("6174");
        assertThat(before.get("PAIEMENT DGI IR OCTOBRE")).isEqualTo("6161");
        // The IR withheld on salaries is a tax, even when the line says "salaires" (audit, point 6).
        assertThat(before.get("TELEPAIEMENT IR SUR SALAIRES NOVEMBRE")).isEqualTo("6161");
        assertThat(before.get("VIREMENT SALAIRES NOVEMBRE")).isEqualTo("6171");

        json(post("/payroll-runs"), token, "{\"period\": \"2026-10\", \"grossSalaries\": 30000, \"employeeSocial\": 1344, \"incomeTax\": 2656, \"employerSocial\": 6390}", 201);
        assertThat(json(get("/ledger/posting-setup"), token, null, 200).get("payrollActive").asBoolean()).isTrue();
        Map<String, String> after = proposed(token, bank);
        assertThat(after.get("VIR MASSE SALAIRES OCTOBRE")).isEqualTo("4432");
        assertThat(after.get("PRLV CNSS OCTOBRE")).isEqualTo("4441");
        assertThat(after.get("PAIEMENT DGI IR OCTOBRE")).isEqualTo("4452");
        // Audit, points 5-6: the CIMR clears 4443 (created when missing), the IR withheld 4452, salaries stay 4432.
        assertThat(after.get("PRLV CIMR NOVEMBRE")).isEqualTo("4443");
        assertThat(after.get("TELEPAIEMENT IR SUR SALAIRES NOVEMBRE")).isEqualTo("4452");
        assertThat(after.get("VIREMENT SALAIRES NOVEMBRE")).isEqualTo("4432");
        // ... or the accounts the organization chose for its payroll entry.
        json(put("/payroll-settings/accounts"), token, """
                [{"elementCode": "CIMR", "creditAccount": "4438"}, {"elementCode": "IR", "creditAccount": "4458"},
                 {"elementCode": "NET_PAY", "creditAccount": "4438"}]""", 200);
        Map<String, String> mapped = proposed(token, bank);
        assertThat(mapped.get("PRLV CIMR NOVEMBRE")).isEqualTo("4438");
        assertThat(mapped.get("TELEPAIEMENT IR SUR SALAIRES NOVEMBRE")).isEqualTo("4458");
        assertThat(mapped.get("PAIEMENT DGI IR OCTOBRE")).isEqualTo("4458");
        assertThat(mapped.get("VIREMENT SALAIRES NOVEMBRE")).isEqualTo("4438");
        assertThat(mapped.get("PRLV CNSS OCTOBRE")).isEqualTo("4441");
    }

    private Map<String, String> proposed(String token, String bank) throws Exception {
        Map<String, String> m = new HashMap<>();
        json(get("/bank/journal?bankAccountId=" + bank), token, null, 200).get("content")
                .forEach(l -> m.put(l.get("description").asText(), l.path("proposedAccountCode").asText(null)));
        return m;
    }
}
