package com.bento.crm.payroll;

import com.bento.crm.common.context.TenantContext;
import com.bento.crm.support.IntegrationTestBase;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * The calculated payroll end to end. The CNSS, AMO, family allowance, training tax, seniority and overtime values
 * are NULL in V62 ([À VÉRIFIER]): the first test proves the month is refused; the others add test rows for
 * December 2026 only (removed after each test) with the figures published by secondary sources.
 */
class PayrollEngineFlowTest extends IntegrationTestBase {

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

    private byte[] bytes(String url, String token) throws Exception {
        var res = mockMvc.perform(get(url).header("Authorization", "Bearer " + token)).andReturn().getResponse();
        assertThat(res.getStatus()).isEqualTo(200);
        return res.getContentAsByteArray();
    }

    private static Map<String, BigDecimal> byAccount(JsonNode entry) {
        Map<String, BigDecimal> m = new HashMap<>();
        for (JsonNode l : entry.get("lines")) {
            m.merge(l.get("accountCode").asText(), l.get("debit").decimalValue().subtract(l.get("credit").decimalValue()), BigDecimal::add);
        }
        // Same amounts compare equal whatever their scale (26171.1 and 26171.10).
        m.replaceAll((k, v) -> v.setScale(2, java.math.RoundingMode.UNNECESSARY));
        return m;
    }

    private String employee(String token, String body) throws Exception {
        return json(post("/employees"), token, body, 201).get("id").asText();
    }

    private static JsonNode slipOf(JsonNode run, String name) {
        for (JsonNode p : run.get("payslips")) if (p.get("employeeName").asText().equals(name)) return p;
        throw new AssertionError("No payslip for " + name);
    }

    @Test
    void unconfirmedRatesRefuseTheMonthAndManualModeIsTheDefault() throws Exception {
        String token = signUpAndLogin();
        assertThat(json(get("/payroll-settings"), token, null, 200).get("mode").asText()).isEqualTo("MANUAL");
        employee(token, "{\"firstName\": \"Salma\", \"lastName\": \"Bennani\", \"hireDate\": \"2024-01-01\", \"monthlyGross\": 9000}");
        json(post("/payroll-calcs"), token, "{\"period\": \"2026-11\"}", 400);                 // manual mode
        json(put("/payroll-settings"), token, "{\"mode\": \"CALCULATED\"}", 200);
        JsonNode refused = json(post("/payroll-calcs"), token, "{\"period\": \"2026-11\"}", 400);
        assertThat(refused.toString()).contains("CNSS_PS_EMPLOYEE").contains("SENIORITY");
        assertThat(json(get("/payroll-calcs"), token, null, 200)).isEmpty();

        // The parameter sheet shows what is confirmed and what is not, with sources.
        JsonNode sheet = json(get("/payroll-parameters?date=2026-06-01"), token, null, 200);
        Map<String, JsonNode> byCode = new HashMap<>();
        sheet.get("parameters").forEach(p -> byCode.put(p.get("code").asText(), p));
        assertThat(byCode.get("FAMILY_DEDUCTION_PER_DEPENDANT").get("value").decimalValue()).isEqualByComparingTo("600");
        assertThat(byCode.get("FAMILY_DEDUCTION_PER_DEPENDANT").get("status").asText()).isEqualTo("CONFIRMED");
        assertThat(byCode.get("FAMILY_DEDUCTION_PER_DEPENDANT").get("sourceRef").asText()).contains("74-I");
        // The API leaves null fields out: an unconfirmed value has no "value".
        assertThat(byCode.get("CNSS_PS_EMPLOYEE").hasNonNull("value")).isFalse();
        assertThat(byCode.get("CNSS_PS_EMPLOYEE").get("status").asText()).isEqualTo("A_VERIFIER");
        assertThat(sheet.get("scales").toString()).contains("IR_ANNUAL").contains("73-I");
    }

