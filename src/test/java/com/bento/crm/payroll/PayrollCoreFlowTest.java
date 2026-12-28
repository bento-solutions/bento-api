package com.bento.crm.payroll;

import com.bento.crm.common.context.TenantContext;
import com.bento.crm.common.model.UserRole;
import com.bento.crm.support.IntegrationTestBase;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * HR plan step 1 end to end: the organization's own parameter values (only with PAYROLL_SETTINGS_WRITE, each change
 * audited), pay elements and their assignments, product commissions, the month's variables typed and imported,
 * CIMR, the breakdown, the entry per element and cost center (clearing accounts unchanged), the link from the entry
 * to the breakdown, the full payslip and the simulator. Test rates for December 2026 only, as in PayrollEngineFlowTest.
 */
class PayrollCoreFlowTest extends IntegrationTestBase {

    @Autowired
    private JdbcTemplate jdbc;

    @AfterEach
    void clear() {
        TenantContext.clear();
        jdbc.update("DELETE FROM payroll_parameter WHERE source_ref = 'TEST'");
        jdbc.update("DELETE FROM payroll_scale WHERE source_ref = 'TEST'");
    }

    private void testParametersForDecember2026() {
        EngineFixtures.candidateValues().forEach((code, value) -> jdbc.update("""
                INSERT INTO payroll_parameter (code, value, unit, effective_from, effective_to, source_ref, status)
                VALUES (?, ?, 'RATE', DATE '2026-12-01', DATE '2026-12-31', 'TEST', 'CONVENTION')
                """, code, value));
        for (String scale : List.of(PayrollParameters.SENIORITY_SCALE, PayrollParameters.OVERTIME_SCALE)) {
            int pos = 1;
            for (PayrollParameters.Step s : EngineFixtures.candidateScales().get(scale)) {
                jdbc.update("""
                        INSERT INTO payroll_scale (scale, effective_from, effective_to, position, lower_bound, upper_bound, rate, source_ref, status)
                        VALUES (?, DATE '2026-12-01', DATE '2026-12-31', ?, ?, ?, ?, 'TEST', 'CONVENTION')
                        """, scale, pos++, s.lower(), s.upper(), s.rate());
            }
        }
    }

    private JsonNode json(MockHttpServletRequestBuilder req, String token, String body, int expected) throws Exception {
        req.header("Authorization", "Bearer " + token);
        if (body != null) req.contentType(MediaType.APPLICATION_JSON).content(body);
        var res = mockMvc.perform(req).andReturn().getResponse();
        String r = res.getContentAsString();
        assertThat(res.getStatus()).as(r).isEqualTo(expected);
        return r.isEmpty() ? null : objectMapper.readTree(r);
    }

    private JsonNode upload(String url, String token, String name, String content) throws Exception {
        var res = mockMvc.perform(MockMvcRequestBuilders.multipart(url)
                .file(new MockMultipartFile("file", name, "text/csv", content.getBytes(StandardCharsets.UTF_8)))
                .header("Authorization", "Bearer " + token)).andReturn().getResponse();
        assertThat(res.getStatus()).as(res.getContentAsString()).isEqualTo(200);
        return objectMapper.readTree(res.getContentAsString());
    }

    private static Map<String, JsonNode> byCode(JsonNode list, String field) {
        Map<String, JsonNode> m = new HashMap<>();
        list.forEach(n -> m.put(n.get(field).asText(), n));
        return m;
    }

    private static JsonNode slipOf(JsonNode run, String name) {
        for (JsonNode p : run.get("payslips")) if (p.get("employeeName").asText().equals(name)) return p;
        throw new AssertionError("No payslip for " + name);
    }

