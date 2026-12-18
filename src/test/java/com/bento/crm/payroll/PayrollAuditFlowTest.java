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

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * The payroll audit end to end: a leaver's paid leave proposed on the last payslip and reviewed by HR (art. 251-252),
 * a loan repayment held to a tenth of the salary due (art. 386), and the payroll's accrued expenses at a cut-off
 * (paid leave and the 13th month, with their charges, on 4437 / 4447), posted only when the user posts them and
 * reversed the next day.
 */
class PayrollAuditFlowTest extends IntegrationTestBase {

    @Autowired
    private JdbcTemplate jdbc;

    @AfterEach
    void clear() {
        TenantContext.clear();
        jdbc.update("DELETE FROM payroll_parameter WHERE source_ref = 'TEST'");
        jdbc.update("DELETE FROM payroll_scale WHERE source_ref = 'TEST'");
    }

    private JsonNode json(MockHttpServletRequestBuilder req, String token, String body, int expected) throws Exception {
        req.header("Authorization", "Bearer " + token);
        if (body != null) req.contentType(MediaType.APPLICATION_JSON).content(body);
        var res = mockMvc.perform(req).andReturn().getResponse();
        String r = res.getContentAsString();
        assertThat(res.getStatus()).as(r).isEqualTo(expected);
        return r.isEmpty() ? null : objectMapper.readTree(r);
    }

    private void testParametersForDecember2026() {
        EngineFixtures.candidateValues().forEach((code, value) -> jdbc.update("""
                INSERT INTO payroll_parameter (code, value, unit, effective_from, effective_to, source_ref, status)
                VALUES (?, ?, 'RATE', DATE '2026-12-01', DATE '2026-12-31', 'TEST', 'CONVENTION')
                """, code, value));
        for (String scale : List.of(PayrollParameters.SENIORITY_SCALE, PayrollParameters.OVERTIME_SCALE)) {
            int pos = 1;
            for (PayrollParameters.Step st : EngineFixtures.candidateScales().get(scale)) {
                jdbc.update("""
                        INSERT INTO payroll_scale (scale, effective_from, effective_to, position, lower_bound, upper_bound, rate, source_ref, status)
                        VALUES (?, DATE '2026-12-01', DATE '2026-12-31', ?, ?, ?, ?, 'TEST', 'CONVENTION')
                        """, scale, pos++, st.lower(), st.upper(), st.rate());
            }
        }
    }

    private static JsonNode slipOf(JsonNode run, String name) {
        for (JsonNode p : run.get("payslips")) if (p.get("employeeName").asText().equals(name)) return p;
        throw new AssertionError("No payslip for " + name);
    }

    private static BigDecimal line(JsonNode slip, String code) {
        for (JsonNode l : slip.get("lines")) if (l.get("code").asText().equals(code)) return l.get("amount").decimalValue();
        return null;
    }

    private static Map<String, BigDecimal> byAccount(JsonNode entry) {
        Map<String, BigDecimal> m = new HashMap<>();
        for (JsonNode l : entry.get("lines")) {
            m.merge(l.get("accountCode").asText(), l.get("debit").decimalValue().subtract(l.get("credit").decimalValue()), BigDecimal::add);
        }
        return m;
    }