    /** V74: 2027's family deduction is known only second-hand, so it waits for a value; 2026 and the rest don't change. */
    @Test
    void theFamilyDeductionOf2027IsToVerifyAndOnlyFrom2027() throws Exception {
        String token = signUpAndLogin();
        Map<String, JsonNode> y2026 = new HashMap<>();
        Map<String, JsonNode> y2027 = new HashMap<>();
        json(get("/payroll-parameters?date=2026-12-31"), token, null, 200).get("parameters").forEach(p -> y2026.put(p.get("code").asText(), p));
        json(get("/payroll-parameters?date=2027-01-01"), token, null, 200).get("parameters").forEach(p -> y2027.put(p.get("code").asText(), p));
        assertThat(y2026.get("FAMILY_DEDUCTION_PER_DEPENDANT").get("value").decimalValue()).isEqualByComparingTo("600");
        assertThat(y2026.get("FAMILY_DEDUCTION_MAX").get("value").decimalValue()).isEqualByComparingTo("3600");
        for (Map.Entry<String, String> e : Map.of("FAMILY_DEDUCTION_PER_DEPENDANT", "700 DH", "FAMILY_DEDUCTION_MAX", "4 200 DH").entrySet()) {
            JsonNode p = y2027.get(e.getKey());
            assertThat(p.get("status").asText()).isEqualTo("A_VERIFIER");
            assertThat(p.hasNonNull("value")).isFalse();
            assertThat(p.get("notes").asText()).contains(e.getValue());
        }
        assertThat(y2027.get("PRO_EXPENSES_CAP_YEAR")).isEqualTo(y2026.get("PRO_EXPENSES_CAP_YEAR"));
    }