    @Test
    void onlyThePayrollSettingsRightChangesTheOrganizationsParametersAndEachChangeIsKept() throws Exception {
        String admin = signUpAndLogin();
        // A payroll officer works the payroll but can't change its settings.
        String officer = tokenForNewUser(orgIdOf(admin), UserRole.MANAGER);
        String officerJob = null;
        for (JsonNode j : json(get("/access/job-roles"), admin, null, 200)) {
            if (j.get("code").asText().equals("PAYROLL_OFFICER")) officerJob = j.get("id").asText();
        }
        json(put("/access/users/" + userIdOf(officer)), admin, "{\"jobRoleId\": \"" + officerJob + "\"}", 200);
        String manager = reissue(officer);
        assertThat(json(get("/payroll-settings/access"), admin, null, 200).get("canWrite").asBoolean()).isTrue();
        assertThat(json(get("/payroll-settings/access"), manager, null, 200).get("canWrite").asBoolean()).isFalse();

        String body = "{\"value\": 750, \"effectiveFrom\": \"2026-12-01\", \"reason\": \"Note interne RH\"}";
        json(put("/payroll-settings/parameters/TRANSPORT_EXEMPT_CAP_MONTH"), manager, body, 403);
        json(put("/payroll-settings/commission-rates"), manager, "[]", 403);
        json(put("/payroll-settings/accounts"), manager, "[]", 403);
        json(put("/payroll-settings/parameters/NOPE"), admin, body, 404);
        json(put("/payroll-settings/parameters/AMO_EMPLOYEE"), admin, "{\"value\": 2.26, \"effectiveFrom\": \"2026-12-01\"}", 400);
        json(put("/payroll-settings/parameters/AMO_EMPLOYEE"), admin, "{\"value\": 0.0226}", 400); // no date

        JsonNode sheet = json(put("/payroll-settings/parameters/TRANSPORT_EXEMPT_CAP_MONTH"), admin, body, 200);
        JsonNode t = byCode(sheet.get("parameters"), "code").get("TRANSPORT_EXEMPT_CAP_MONTH");
        assertThat(t.get("value").decimalValue()).isEqualByComparingTo("750");
        assertThat(t.get("status").asText()).isEqualTo("ORGANIZATION");
        assertThat(t.get("legalStatus").asText()).isEqualTo("A_VERIFIER");
        assertThat(t.get("override").get("reason").asText()).isEqualTo("Note interne RH");
        // Before its date the legal default applies; the manager reads the same sheet.
        JsonNode before = byCode(json(get("/payroll-parameters?date=2026-11-30"), manager, null, 200).get("parameters"), "code")
                .get("TRANSPORT_EXEMPT_CAP_MONTH");
        assertThat(before.get("status").asText()).isEqualTo("A_VERIFIER");
        // Another organization keeps Bento's value.
        String other = signUpAndLogin();
        assertThat(byCode(json(get("/payroll-parameters?date=2026-12-31"), other, null, 200).get("parameters"), "code")
                .get("TRANSPORT_EXEMPT_CAP_MONTH").get("status").asText()).isEqualTo("A_VERIFIER");

        // A second change, then back to the default: three rows in the audit, newest first, with old and new values.
        json(put("/payroll-settings/parameters/TRANSPORT_EXEMPT_CAP_MONTH"), admin,
                "{\"value\": 800, \"effectiveFrom\": \"2026-12-01\"}", 200);
        sheet = json(put("/payroll-settings/parameters/TRANSPORT_EXEMPT_CAP_MONTH"), admin,
                "{\"value\": null, \"effectiveFrom\": \"2027-01-01\"}", 200);
        JsonNode audit = json(get("/payroll-settings/audit"), manager, null, 200);
        assertThat(audit).hasSize(3);
        assertThat(audit.get(1).get("oldValue").decimalValue()).isEqualByComparingTo("750");
        assertThat(audit.get(1).get("newValue").decimalValue()).isEqualByComparingTo("800");
        assertThat(audit.get(0).hasNonNull("newValue")).isFalse();
        assertThat(audit.get(0).get("effectiveFrom").asText()).isEqualTo("2027-01-01");
        assertThat(audit.get(2).get("byName").asText()).isNotBlank();
        assertThat(byCode(sheet.get("parameters"), "code").get("TRANSPORT_EXEMPT_CAP_MONTH").get("status").asText()).isEqualTo("A_VERIFIER");

        // A scale replaced for the organization, checked row by row.
        json(put("/payroll-settings/scales/SENIORITY"), admin, "{\"rows\": [{\"lowerBound\": 5, \"rate\": 0.1}, "
                + "{\"lowerBound\": 2, \"rate\": 0.05}], \"effectiveFrom\": \"2026-12-01\"}", 400);
        JsonNode scales = json(put("/payroll-settings/scales/SENIORITY"), admin, "{\"rows\": [{\"lowerBound\": 2, \"rate\": 0.05}, "
                + "{\"lowerBound\": 5, \"rate\": 0.1}], \"effectiveFrom\": \"2026-12-01\", \"reason\": \"Convention\"}", 200);
        assertThat(scales.get("scales").toString()).contains("ORGANIZATION");
        assertThat(json(get("/payroll-settings/audit"), admin, null, 200).get(0).get("kind").asText()).isEqualTo("SCALE");
        // Overtime: the engine finds each increase by its lower bound, so the three rows 25/50/100 are required.
        json(put("/payroll-settings/scales/OVERTIME"), admin, "{\"rows\": [{\"lowerBound\": 0.25, \"rate\": 0.25}, "
                + "{\"lowerBound\": 0.5, \"rate\": 0.5}, {\"lowerBound\": 1, \"rate\": 1}], \"effectiveFrom\": \"2026-12-01\"}", 400);
        json(put("/payroll-settings/scales/OVERTIME"), admin, "{\"rows\": [{\"lowerBound\": 25, \"rate\": 0.25}, "
                + "{\"lowerBound\": 50, \"rate\": 0.5}], \"effectiveFrom\": \"2026-12-01\"}", 400);
        json(put("/payroll-settings/scales/OVERTIME"), admin, "{\"rows\": [{\"lowerBound\": 25, \"rate\": 0.25}, "
                + "{\"lowerBound\": 50, \"rate\": 0.5}, {\"lowerBound\": 100, \"rate\": 1}], \"effectiveFrom\": \"2026-12-01\"}", 200);
    }