    @Test
    void leaverLoanAndPayrollCutoff() throws Exception {
        testParametersForDecember2026();
        String token = signUpAndLogin();
        json(put("/payroll-settings"), token, "{\"mode\": \"CALCULATED\"}", 200);
        // Yasmine leaves on 15 December after two years; Karim joined in January.
        String yasmine = json(post("/employees"), token, """
                {"firstName": "Yasmine", "lastName": "Bennani", "hireDate": "2025-01-01", "exitDate": "2026-12-15", "monthlyGross": 7800}
                """, 201).get("id").asText();
        String karim = json(post("/employees"), token, """
                {"firstName": "Karim", "lastName": "Alaoui", "hireDate": "2026-01-05", "monthlyGross": 8000}
                """, 201).get("id").asText();

        // 1. The leaver: 23 full months × 1.5 = 34.5 days on the 15th, + 1.5 for the month started (art. 251) = 36 days,
        // within the two previous years. Per day 7 800 / 26 = 300.00 (no seniority yet): 10 800.00, proposed for review.
        String id = json(post("/payroll-calcs"), token, "{\"period\": \"2026-12\"}", 201).get("id").asText();
        JsonNode y = slipOf(json(get("/payroll-calcs/" + id), token, null, 200), "Yasmine Bennani");
        assertThat(y.get("leavePayoutDays").decimalValue()).isEqualByComparingTo("36");
        assertThat(line(y, "LEAVE_PAYOUT")).isEqualByComparingTo("10800.00");
        assertThat(y.get("warnings").toString()).contains("LEAVE_PAYOUT", "LEAVE_PAYOUT_TO_REVIEW");
        // HR checks the days: 30 (leave taken before Bento) → 9 000.00; the proposal warning goes.
        JsonNode run = json(put("/payroll-calcs/" + id + "/items"), token, """
                [{"employeeId": "%s", "kind": "LEAVE_PAYOUT_DAYS", "quantity": 30, "label": "Revu par les RH"}]""".formatted(yasmine), 200);
        y = slipOf(json(get("/payroll-calcs/" + id), token, null, 200), "Yasmine Bennani");
        assertThat(line(y, "LEAVE_PAYOUT")).isEqualByComparingTo("9000.00");
        assertThat(y.get("warnings").toString()).contains("LEAVE_PAYOUT").doesNotContain("LEAVE_PAYOUT_TO_REVIEW");
        assertThat(json(get("/payroll-calcs/" + id), token, null, 200).get("items").toString()).contains("LEAVE_PAYOUT_DAYS");
        json(put("/payroll-calcs/" + id + "/items"), token, """
                [{"employeeId": "%s", "kind": "LEAVE_PAYOUT_DAYS", "quantity": -1}]""".formatted(yasmine), 400);
        // 0: nothing owed.
        json(put("/payroll-calcs/" + id + "/items"), token, """
                [{"employeeId": "%s", "kind": "LEAVE_PAYOUT_DAYS", "quantity": 0}]""".formatted(yasmine), 200);
        assertThat(line(slipOf(json(get("/payroll-calcs/" + id), token, null, 200), "Yasmine Bennani"), "LEAVE_PAYOUT")).isNull();
        json(put("/payroll-calcs/" + id + "/items"), token, """
                [{"employeeId": "%s", "kind": "LEAVE_PAYOUT_DAYS", "quantity": 30}]""".formatted(yasmine), 200);

        // 2. A loan repaid 5 000 in a month is more than a tenth of Karim's salary due: refused with the article.
        JsonNode refused = json(put("/payroll-calcs/" + id + "/variables"), token, """
                [{"employeeId": "%s", "elementCode": "PRET", "amount": 5000}, {"employeeId": "%s", "elementCode": "TREIZIEME_MOIS", "amount": 4000}]
                """.formatted(karim, karim), 400);
        assertThat(refused.toString()).contains("art. 386");
        run = json(put("/payroll-calcs/" + id + "/variables"), token, """
                [{"employeeId": "%s", "elementCode": "PRET", "amount": 500}, {"employeeId": "%s", "elementCode": "TREIZIEME_MOIS", "amount": 4000}]
                """.formatted(karim, karim), 200);
        JsonNode k = slipOf(json(get("/payroll-calcs/" + id), token, null, 200), "Karim Alaoui");
        assertThat(line(k, "PRET")).isEqualByComparingTo("500"); // a deduction from net, shown as an amount
        assertThat(line(k, "TREIZIEME_MOIS")).isEqualByComparingTo("4000");
        // The 13th month is a gratification: not in the seniority base (no seniority yet anyway: base = 8 000 + 4 000 out).
        assertThat(k.get("seniorityBase").decimalValue()).isEqualByComparingTo("8000");
        run = json(post("/payroll-calcs/" + id + "/validate"), token, null, 200);
        JsonNode entry = json(get("/ledger/entries/" + run.get("entryId").asText()), token, null, 200);
        Map<String, BigDecimal> e = byAccount(entry);
        assertThat(e.get("3431")).isEqualByComparingTo("-500"); // the loan repaid clears the advance to the employee
        k = slipOf(json(get("/payroll-calcs/" + id), token, null, 200), "Karim Alaoui");
        BigDecimal ratio = k.get("employerTotal").decimalValue()
                .divide(k.get("gross").decimalValue().add(k.get("nonTaxable").decimalValue()), 6, RoundingMode.HALF_UP);

        // 3. The cut-off on 17 December: Karim (Yasmine has left) is owed 11 × 1.5 = 16.5 days: 8 000 × 16.5 / 26 = 5 076.92;
        // the organization pays one month a year: 8 000 × 347 / 365 = 7 605.48 earned, 4 000 paid, 3 605.48 due.
        String date = "2026-12-17";
        JsonNode none = json(get("/ledger/cutoff/proposals?date=" + date), token, null, 200);
        assertThat(none.get("pay")).hasSize(1); // the 13th month is off until the organization sets it
        json(put("/payroll-settings/parameters/YEAR_END_BONUS_MONTHS"), token,
                "{\"value\": 1, \"effectiveFrom\": \"2026-01-01\", \"reason\": \"13e mois du contrat\"}", 200);
        JsonNode proposals = json(get("/ledger/cutoff/proposals?date=" + date), token, null, 200);
        Map<String, JsonNode> pay = new HashMap<>();
        proposals.get("pay").forEach(p -> pay.put(p.get("key").asText(), p));
        proposals.get("soc").forEach(p -> pay.put(p.get("key").asText(), p));
        assertThat(pay.get("PAYROLL:LEAVE").get("base").decimalValue()).isEqualByComparingTo("5076.92");
        assertThat(pay.get("PAYROLL:LEAVE").get("accountCode").asText()).isEqualTo("6171");
        assertThat(pay.get("PAYROLL:YEAR_END_BONUS").get("base").decimalValue()).isEqualByComparingTo("3605.48");
        BigDecimal leaveCharges = new BigDecimal("5076.92").multiply(ratio).setScale(2, RoundingMode.HALF_UP);
        BigDecimal bonusCharges = new BigDecimal("3605.48").multiply(ratio).setScale(2, RoundingMode.HALF_UP);
        assertThat(pay.get("PAYROLL:LEAVE_CHARGES").get("base").decimalValue()).isEqualByComparingTo(leaveCharges);
        assertThat(pay.get("PAYROLL:LEAVE_CHARGES").get("accountCode").asText()).isEqualTo("6174");
        assertThat(pay.get("PAYROLL:YEAR_END_BONUS_CHARGES").get("base").decimalValue()).isEqualByComparingTo(bonusCharges);
        // Proposed only: nothing is posted on 4437 yet.
        assertThat(json(get("/ledger/cutoff?date=" + date), token, null, 200).has("entryId")).isFalse();

        StringBuilder lines = new StringBuilder();
        for (String key : List.of("PAYROLL:LEAVE", "PAYROLL:YEAR_END_BONUS", "PAYROLL:LEAVE_CHARGES", "PAYROLL:YEAR_END_BONUS_CHARGES")) {
            JsonNode p = pay.get(key);
            if (!lines.isEmpty()) lines.append(',');
            lines.append("{\"type\": \"%s\", \"accountId\": \"%s\", \"base\": %s, \"label\": \"%s\"}".formatted(
                    key.endsWith("CHARGES") ? "SOC" : "PAY", p.get("accountId").asText(), p.get("base").decimalValue().toPlainString(),
                    p.get("label").asText()));
        }
        JsonNode cut = json(post("/ledger/cutoff"), token, "{\"date\": \"" + date + "\", \"lines\": [" + lines + "]}", 201);
        Map<String, BigDecimal> c = byAccount(cut.get("entry"));
        assertThat(c.get("4437")).isEqualByComparingTo("-8682.40");
        assertThat(c.get("4447")).isEqualByComparingTo(leaveCharges.add(bonusCharges).negate());
        assertThat(cut.get("reversalDate").asText()).isEqualTo("2026-12-18");
        Map<String, BigDecimal> rv = byAccount(cut.get("reversal"));
        assertThat(rv.get("4437")).isEqualByComparingTo("8682.40");
        assertThat(rv.get("4447")).isEqualByComparingTo(leaveCharges.add(bonusCharges));
        // Cancelled, both are reversed.
        json(delete("/ledger/cutoff?date=" + date), token, null, 200);
        assertThat(json(get("/ledger/cutoff?date=" + date), token, null, 200).has("entryId")).isFalse();
    }

