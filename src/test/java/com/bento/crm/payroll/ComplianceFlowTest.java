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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * HR step 7: the month's compliance report. The SMIG (full time and part time, 2025 and 2026 decrees), the annual
 * overtime quota (80 h, 100 h at most), the 10-hour day, a negative leave balance and the payslip data, each with the
 * reference read in the official text.
 */
class ComplianceFlowTest extends IntegrationTestBase {

    @Autowired
    private JdbcTemplate jdbc;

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
        return r.isEmpty() || !r.startsWith("{") && !r.startsWith("[") ? null : objectMapper.readTree(r);
    }

    private String employee(String token, String first, String last, String gross, String weekly, boolean ids) throws Exception {
        String extra = ids ? ", \"cin\": \"BK" + Math.abs(last.hashCode() % 100000) + "\", \"cnssNumber\": \"1" + Math.abs(first.hashCode() % 1000000)
                + "\", \"jobTitle\": \"Agent\"" : "";
        String profile = weekly == null ? "" : ", \"profile\": {\"weeklyHours\": " + weekly + "}";
        return json(post("/employees"), token, """
                {"firstName": "%s", "lastName": "%s", "hireDate": "2024-01-01", "monthlyGross": %s%s%s}"""
                .formatted(first, last, gross, extra, profile), 201).get("id").asText();
    }

    /** Validated weeks: each Monday from the date, one day with the overtime given. */
    private void overtime(UUID orgId, String employeeId, LocalDate firstMonday, int weeks, String normal, String ot) {
        for (int w = 0; w < weeks; w++) {
            LocalDate monday = firstMonday.plusWeeks(w);
            UUID sheet = jdbc.queryForObject("""
                    INSERT INTO hr_timesheet (organization_id, employee_id, week_start, status) VALUES (?, ?, ?, 'VALIDATED') RETURNING id
                    """, UUID.class, orgId, UUID.fromString(employeeId), monday);
            jdbc.update("""
                    INSERT INTO hr_timesheet_day (timesheet_id, work_date, hours, overtime_25, overtime_reason) VALUES (?, ?, ?, ?, 'Inventaire')
                    """, sheet, monday, new BigDecimal(normal), new BigDecimal(ot));
        }
    }

    private static List<JsonNode> of(JsonNode report, String kind) {
        List<JsonNode> out = new ArrayList<>();
        report.get("checks").forEach(c -> { if (c.get("kind").asText().equals(kind)) out.add(c); });
        return out;
    }

    private static JsonNode forName(List<JsonNode> checks, String name) {
        return checks.stream().filter(c -> c.has("employeeName") && c.get("employeeName").asText().equals(name)).findFirst().orElse(null);
    }

    @Test
    void theMonthIsCheckedAgainstTheOfficialReferences() throws Exception {
        String admin = signUpAndLogin();
        UUID orgId = orgIdOf(admin);

        String below = employee(admin, "Hassan", "Bennis", "3000", "44", true);       // full time, under 17,92 × 2 288 / 12
        employee(admin, "Nadia", "Rami", "1800", "22", true);                         // half time, above half the SMIG
        employee(admin, "Rachid", "Saidi", "1600", "22", true);                       // half time, under
        String noIds = employee(admin, "Sara", "Kabbaj", "6000", null, false);         // no CIN, CNSS number nor job
        String ot90 = employee(admin, "Omar", "Fassi", "9000", "44", true);
        String ot105 = employee(admin, "Ali", "Tazi", "9000", "44", true);

        // 9 weeks × 10 h = 90 h (beyond 80: consult the staff representatives); 7 × 15 h = 105 h (beyond 100).
        overtime(orgId, ot90, LocalDate.of(2026, 1, 5), 9, "8", "10");
        overtime(orgId, ot105, LocalDate.of(2026, 1, 5), 7, "0", "15");
        overtime(orgId, ot90, LocalDate.of(2026, 6, 1), 1, "8", "3");                  // an 11-hour day in June
        json(post("/hr/leave-adjustments"), admin, """
                {"employeeId": "%s", "kind": "ADJUSTMENT", "onDate": "2026-05-01", "days": -60, "reason": "Avance sur congés"}"""
                .formatted(below), 201);

        JsonNode r = json(get("/hr/compliance?period=2026-06"), admin, null, 200);
        assertThat(r.get("period").asText()).isEqualTo("2026-06");
        assertThat(r.get("employees").asInt()).isEqualTo(6);

        // The references, read in the official texts.
        JsonNode refs = r.get("references");
        assertThat(refs).hasSize(6);
        refs.forEach(ref -> assertThat(ref.get("status").asText()).as(ref.get("code").asText()).isEqualTo("CONFIRMED"));
        assertThat(refs.get(0).get("code").asText()).isEqualTo("SMIG_HOURLY");
        assertThat(refs.get(0).get("value").decimalValue()).isEqualByComparingTo("17.92");
        assertThat(of(r, "PARAMETER")).isEmpty();

        // SMIG: 17,92 × 2 288 / 12 = 3 416,75 full time; 1 708,37 for 22 h.
        List<JsonNode> smig = of(r, "SMIG");
        assertThat(smig).hasSize(2);
        assertThat(forName(smig, "Hassan Bennis").get("limit").decimalValue()).isEqualByComparingTo("3416.75");
        assertThat(forName(smig, "Hassan Bennis").get("severity").asText()).isEqualTo("ERROR");
        assertThat(forName(smig, "Rachid Saidi").get("limit").decimalValue()).isEqualByComparingTo("1708.37");
        assertThat(forName(smig, "Nadia Rami")).isNull();

        // Overtime: 90 h needs the staff representatives (warning); 105 h passes the 100 h maximum (error).
        List<JsonNode> year = of(r, "OVERTIME_YEAR");
        assertThat(forName(year, "Omar Fassi").get("code").asText()).isEqualTo("NEEDS_CONSULTATION");
        assertThat(forName(year, "Omar Fassi").get("value").decimalValue()).isEqualByComparingTo("93");
        assertThat(forName(year, "Omar Fassi").get("limit").decimalValue()).isEqualByComparingTo("80");
        assertThat(forName(year, "Ali Tazi").get("code").asText()).isEqualTo("ABOVE_MAX");
        assertThat(forName(year, "Ali Tazi").get("severity").asText()).isEqualTo("ERROR");
        assertThat(forName(year, "Ali Tazi").get("limit").decimalValue()).isEqualByComparingTo("100");

        // The 11-hour day of 1 June (8 h + 3 h), against 10 h.
        List<JsonNode> days = of(r, "WORK_DAY");
        assertThat(days).hasSize(1);
        assertThat(days.get(0).get("date").asText()).isEqualTo("2026-06-01");
        assertThat(days.get(0).get("value").decimalValue()).isEqualByComparingTo("11");

        // Leave: the balance below zero.
        assertThat(forName(of(r, "LEAVE_BALANCE"), "Hassan Bennis")).isNotNull();

        // Payslip data: the employer has no address nor CNSS number yet; Sara has no CIN, CNSS number nor job.
        JsonNode er = of(r, "PAYSLIP_EMPLOYER").get(0);
        assertThat(er.get("fields").toString()).contains("employerAddress", "employerCnss").doesNotContain("employerName");
        JsonNode sara = forName(of(r, "PAYSLIP_EMPLOYEE"), "Sara Kabbaj");
        assertThat(sara.get("fields").toString()).contains("cin", "cnssNumber", "jobTitle").doesNotContain("hireDate");
        assertThat(sara.get("ref").asText()).contains("346-05", "[À VÉRIFIER");
        assertThat(sara.get("employeeId").asText()).isEqualTo(noIds);
        assertThat(r.get("errors").asInt()).isEqualTo(3);

        // In 2025 the SMIG was 17,10: 17,10 × 2 288 / 12 = 3 260,40.
        JsonNode y2025 = json(get("/hr/compliance?period=2025-06"), admin, null, 200);
        assertThat(forName(of(y2025, "SMIG"), "Hassan Bennis").get("limit").decimalValue()).isEqualByComparingTo("3260.40");
        assertThat(of(y2025, "OVERTIME_YEAR")).isEmpty();

        // Someone without HR or payroll rights cannot read it.
        String viewer = tokenForNewUser(orgId, UserRole.VIEWER);
        json(get("/hr/compliance?period=2026-06"), viewer, null, 403);
        json(get("/hr/compliance?period=juin"), admin, null, 400);
    }

    @Test
    void theSmigIsProratedForPartTimeOnly() {
        BigDecimal h = new BigDecimal("17.92");
        BigDecimal year = new BigDecimal("2288");
        BigDecimal week = new BigDecimal("44");
        assertThat(ComplianceService.smigFor(h, year, week, null)).isEqualByComparingTo("3416.75");
        assertThat(ComplianceService.smigFor(h, year, week, new BigDecimal("48"))).isEqualByComparingTo("3416.75");
        assertThat(ComplianceService.smigFor(h, year, week, new BigDecimal("30"))).isEqualByComparingTo("2329.60");
        assertThat(ComplianceService.smigFor(null, year, week, null)).isNull();
        assertThat(ComplianceService.smigFor(h, null, week, null)).isNull();
    }
}