    @Test
    void aMonthWithElementsVariablesAndCimrIsBrokenDownAndPostedPerElementAndCostCenter() throws Exception {
        testParametersForDecember2026();
        String token = signUpAndLogin();
        UUID orgId = orgIdOf(token);
        String it = costCenter(token, "IT");
        String com = costCenter(token, "COM");
        json(put("/payroll-settings"), token, "{\"mode\": \"CALCULATED\"}", 200);
        json(put("/payroll-settings/parameters/TRANSPORT_EXEMPT_CAP_MONTH"), token,
                "{\"value\": 750, \"effectiveFrom\": \"2026-01-01\", \"reason\": \"Test\"}", 200);

        String karim = json(post("/employees"), token, """
                {"firstName": "Karim", "lastName": "Alaoui", "cin": "BK100", "cnssNumber": "100", "hireDate": "2025-09-01",
                 "monthlyGross": 8000, "dependents": 1, "department": "Ventes", "costCenterId": "%s",
                 "cimrNumber": "C-77", "cimrEmployeeRate": 0.06, "cimrEmployerRate": 0.078}
                """.formatted(it), 201).get("id").asText();
        json(post("/employees"), token, """
                {"firstName": "X", "lastName": "Y", "hireDate": "2025-09-01", "monthlyGross": 1000, "cimrEmployeeRate": 6}
                """, 400);
        String nadia = json(post("/employees"), token, """
                {"firstName": "Nadia", "lastName": "Tazi", "cin": "BK200", "cnssNumber": "200", "hireDate": "2025-01-15",
                 "monthlyGross": 12000, "dependents": 0, "department": "Admin", "costCenterId": "%s", "irHomeLoanInterest": 2000}
                """.formatted(com), 201).get("id").asText();
        JsonNode k = json(get("/employees/" + karim), token, null, 200);
        assertThat(k.get("cimrEmployeeRate").decimalValue()).isEqualByComparingTo("0.06");
        assertThat(k.get("cimrNumber").asText()).isEqualTo("C-77");

        // Elements: Bento's are there; transport given to the sales department, a custom % bonus to Nadia.
        Map<String, JsonNode> els = byCode(json(get("/payroll-elements"), token, null, 200), "code");
        assertThat(els.keySet()).contains("TRANSPORT", "PANIER", "DEPLACEMENT", "CAISSE", "PRIME", "COMMISSION", "RETENUE");
        assertThat(els.get("TRANSPORT").get("capParameter").asText()).isEqualTo("TRANSPORT_EXEMPT_CAP_MONTH");
        json(put("/payroll-elements/" + els.get("TRANSPORT").get("id").asText() + "/assignments"), token,
                "[{\"targetType\": \"DEPARTMENT\", \"department\": \"Ventes\", \"value\": 900}]", 200);
        json(put("/payroll-elements/" + els.get("CAISSE").get("id").asText() + "/assignments"), token,
                "[{\"targetType\": \"DEPARTMENT\", \"department\": \"Ventes\", \"value\": 100}]", 400); // not recurring
        json(post("/payroll-elements"), token, "{\"code\": \"GROSS\", \"label\": \"x\", \"group\": \"GROSS\", \"inputMode\": \"AMOUNT\"}", 400);
        json(post("/payroll-elements"), token, "{\"code\": \"PR\", \"label\": \"x\", \"group\": \"NOPE\", \"inputMode\": \"AMOUNT\"}", 400);
        JsonNode bonus = json(post("/payroll-elements"), token, """
                {"code": "PRIME_RDT", "label": "Prime de rendement", "group": "GROSS", "inputMode": "PERCENT_OF_BASE",
                 "defaultValue": 0.05, "cnssSubject": true, "irSubject": true, "recurring": true}
                """, 201);
        String bonusId = bonus.get("id").asText();
        json(put("/payroll-elements/" + bonusId + "/assignments"), token,
                "[{\"targetType\": \"EMPLOYEE\", \"employeeId\": \"" + nadia + "\"}]", 200);

        // A product's commission rate, set once in the settings.
        UUID product = jdbc.queryForObject("INSERT INTO product (organization_id, sku, name, unit_price) VALUES (?, 'TAB-01', 'Tablette', 50) "
                + "RETURNING id", UUID.class, orgId);
        json(put("/payroll-settings/commission-rates"), token, "[{\"productId\": \"" + product + "\", \"rate\": 1.5}]", 400);
        JsonNode rates = json(put("/payroll-settings/commission-rates"), token,
                "[{\"productId\": \"" + product + "\", \"rate\": 0.02, \"dailyThreshold\": 2, \"active\": true}]", 200);
        assertThat(rates.get(0).get("rate").decimalValue()).isEqualByComparingTo("0.02");

        String id = json(post("/payroll-calcs"), token, "{\"period\": \"2026-12\"}", 201).get("id").asText();
        // A commission with a daily threshold needs the days; a meal allowance whose cap is not confirmed stops the month.
        json(put("/payroll-calcs/" + id + "/variables"), token,
                "[{\"employeeId\": \"" + karim + "\", \"productId\": \"" + product + "\", \"quantity\": 150}]", 400);
        JsonNode refused = json(put("/payroll-calcs/" + id + "/variables"), token,
                "[{\"employeeId\": \"" + karim + "\", \"elementCode\": \"PANIER\", \"quantity\": 20, \"rate\": 30}]", 400);
        assertThat(refused.toString()).contains("MEAL_EXEMPT_CAP_MONTH");
        JsonNode run = json(put("/payroll-calcs/" + id + "/variables"), token, """
                [{"employeeId": "%s", "productId": "%s", "quantity": 150, "days": 20},
                 {"employeeId": "%s", "elementCode": "CAISSE", "amount": 200}]
                """.formatted(karim, product, nadia), 200);
        // Spreadsheet import: a wrong row adds nothing; a good file adds its rows.
        JsonNode bad = upload("/payroll-calcs/" + id + "/variables/import", token, "variables.csv",
                "employee;element;amount\nBK100;PRIME;300\nNobody;PRIME;100\n");
        assertThat(bad.get("added").asInt()).isZero();
        assertThat(bad.get("errors").get(0).get("row").asInt()).isEqualTo(3);
        JsonNode good = upload("/payroll-calcs/" + id + "/variables/import", token, "variables.csv",
                "Salarié;Rubrique;Montant;Libellé\nBK100;PRIME;300;Prime de fin d'année\nNadia Tazi;RETENUE;250;Prêt\n");
        assertThat(good.get("added").asInt()).isEqualTo(2);
        assertThat(json(get("/payroll-calcs/" + id + "/variables"), token, null, 200)).hasSize(4);
        run = json(get("/payroll-calcs/" + id), token, null, 200);

        JsonNode ks = slipOf(run, "Karim Alaoui");
        // Commission: (150 − 2 × 20) units × 50 × 2 % = 110; transport 900 = 750 free + 150 taxable; bonus 300.
        assertThat(ks.get("gross").decimalValue()).isEqualByComparingTo("8560.00");
        assertThat(ks.get("nonTaxable").decimalValue()).isEqualByComparingTo("750.00");
        assertThat(ks.get("cimrEmployee").decimalValue()).isEqualByComparingTo("513.60");
        assertThat(ks.get("cimrEmployer").decimalValue()).isEqualByComparingTo("667.68");
        JsonNode ns = slipOf(run, "Nadia Tazi");
        assertThat(ns.get("gross").decimalValue()).isEqualByComparingTo("12800.00"); // 12000 + 5 % + 200
        assertThat(ns.get("advances").decimalValue()).isEqualByComparingTo("250.00");
        assertThat(ns.get("irDeductions").decimalValue()).isPositive();

        // The breakdown: every employee x element, both shares, the employee's cost center.
        JsonNode bd = json(get("/payroll-calcs/" + id + "/breakdown"), token, null, 200);
        BigDecimal gains = BigDecimal.ZERO, mine = BigDecimal.ZERO, employer = BigDecimal.ZERO;
        for (JsonNode r : bd.get("rows")) {
            BigDecimal a = r.get("employeeAmount").decimalValue();
            switch (r.get("group").asText()) {
                case "GROSS", "ADD_TO_NET" -> gains = gains.add(a);
                default -> mine = mine.add(a);
            }
            employer = employer.add(r.get("employerAmount").decimalValue());
            if (r.get("employeeId").asText().equals(karim)) assertThat(r.get("costCenterId").asText()).isEqualTo(it);
        }
        assertThat(gains).isEqualByComparingTo(run.get("grossSalaries").decimalValue());
        assertThat(employer).isEqualByComparingTo(run.get("employerSocial").decimalValue());
        assertThat(gains.subtract(mine)).isEqualByComparingTo(run.get("netPay").decimalValue());
        assertThat(bd.get("rows").toString()).contains("COMMISSION", "PRIME_RDT", "CIMR", "TRANSPORT");

        // Validation: one line per element and cost center, balanced; clearing accounts as before, CIMR on 4443.
        run = json(post("/payroll-calcs/" + id + "/validate"), token, null, 200);
        JsonNode entry = json(get("/ledger/entries/" + run.get("entryId").asText()), token, null, 200);
        assertThat(entry.get("totalDebit").decimalValue()).isEqualByComparingTo(entry.get("totalCredit").decimalValue());
        Map<String, BigDecimal> acc = new HashMap<>();
        boolean transportOnIt = false;
        for (JsonNode l : entry.get("lines")) {
            acc.merge(l.get("accountCode").asText(), l.get("debit").decimalValue().subtract(l.get("credit").decimalValue()), BigDecimal::add);
            if (l.get("label").asText().startsWith("Indemnité de transport") && it.equals(l.path("costCenterId").asText())) transportOnIt = true;
        }
        assertThat(transportOnIt).isTrue();
        BigDecimal cimr = ks.get("cimrEmployee").decimalValue().add(ks.get("cimrEmployer").decimalValue());
        assertThat(acc.get("4443")).isEqualByComparingTo(cimr.negate());
        assertThat(acc.get("4452")).isEqualByComparingTo(run.get("incomeTax").decimalValue().negate());
        assertThat(acc.get("4432")).isEqualByComparingTo(run.get("netPay").decimalValue().add(run.get("advances").decimalValue()).negate());
        assertThat(acc.get("6171")).isEqualByComparingTo(run.get("grossSalaries").decimalValue());
        assertThat(acc.get("6174")).isEqualByComparingTo(run.get("employerSocial").decimalValue());
        assertThat(entry.get("lines").size()).isGreaterThan(10);

        // From the entry back to the month and its breakdown.
        JsonNode linked = json(get("/payroll-calcs/by-payroll-run/" + entry.get("sourceId").asText()), token, null, 200);
        assertThat(linked.get("id").asText()).isEqualTo(id);

        // Locked once validated; a used element is deactivated, not deleted.
        json(put("/payroll-calcs/" + id + "/variables"), token, "[]", 400);
        JsonNode deactivated = json(delete("/payroll-elements/" + bonusId), token, null, 200);
        assertThat(deactivated.get("active").asBoolean()).isFalse();
        String unused = json(post("/payroll-elements"), token, """
                {"code": "TEMP", "label": "Temp", "group": "DEDUCT_FROM_NET", "inputMode": "AMOUNT"}
                """, 201).get("id").asText();
        json(delete("/payroll-elements/" + unused), token, null, 204);

        // The full payslip: the groups and the CIMR number, one page, nothing about the employer's share or cost.
        // Validation recalculates the month, so its payslips are read again (same figures, new rows).
        var res = mockMvc.perform(get("/payroll-calcs/" + id + "/payslips/" + slipOf(run, "Karim Alaoui").get("id").asText() + "/pdf")
                .header("Authorization", "Bearer " + token)).andReturn().getResponse();
        byte[] pdf = res.getContentAsByteArray();
        String text = new com.lowagie.text.pdf.parser.PdfTextExtractor(new com.lowagie.text.pdf.PdfReader(pdf)).getTextFromPage(1);
        assertThat(text).contains("1. Éléments du salaire brut", "2. Cotisations et impôt sur le revenu",
                "3. Éléments ajoutés au net", "C-77", "CIMR", "Total des cotisations", "NET À PAYER");
        assertThat(text).doesNotContain("patronale", "Taux pat", "Coût total", "Total versé", "Allocations familiales",
                "formation professionnelle", "sans limitation");
        assertThat(new com.lowagie.text.pdf.PdfReader(pdf).getNumberOfPages()).isEqualTo(1);

        // The accounts can be changed in the settings, only to accounts of the chart.
        json(put("/payroll-settings/accounts"), token, "[{\"elementCode\": \"TRANSPORT\", \"debitAccount\": \"999999\"}]", 404);
        JsonNode mapping = json(put("/payroll-settings/accounts"), token, "[{\"elementCode\": \"TRANSPORT\", \"debitAccount\": \"6174\"}]", 200);
        assertThat(byCode(mapping, "elementCode").get("TRANSPORT").get("debitAccount").asText()).isEqualTo("6174");
        assertThat(byCode(mapping, "elementCode").get("CIMR").get("creditAccount").asText()).isEqualTo("4443");
    }