    /**
     * Long service with no leave history: the cut-off accrues the days a leaver would be paid (art. 251 limit), not the
     * balance since 2010. By hand: the right is 18 days a year + 1.5 per 5 years of service, so 21 in 2024 (14 years) and
     * 22.5 in 2025 and 2026: 21 + 45 = 66 days in the window, against 337.50 since the hire (5 × 18 + 5 × 19.5 + 5 × 21
     * + 2 × 22.5), 271.50 left out. Per day 7 800 × 1.15 (16 years: 15 %) / 26 = 345.00: 22 770.00, not 116 437.50.
     */
    @Test
    void longServiceAccrualUsesTheLeaverLimit() throws Exception {
        testParametersForDecember2026();
        String token = signUpAndLogin();
        json(put("/payroll-settings"), token, "{\"mode\": \"CALCULATED\"}", 200);
        json(post("/employees"), token, """
                {"firstName": "Omar", "lastName": "Tazi", "hireDate": "2010-01-01", "monthlyGross": 7800}
                """, 201);
        json(post("/employees"), token, """
                {"firstName": "Nadia", "lastName": "Tazi", "hireDate": "2010-01-01", "exitDate": "2026-12-31", "monthlyGross": 7800}
                """, 201);
        json(post("/employees"), token, """
                {"firstName": "Sara", "lastName": "Idrissi", "hireDate": "2026-01-01", "contractType": "INTERN", "monthlyGross": 3000}
                """, 201);

        // The twin who leaves on 31 December is paid the same 66 days.
        String id = json(post("/payroll-calcs"), token, "{\"period\": \"2026-12\"}", 201).get("id").asText();
        JsonNode n = slipOf(json(get("/payroll-calcs/" + id), token, null, 200), "Nadia Tazi");
        assertThat(n.get("leavePayoutDays").decimalValue()).isEqualByComparingTo("66");
        assertThat(line(n, "LEAVE_PAYOUT")).isEqualByComparingTo("22770.00");

        // The cut-off: Omar 66 days → 22 770.00; the intern 12 × 1.5 = 18 days at 3 000 / 26 → 2 076.92.
        json(put("/payroll-settings/parameters/YEAR_END_BONUS_MONTHS"), token,
                "{\"value\": 1, \"effectiveFrom\": \"2026-01-01\", \"reason\": \"13e mois du contrat\"}", 200);
        JsonNode proposals = json(get("/ledger/cutoff/proposals?date=2026-12-31"), token, null, 200);
        Map<String, JsonNode> pay = new HashMap<>();
        proposals.get("pay").forEach(p -> pay.put(p.get("key").asText(), p));
        JsonNode leave = pay.get("PAYROLL:LEAVE");
        assertThat(leave.get("base").decimalValue()).isEqualByComparingTo("24846.92");
        assertThat(leave.get("label").asText()).contains("84.00 j, 2 salarié(s)", "271.50 j au-delà", "art. 251", "1 salarié(s)");
        // The 13th month leaves the intern out and says what it deducts: Omar's full year, 7 800.00.
        JsonNode bonus = pay.get("PAYROLL:YEAR_END_BONUS");
        assertThat(bonus.get("base").decimalValue()).isEqualByComparingTo("7800.00");
        assertThat(bonus.get("label").asText()).contains("1 salarié(s), 1 stagiaire(s) exclu(s)", "prime ponctuelle");
        assertThat(bonus.get("label").asText().length()).isLessThanOrEqualTo(255);
        assertThat(leave.get("label").asText().length()).isLessThanOrEqualTo(255);
    }
}
