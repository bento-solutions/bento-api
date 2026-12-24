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
import java.time.LocalDate;
import java.time.YearMonth;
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
 * HR plan step 2 end to end: the org chart (4 levels, each unit's cost centre), grades with dated brackets, the
 * promotion grid (1st of the following month, raised to the new minimum, cancellable until the month is validated), the
 * career history, the full profile (housing on the payslip), the pay-bracket report and the payroll history.
 */
class HrFlowTest extends IntegrationTestBase {

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private HrService hr;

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

    private String unit(String token, String name, String parent, String cc) throws Exception {
        return json(post("/hr/org-units"), token, "{\"name\": \"%s\", \"parentId\": %s, \"costCenterId\": %s}".formatted(name,
                parent == null ? "null" : "\"" + parent + "\"", cc == null ? "null" : "\"" + cc + "\""), 201).get("id").asText();
    }

    private static Map<String, JsonNode> by(JsonNode list, String field) {
        Map<String, JsonNode> m = new HashMap<>();
        list.forEach(n -> m.put(n.get(field).asText(), n));
        return m;
    }

    @Test
    void theOrgChartGradesAndPromotionGridDriveCareers() throws Exception {
        String token = signUpAndLogin();
        UUID orgId = orgIdOf(token);
        String adm = costCenter(token, "ADM");
        String com = costCenter(token, "COM");

        // Org chart: 4 levels at most; a unit without a cost centre posts to its parent's.
        String dg = unit(token, "Direction générale", null, adm);
        String dc = unit(token, "Direction commerciale", dg, null);
        String ventes = unit(token, "Ventes", dc, com);
        String export = unit(token, "Cellule export", ventes, null);
        json(post("/hr/org-units"), token, "{\"name\": \"Trop bas\", \"parentId\": \"" + export + "\"}", 400);
        json(put("/hr/org-units/" + dc), token, "{\"name\": \"Direction commerciale\", \"parentId\": \"" + export + "\"}", 400);
        Map<String, JsonNode> units = by(json(get("/hr/org-units"), token, null, 200), "name");
        assertThat(units.get("Cellule export").get("level").asInt()).isEqualTo(4);
        assertThat(units.get("Cellule export").get("postsToCode").asText()).isEqualTo("COM");
        assertThat(units.get("Direction commerciale").get("postsToCode").asText()).isEqualTo("ADM");

        // Grades and dated brackets.
        String tech = json(post("/hr/grades"), token, "{\"code\": \"tech\", \"name\": \"Technicien\", \"rank\": 1}", 201).get("id").asText();
        String cj = json(post("/hr/grades"), token, "{\"code\": \"CJ\", \"name\": \"Cadre junior\", \"rank\": 2}", 201).get("id").asText();
        String cc = json(post("/hr/grades"), token, "{\"code\": \"CC\", \"name\": \"Cadre confirmé\", \"rank\": 3}", 201).get("id").asText();
        json(post("/hr/grades"), token, "{\"code\": \"CJ\", \"name\": \"Doublon\"}", 400);
        json(put("/hr/grades/" + cj + "/brackets"), token, "{\"effectiveFrom\": \"2026-01-01\", \"min\": 13000, \"max\": 9000}", 400);
        JsonNode cjGrade = json(put("/hr/grades/" + cj + "/brackets"), token,
                "{\"effectiveFrom\": \"2020-01-01\", \"min\": 9000, \"max\": 13000}", 200);
        assertThat(cjGrade.get("bracket").get("mid").decimalValue()).isEqualByComparingTo("11000");
        assertThat(cjGrade.get("code").asText()).isEqualTo("CJ");
        json(put("/hr/grades/" + cc + "/brackets"), token, "{\"effectiveFrom\": \"2020-01-01\", \"min\": 14000, \"mid\": 16000, \"max\": 20000}", 200);

        // The grid: junior to confirmed +8 % after 12 months in grade.
        json(post("/hr/promotion-rules"), token, "{\"fromGradeId\": \"%s\", \"toGradeId\": \"%s\", \"raiseType\": \"PERCENT\", \"raiseValue\": 8}"
                .formatted(cj, cc), 400);
        json(post("/hr/promotion-rules"), token, ("{\"fromGradeId\": \"%s\", \"toGradeId\": \"%s\", \"raiseType\": \"PERCENT\", "
                + "\"raiseValue\": 0.08, \"minMonthsInGrade\": 12}").formatted(cj, cc), 201);
        json(post("/hr/promotion-rules"), token, ("{\"fromGradeId\": \"%s\", \"toGradeId\": \"%s\", \"raiseType\": \"AMOUNT\", "
                + "\"raiseValue\": 1500}").formatted(tech, cj), 201);

        // Hiring outside the bracket needs a reason; the hire is the first line of the career.
        String profile = "\"profile\": {\"gradeId\": \"%s\", \"orgUnitId\": \"%s\"%s}";
        json(post("/employees"), token, """
                {"firstName": "Salma", "lastName": "Berrada", "hireDate": "2025-01-01", "monthlyGross": 15000, %s}
                """.formatted(profile.formatted(cj, export, "")), 400);
        String salma = json(post("/employees"), token, """
                {"firstName": "Salma", "lastName": "Berrada", "hireDate": "2025-01-01", "monthlyGross": 12000, %s}
                """.formatted(profile.formatted(cj, export, "")), 201).get("id").asText();
        String omar = json(post("/employees"), token, """
                {"firstName": "Omar", "lastName": "Kettani", "hireDate": "%s", "monthlyGross": 8500, %s}
                """.formatted(LocalDate.now().minusMonths(2), profile.formatted(cj, ventes, ", \"bracketOverrideReason\": \"Recrue en formation\"")),
                201).get("id").asText();
        json(put("/hr/org-units/" + ventes), token, "{\"name\": \"Ventes\", \"parentId\": \"%s\", \"costCenterId\": \"%s\", \"managerEmployeeId\": \"%s\"}"
                .formatted(dc, com, salma), 200);

        JsonNode s = json(get("/employees/" + salma), token, null, 200);
        assertThat(s.get("costCenterId").asText()).as("unit's cost centre").isEqualTo(com);
        assertThat(s.get("profile").get("gradeCode").asText()).isEqualTo("CJ");
        assertThat(s.get("profile").get("bracketPosition").decimalValue()).isEqualByComparingTo("75.0");
        assertThat(s.get("profile").get("orgUnitPath").toString()).contains("Direction générale", "Cellule export");
        JsonNode o = json(get("/employees/" + omar), token, null, 200);
        assertThat(o.get("profile").get("managerName").asText()).isEqualTo("Salma Berrada");
        assertThat(o.get("profile").get("bracketStatus").asText()).isEqualTo("BELOW");
        JsonNode omarCareer = json(get("/employees/" + omar + "/career"), token, null, 200);
        assertThat(omarCareer.get(0).get("kind").asText()).isEqualTo("HIRE");
        assertThat(omarCareer.get(0).get("overrideReason").asText()).isEqualTo("Recrue en formation");
        Map<String, JsonNode> report = by(json(get("/hr/brackets/report"), token, null, 200), "name");
        assertThat(report.get("Omar Kettani").get("status").asText()).isEqualTo("BELOW");
        assertThat(report.get("Salma Berrada").get("compaRatio").decimalValue()).isEqualByComparingTo("1.091");

        // Promotion: the 1st of next month, raised to the new grade's minimum (12 000 + 8 % = 12 960 < 14 000).
        LocalDate next = LocalDate.now().withDayOfMonth(1).plusMonths(1);
        String req = "{\"employeeId\": \"%s\", \"toGradeId\": \"%s\"%s}";
        json(post("/hr/promotions"), token, req.formatted(salma, tech, ""), 400); // not on the grid
        JsonNode preview = json(post("/hr/promotions/preview"), token, req.formatted(salma, cc, ""), 200);
        assertThat(preview.get("effectiveDate").asText()).isEqualTo(next.toString());
        assertThat(preview.get("salaryAfter").decimalValue()).isEqualByComparingTo("14000");
        assertThat(preview.get("raisedToMinimum").asBoolean()).isTrue();
        assertThat(preview.get("warnings")).isEmpty();
        // Omar has 2-3 months in grade: the grid asks 12, so a reason is needed.
        assertThat(json(post("/hr/promotions/preview"), token, req.formatted(omar, cc, ""), 200).get("warnings").toString()).contains("CONDITION");
        json(post("/hr/promotions"), token, req.formatted(omar, cc, ""), 400);
        json(post("/hr/promotions"), token, req.formatted(omar, cc, ", \"overrideReason\": \"Reprise du portefeuille export\""), 201);

        JsonNode promo = json(post("/hr/promotions"), token, req.formatted(salma, cc, ", \"note\": \"Comité de décembre\""), 201);
        assertThat(promo.get("status").asText()).isEqualTo("PLANNED");
        json(post("/hr/promotions"), token, req.formatted(salma, cc, ""), 400); // one planned at a time
        assertThat(json(get("/employees/" + salma), token, null, 200).get("monthlyGross").decimalValue()).isEqualByComparingTo("12000");
        assertThat(json(get("/employees/" + salma), token, null, 200).get("profile").get("plannedPromotion").get("gradeAfterCode").asText())
                .isEqualTo("CC");

        // On the 1st it applies; until that month's payroll is validated it can be cancelled, giving back the old values.
        assertThat(hr.applyDue(orgId, next)).isEqualTo(2);
        s = json(get("/employees/" + salma), token, null, 200);
        assertThat(s.get("monthlyGross").decimalValue()).isEqualByComparingTo("14000");
        assertThat(s.get("profile").get("gradeCode").asText()).isEqualTo("CC");
        JsonNode cancelled = json(post("/hr/promotions/" + promo.get("id").asText() + "/cancel"), token, null, 200);
        assertThat(cancelled.get("status").asText()).isEqualTo("CANCELLED");
        json(post("/hr/promotions/" + promo.get("id").asText() + "/cancel"), token, null, 400);
        s = json(get("/employees/" + salma), token, null, 200);
        assertThat(s.get("monthlyGross").decimalValue()).isEqualByComparingTo("12000");
        assertThat(s.get("profile").get("gradeCode").asText()).isEqualTo("CJ");

        // Once the month's payroll is validated, no more cancelling.
        JsonNode again = json(post("/hr/promotions"), token, req.formatted(salma, cc, ""), 201);
        hr.applyDue(orgId, next);
        jdbc.update("INSERT INTO payroll_calc_run (organization_id, period, status, payment_date) VALUES (?, ?, 'VALIDATED', ?)",
                orgId, YearMonth.from(next).toString(), next);
        json(post("/hr/promotions/" + again.get("id").asText() + "/cancel"), token, null, 400);
        JsonNode list = json(get("/hr/promotions"), token, null, 200);
        assertThat(list).hasSize(3);
        assertThat(by(list, "id").get(again.get("id").asText()).get("cancellable").asBoolean()).isFalse();
        JsonNode career = json(get("/employees/" + salma + "/career"), token, null, 200);
        assertThat(career.toString()).contains("HIRE", "PROMOTION", "CANCELLED", "Comité de décembre");

        // An employee hired long ago who gets a grade for the first time counts their time from the hire date.
        String rachid = json(post("/employees"), token, """
                {"firstName": "Rachid", "lastName": "Naciri", "hireDate": "2019-03-01", "monthlyGross": 12500}
                """, 201).get("id").asText();
        json(put("/employees/" + rachid), token, """
                {"firstName": "Rachid", "lastName": "Naciri", "hireDate": "2019-03-01", "monthlyGross": 12500, %s}
                """.formatted(profile.formatted(cj, ventes, "")), 200);
        assertThat(json(post("/hr/promotions/preview"), token, req.formatted(rachid, cc, ", \"decidedOn\": \"2027-02-10\""), 200).get("warnings")).isEmpty();

        // A used grade is deactivated, not deleted; a unit with units or staff stays.
        json(delete("/hr/grades/" + cj), token, null, 204);
        assertThat(by(json(get("/hr/grades"), token, null, 200), "code").get("CJ").get("active").asBoolean()).isFalse();
        json(delete("/hr/org-units/" + dc), token, null, 400);
        json(delete("/hr/org-units/" + export), token, null, 400);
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

    @Test
    void theProfileFeedsThePayrollHousingUnitsAndHistory() throws Exception {
        testParametersForDecember2026();
        String token = signUpAndLogin();
        String adm = costCenter(token, "ADM");
        String com = costCenter(token, "COM");
        json(put("/payroll-settings"), token, "{\"mode\": \"CALCULATED\"}", 200);
        json(put("/payroll-settings/parameters/TRANSPORT_EXEMPT_CAP_MONTH"), token,
                "{\"value\": 750, \"effectiveFrom\": \"2026-01-01\", \"reason\": \"Test\"}", 200);
        String dg = unit(token, "Direction générale", null, adm);
        String dc = unit(token, "Direction commerciale", dg, null);
        String ventes = unit(token, "Ventes", dc, com);

        String base = "{\"firstName\": \"%s\", \"lastName\": \"%s\", \"cin\": \"%s\", \"hireDate\": \"2025-09-01\", \"monthlyGross\": %s, "
                + "\"profile\": %s}";
        json(post("/employees"), token, base.formatted("A", "B", "X1", 8000, "{\"rib\": \"123\"}"), 400);
        json(post("/employees"), token, base.formatted("A", "B", "X1", 8000, "{\"workMode\": \"HYBRID\"}"), 400);
        json(post("/employees"), token, base.formatted("A", "B", "X1", 8000, "{\"housing\": \"BENEFIT\"}"), 400);
        String karim = json(post("/employees"), token, base.formatted("Karim", "Alaoui", "BK1", 8000, """
                {"orgUnitId": "%s", "rib": "011 780 0000123456789012 34", "bankName": "Banque Test", "weeklyHours": 44,
                 "workMode": "HYBRID", "remoteDays": 2, "housing": "ALLOWANCE", "housingAmount": 1000,
                 "address": "12 rue Test, Casablanca", "insuranceProvider": "Mutuelle Test", "insuranceNumber": "M-1"}
                """.formatted(ventes).replace("011 780 0000123456789012 34", "011780000012345678901234")), 201).get("id").asText();
        String nadia = json(post("/employees"), token, base.formatted("Nadia", "Tazi", "BK2", 12000,
                "{\"orgUnitId\": \"" + dg + "\", \"housing\": \"BENEFIT\", \"housingAmount\": 2000}"), 201).get("id").asText();
        JsonNode k = json(get("/employees/" + karim), token, null, 200);
        assertThat(k.get("profile").get("rib").asText()).isEqualTo("011780000012345678901234");
        // The list (every employee at once) carries no bank details, address or insurance number.
        JsonNode listed = null;
        for (JsonNode e : json(get("/employees"), token, null, 200)) if (e.get("id").equals(k.get("id"))) listed = e;
        assertThat(listed.get("profile").get("weeklyHours").decimalValue()).isEqualByComparingTo("44");
        for (String field : List.of("rib", "bankName", "address", "insuranceNumber")) {
            assertThat(k.get("profile").hasNonNull(field)).as(field).isTrue();
            assertThat(listed.get("profile").has(field)).as(field + " in the list").isFalse();
        }
        assertThat(k.get("profile").get("remoteDays").asInt()).isEqualTo(2);
        assertThat(k.get("costCenterId").asText()).isEqualTo(com);

        // Transport given to the commercial direction reaches Karim through his unit.
        Map<String, JsonNode> els = by(json(get("/payroll-elements"), token, null, 200), "code");
        assertThat(els.keySet()).contains("LOGEMENT", "AVANTAGE_LOGEMENT", "AVANTAGE_LOGEMENT_RET");
        json(put("/payroll-elements/" + els.get("TRANSPORT").get("id").asText() + "/assignments"), token,
                "[{\"targetType\": \"DEPARTMENT\", \"department\": \"Direction commerciale\", \"value\": 500}]", 200);

        // A housing benefit in kind needs its credit account chosen before the month is calculated.
        json(post("/payroll-calcs"), token, "{\"period\": \"2026-12\"}", 400);
        json(put("/payroll-settings/accounts"), token, "[{\"elementCode\": \"AVANTAGE_LOGEMENT_RET\", \"creditAccount\": \"6131\"}]", 200);
        String id = json(post("/payroll-calcs"), token, "{\"period\": \"2026-12\"}", 201).get("id").asText();
        JsonNode run = json(get("/payroll-calcs/" + id), token, null, 200);
        JsonNode ks = slipOf(run, "Karim Alaoui");
        assertThat(line(ks, "LOGEMENT")).isEqualByComparingTo("1000");
        assertThat(line(ks, "TRANSPORT")).isEqualByComparingTo("500");
        assertThat(ks.get("gross").decimalValue()).isEqualByComparingTo("9000"); // 8 000 + 1 000 housing; transport under its cap
        assertThat(ks.get("costCenterId").asText()).isEqualTo(com);
        JsonNode ns = slipOf(run, "Nadia Tazi");
        assertThat(line(ns, "AVANTAGE_LOGEMENT")).isEqualByComparingTo("2000");
        assertThat(line(ns, "AVANTAGE_LOGEMENT_RET")).isEqualByComparingTo("2000");
        assertThat(ns.get("gross").decimalValue()).isEqualByComparingTo("14000"); // taxed on the benefit, not paid it
        assertThat(ns.get("costCenterId").asText()).isEqualTo(adm);

        run = json(post("/payroll-calcs/" + id + "/validate"), token, null, 200);
        JsonNode entry = json(get("/ledger/entries/" + run.get("entryId").asText()), token, null, 200);
        assertThat(entry.get("totalDebit").decimalValue()).isEqualByComparingTo(entry.get("totalCredit").decimalValue());
        BigDecimal back = BigDecimal.ZERO;
        for (JsonNode l : entry.get("lines")) if (l.get("accountCode").asText().equals("6131")) back = back.add(l.get("credit").decimalValue());
        assertThat(back).isEqualByComparingTo("2000");

        // The payroll history, month by month and year to date.
        JsonNode h = json(get("/employees/" + nadia + "/payroll-history?year=2026"), token, null, 200);
        assertThat(h.get("months")).hasSize(1);
        assertThat(h.get("months").get(0).get("period").asText()).isEqualTo("2026-12");
        assertThat(h.get("ytd").get("gross").decimalValue()).isEqualByComparingTo("14000");
        assertThat(h.get("ytdLines").toString()).contains("AVANTAGE_LOGEMENT");
        assertThat(json(get("/employees/" + nadia + "/payroll-history?year=2025"), token, null, 200).get("months")).isEmpty();

        // A salary changed on the profile is a line of the career, with before and after.
        json(put("/employees/" + karim), token, base.formatted("Karim", "Alaoui", "BK1", 8500, "{\"orgUnitId\": \"" + ventes
                + "\", \"changeNote\": \"Révision annuelle\"}"), 200);
        JsonNode career = json(get("/employees/" + karim + "/career"), token, null, 200);
        assertThat(career.get(0).get("kind").asText()).isEqualTo("CHANGE");
        assertThat(career.get(0).get("salaryBefore").decimalValue()).isEqualByComparingTo("8000");
        assertThat(career.get(0).get("salaryAfter").decimalValue()).isEqualByComparingTo("8500");
        assertThat(career.get(0).get("note").asText()).isEqualTo("Révision annuelle");
    }
}