    @Test
    void simulationsAreCalculatedSavedComparedAndPrinted() throws Exception {
        testParametersForDecember2026();
        String token = signUpAndLogin();
        String input = """
                {"direction": "%s", "amount": %s, "maritalStatus": "MARRIED", "dependents": 2, "seniorityYears": 3,
                 "date": "2026-12-15"}
                """;
        JsonNode a = json(post("/payroll-simulations/calculate"), token, input.formatted("GROSS_TO_NET", "10000"), 200);
        assertThat(a.get("missing")).isEmpty();
        assertThat(a.get("gross").decimalValue()).isEqualByComparingTo("10500.00"); // 5 % seniority
        assertThat(a.get("annualCost").decimalValue()).isEqualByComparingTo(a.get("monthlyCost").decimalValue().multiply(new BigDecimal("12")));
        JsonNode b = json(post("/payroll-simulations/calculate"), token, input.formatted("NET_TO_GROSS", a.get("netPay").asText()), 200);
        assertThat(b.get("netPay").decimalValue()).isEqualByComparingTo(a.get("netPay").decimalValue());
        json(post("/payroll-simulations/calculate"), token, input.formatted("SIDEWAYS", "1"), 400);

        json(post("/payroll-simulations"), token, "{\"name\": \"\", \"input\": " + input.formatted("GROSS_TO_NET", "10000") + "}", 400);
        String s1 = json(post("/payroll-simulations"), token, "{\"name\": \"Commercial\", \"input\": "
                + input.formatted("GROSS_TO_NET", "10000") + "}", 201).get("id").asText();
        json(post("/payroll-simulations"), token, "{\"name\": \"Net 12 000\", \"input\": "
                + input.formatted("NET_TO_GROSS", "12000") + "}", 201);
        JsonNode list = json(get("/payroll-simulations"), token, null, 200);
        assertThat(list).hasSize(2);
        assertThat(list.get(1).get("result").get("netPay").decimalValue()).isEqualByComparingTo(a.get("netPay").decimalValue());
        var res = mockMvc.perform(get("/payroll-simulations/" + s1 + "/pdf").header("Authorization", "Bearer " + token)).andReturn().getResponse();
        assertThat(res.getStatus()).isEqualTo(200);
        String text = new com.lowagie.text.pdf.parser.PdfTextExtractor(new com.lowagie.text.pdf.PdfReader(res.getContentAsByteArray()))
                .getTextFromPage(1);
        assertThat(text).contains("SIMULATION DE SALAIRE", "Commercial", "Coût annuel");
        json(delete("/payroll-simulations/" + s1), token, null, 204);
        assertThat(json(get("/payroll-simulations"), token, null, 200)).hasSize(1);
    }
}