    @Test
    void aMonthIsCalculatedValidatedPostedAndReopened() throws Exception {
        testParametersForDecember2026();
        String token = signUpAndLogin();
        String it = costCenter(token, "IT");
        String com = costCenter(token, "COM");
        json(put("/payroll-settings"), token, "{\"mode\": \"CALCULATED\"}", 200);

        // The employee API carries the new fields.
        String g2 = employee(token, """
                {"firstName": "Karim", "lastName": "Alaoui", "cin": "BK100", "cnssNumber": "100", "hireDate": "2023-09-01",
                 "monthlyGross": 8000, "dependents": 3, "maritalStatus": "married", "costCenterId": "%s"}
                """.formatted(it));
        JsonNode e2 = json(get("/employees/" + g2), token, null, 200);
        assertThat(e2.get("maritalStatus").asText()).isEqualTo("MARRIED");
        assertThat(e2.get("allowances")).isEmpty();
        String nadia = """
                {"firstName": "Nadia", "lastName": "Tazi", "cin": "BK200", "cnssNumber": "200", "hireDate": "2020-01-15",
                 "monthlyGross": 12000, "dependents": 2, "costCenterId": "%s", "allowances": %s}
                """;
        json(post("/employees"), token, nadia.formatted(com, "[{\"label\": \"Panier\", \"amount\": 0, \"taxable\": false}]"), 400);
        json(post("/employees"), token, nadia.formatted(com, "[]").replace("\"dependents\": 2", "\"dependents\": 2, \"maritalStatus\": \"PACS\""), 400);
        String g5 = employee(token, nadia.formatted(com, "[]"));
        // Allowances round-trip, then are cleared again (an empty list replaces them; null keeps them).
        String withTransport = nadia.formatted(com, "[{\"label\": \"Transport\", \"amount\": 300, \"taxable\": false, \"cnssSubject\": false}]")
                .replace("\"cin\": \"BK200\"", "\"cin\": \"BK200\", \"seniorityDate\": \"2019-01-01\"");
        JsonNode updated = json(put("/employees/" + g5), token, withTransport, 200);
        assertThat(updated.get("allowances")).hasSize(1);
        assertThat(updated.get("seniorityDate").asText()).isEqualTo("2019-01-01");
        assertThat(json(put("/employees/" + g5), token, nadia.formatted(com, "null"), 200).get("allowances")).hasSize(1);
        assertThat(json(put("/employees/" + g5), token, nadia.formatted(com, "[]"), 200).get("allowances")).isEmpty();
        employee(token, """
                {"firstName": "Omar", "lastName": "Idrissi", "cin": "BK300", "cnssNumber": "300", "hireDate": "2025-06-01",
                 "monthlyGross": 3422.72}
                """);
        // An employee who left before December gets no payslip.
        employee(token, "{\"firstName\": \"Ex\", \"lastName\": \"Salarié\", \"hireDate\": \"2024-01-01\", \"exitDate\": \"2026-11-30\", \"monthlyGross\": 5000}");

        JsonNode run = json(post("/payroll-calcs"), token, "{\"period\": \"2026-12\", \"paymentDate\": \"2026-12-31\"}", 201);
        String id = run.get("id").asText();
        assertThat(run.get("status").asText()).isEqualTo("DRAFT");
        assertThat(run.get("employees").asInt()).isEqualTo(3);
        JsonNode karim = slipOf(run, "Karim Alaoui");
        assertThat(karim.get("netPay").decimalValue()).isEqualByComparingTo("7756.42");   // golden case G2
        assertThat(karim.get("lines").size()).isGreaterThan(10);
        json(post("/payroll-calcs"), token, "{\"period\": \"2026-12\"}", 400);              // already calculated

        // One-off items, then the month is recalculated with them (golden case G5).
        run = json(put("/payroll-calcs/" + id + "/items"), token, """
                [{"employeeId": "%1$s", "kind": "UNPAID_LEAVE_DAYS", "quantity": 2},
                 {"employeeId": "%1$s", "kind": "BONUS_TAXABLE", "label": "Prime exceptionnelle", "amount": 2000},
                 {"employeeId": "%1$s", "kind": "ADVANCE", "amount": 1500}]
                """.formatted(g5), 200);
        assertThat(slipOf(run, "Nadia Tazi").get("netPay").decimalValue()).isEqualByComparingTo("10503.51");
        assertThat(run.get("items")).hasSize(3);
        json(put("/payroll-calcs/" + id + "/items"), token, "[{\"employeeId\": \"" + g5 + "\", \"kind\": \"TIP\", \"amount\": 1}]", 400);
        json(put("/payroll-calcs/" + id + "/items"), token, "[{\"employeeId\": \"" + g5 + "\", \"kind\": \"ADVANCE\"}]", 400);
        run = json(post("/payroll-calcs/" + id + "/recalculate"), token, "{}", 200);
        assertThat(run.get("grossSalaries").decimalValue()).isEqualByComparingTo("26171.10");
        assertThat(run.get("employeeSocial").decimalValue()).isEqualByComparingTo("1282.40");
        assertThat(run.get("incomeTax").decimalValue()).isEqualByComparingTo("1936.74");
        assertThat(run.get("advances").decimalValue()).isEqualByComparingTo("1500.00");
        assertThat(run.get("netPay").decimalValue()).isEqualByComparingTo("21451.96");
        assertThat(run.get("employerSocial").decimalValue()).isEqualByComparingTo("4554.27");

        // Validation posts the same entry as a typed run: balanced, on 6171/6174/4441/4452/4432 only.
        run = json(post("/payroll-calcs/" + id + "/validate"), token, null, 200);
        assertThat(run.get("status").asText()).isEqualTo("VALIDATED");
        JsonNode entry = json(get("/ledger/entries/" + run.get("entryId").asText()), token, null, 200);
        assertThat(entry.get("journalCode").asText()).isEqualTo("OD");
        assertThat(entry.get("sourceType").asText()).isEqualTo("PAYROLL");
        assertThat(entry.get("totalDebit").decimalValue()).isEqualByComparingTo(entry.get("totalCredit").decimalValue());
        Map<String, BigDecimal> a = byAccount(entry);
        assertThat(a.keySet()).containsExactlyInAnyOrder("6171", "6174", "4441", "4452", "4432");
        assertThat(a.get("6171")).isEqualByComparingTo("26171.10");
        assertThat(a.get("6174")).isEqualByComparingTo("4554.27");
        assertThat(a.get("4441")).isEqualByComparingTo("-5836.67");
        assertThat(a.get("4452")).isEqualByComparingTo("-1936.74");
        assertThat(a.get("4432")).isEqualByComparingTo("-22951.96");
        List<String> centers = new ArrayList<>();
        entry.get("lines").forEach(l -> { if (l.hasNonNull("costCenterId")) centers.add(l.get("costCenterId").asText()); });
        assertThat(centers).contains(it, com);
        assertThat(json(get("/ledger/posting-setup"), token, null, 200).get("payrollActive").asBoolean()).isTrue();

        // Regression: a typed run with the same totals posts the same amounts per account.
        String other = signUpAndLogin();
        JsonNode typed = json(post("/payroll-runs"), other, """
                {"period": "2026-12", "grossSalaries": 26171.10, "employeeSocial": 1282.40, "incomeTax": 1936.74,
                 "otherDeductions": 1500, "employerSocial": 4554.27}
                """, 201);
        assertThat(byAccount(json(get("/ledger/entries/" + typed.get("entryId").asText()), other, null, 200))).isEqualTo(a);

        // The validated month is locked, and its run can't be changed behind it.
        String runId = run.get("payrollRunId").asText();
        json(put("/payroll-calcs/" + id + "/items"), token, "[]", 400);
        json(post("/payroll-calcs/" + id + "/recalculate"), token, "{}", 400);
        json(delete("/payroll-calcs/" + id), token, null, 400);
        json(put("/payroll-runs/" + runId), token, "{\"period\": \"2026-12\", \"grossSalaries\": 1000}", 400);
        json(delete("/payroll-runs/" + runId), token, null, 400);

        // Payslips: one PDF per employee, all of them in a ZIP.
        JsonNode slip = slipOf(run, "Karim Alaoui");
        byte[] pdf = bytes("/payroll-calcs/" + id + "/payslips/" + slip.get("id").asText() + "/pdf", token);
        assertThat(new String(pdf, 0, 5)).isEqualTo("%PDF-");
        String text = new com.lowagie.text.pdf.parser.PdfTextExtractor(new com.lowagie.text.pdf.PdfReader(pdf)).getTextFromPage(1);
        assertThat(text).contains("BULLETIN DE PAIE", "Karim Alaoui", "BK100", "N° d'affiliation CNSS", "N° d'immatriculation CNSS",
                "CNSS – prestations sociales", "AMO", "Impôt sur le revenu", "NET À PAYER", "7 756,42", "Date de paiement : 31/12/2026")
                .doesNotContain("Total charges patronales");
        List<String> names = new ArrayList<>();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(bytes("/payroll-calcs/" + id + "/payslips.zip", token)))) {
            for (ZipEntry z; (z = zip.getNextEntry()) != null; ) names.add(z.getName());
        }
        assertThat(names).hasSize(3).allMatch(n -> n.startsWith("bulletin-2026-12-") && n.endsWith(".pdf"));

        // Reopening reverses the entry and returns the month to draft.
        run = json(post("/payroll-calcs/" + id + "/reopen"), token, null, 200);
        assertThat(run.get("status").asText()).isEqualTo("DRAFT");
        assertThat(run.hasNonNull("payrollRunId")).isFalse();
        assertThat(json(get("/ledger/entries/" + entry.get("id").asText()), token, null, 200).hasNonNull("reversedById")).isTrue();
        assertThat(json(get("/payroll-runs?year=2026"), token, null, 200)).isEmpty();
        json(delete("/payroll-calcs/" + id), token, null, 204);
        assertThat(json(get("/payroll-calcs"), token, null, 200)).isEmpty();
    }

    @Test
    void aMonthAlreadyTypedManuallyCannotAlsoBeCalculated() throws Exception {
        testParametersForDecember2026();
        String token = signUpAndLogin();
        json(post("/payroll-runs"), token, "{\"period\": \"2026-12\", \"grossSalaries\": 1000}", 201);
        json(put("/payroll-settings"), token, "{\"mode\": \"CALCULATED\"}", 200);
        employee(token, "{\"firstName\": \"A\", \"lastName\": \"B\", \"hireDate\": \"2024-01-01\", \"monthlyGross\": 5000}");
        assertThat(json(post("/payroll-calcs"), token, "{\"period\": \"2026-12\"}", 400).toString()).contains("already exists");
        json(put("/payroll-settings"), token, "{\"mode\": \"SOMETIMES\"}", 400);
    }
}
