package com.bento.crm.payroll;

import com.bento.crm.access.AccessService;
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * HR plan step 4 end to end: an employee signs in with their own account and fills their weekly timesheet with
 * overtime; their manager (from Hierarchies) sends it back or validates it; HR confirms the month, which locks it and
 * gives payroll the validated overtime; the employee reads their payslip once the payroll is validated. Plus the
 * accounts: invitation from the profile, linking at first sign-in with the Employee job role, and the guards.
 */
class HrTimeFlowTest extends IntegrationTestBase {

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private AccessService access;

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
        return r.isEmpty() || !r.startsWith("{") && !r.startsWith("[") ? null : objectMapper.readTree(r);
    }

    private String employee(String token, String first, String last, String unitId, String email) throws Exception {
        String extra = (unitId == null ? "" : ", \"profile\": {\"orgUnitId\": \"" + unitId + "\", \"weeklyHours\": 44}")
                + (email == null ? "" : ", \"email\": \"" + email + "\"");
        return json(post("/employees"), token, "{\"firstName\": \"%s\", \"lastName\": \"%s\", \"hireDate\": \"2025-01-01\", \"monthlyGross\": 9100%s}"
                .formatted(first, last, extra), 201).get("id").asText();
    }

    private static String day(String date, String hours, String ot25, String ot50, String ot100, String reason) {
        return "{\"date\": \"%s\", \"hours\": %s, \"overtime25\": %s, \"overtime50\": %s, \"overtime100\": %s%s}".formatted(date, hours, ot25,
                ot50, ot100, reason == null ? "" : ", \"overtimeReason\": \"" + reason + "\"");
    }

    private static String week(String... days) {
        return "{\"days\": [" + String.join(", ", days) + "]}";
    }

    private static Map<String, JsonNode> by(JsonNode list, String field) {
        Map<String, JsonNode> m = new HashMap<>();
        list.forEach(n -> m.put(n.get(field).asText(), n));
        return m;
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

    @Test
    void timesheetsAreValidatedByTheManagerConfirmedByHrAndPaidAsOvertime() throws Exception {
        testParametersForDecember2026();
        String admin = signUpAndLogin();
        UUID orgId = orgIdOf(admin);
        json(put("/payroll-settings"), admin, "{\"mode\": \"CALCULATED\"}", 200);
        String ventes = json(post("/hr/org-units"), admin, "{\"name\": \"Ventes\", \"parentId\": null, \"costCenterId\": null}", 201)
                .get("id").asText();
        String salmaEmp = employee(admin, "Salma", "Berrada", ventes, null);
        String karimEmp = employee(admin, "Karim", "Alaoui", ventes, null);
        json(put("/hr/org-units/" + ventes), admin, "{\"name\": \"Ventes\", \"parentId\": null, \"costCenterId\": null, \"managerEmployeeId\": \"%s\"}"
                .formatted(salmaEmp), 200);

        // Their Bento accounts, linked by HR.
        String salma = tokenForNewUser(orgId, UserRole.MANAGER);
        String karim = tokenForNewUser(orgId, UserRole.VIEWER);
        String other = tokenForNewUser(orgId, UserRole.MANAGER);
        json(put("/employees/" + karimEmp + "/account"), admin, "{\"userId\": \"" + userIdOf(karim) + "\"}", 200);
        json(put("/employees/" + salmaEmp + "/account"), admin, "{\"userId\": \"" + userIdOf(salma) + "\"}", 200);
        json(put("/employees/" + salmaEmp + "/account"), admin, "{\"userId\": \"" + userIdOf(karim) + "\"}", 409); // one employee each
        Map<String, JsonNode> accounts = by(json(get("/hr/accounts"), admin, null, 200), "employeeId");
        assertThat(accounts.get(karimEmp).get("status").asText()).isEqualTo("ACTIVE");

        // Pointage: each sees their own record; someone not linked gets a clear 404.
        JsonNode me = json(get("/self"), karim, null, 200);
        assertThat(me.get("name").asText()).isEqualTo("Karim Alaoui");
        assertThat(me.get("managerName").asText()).isEqualTo("Salma Berrada");
        assertThat(me.get("manager").asBoolean()).isFalse();
        assertThat(json(get("/self"), salma, null, 200).get("teamSize").asInt()).isEqualTo(1);
        json(get("/self"), other, null, 404);
        json(get("/hr/time/2026-12"), karim, null, 403); // HR only

        // The week of 7 December: overtime needs a reason, a day holds 24 hours at most.
        json(put("/self/timesheets/2026-12-09"), karim, week(day("2026-12-08", "8", "2", "0", "0", null)), 400);
        json(put("/self/timesheets/2026-12-09"), karim, week(day("2026-12-08", "20", "5", "0", "0", "Inventaire")), 400);
        json(put("/self/timesheets/2026-12-09"), karim, week(day("2026-12-15", "8", "0", "0", "0", null)), 400); // not this week
        JsonNode w = json(put("/self/timesheets/2026-12-09"), karim, week(
                day("2026-12-07", "8", "0", "0", "0", null), day("2026-12-08", "8", "2", "0", "0", "Inventaire de fin d'année"),
                day("2026-12-13", "0", "0", "0", "3", "Livraison urgente un dimanche")), 200);
        assertThat(w.get("weekStart").asText()).isEqualTo("2026-12-07");
        assertThat(w.get("status").asText()).isEqualTo("DRAFT");
        assertThat(w.get("hours").decimalValue()).isEqualByComparingTo("16");
        assertThat(w.get("overtime25").decimalValue()).isEqualByComparingTo("2");
        assertThat(w.get("overtime100").decimalValue()).isEqualByComparingTo("3");
        assertThat(w.get("editable").asBoolean()).isTrue();
        assertThat(w.get("calendar")).hasSize(7);
        assertThat(w.get("calendar").get(6).get("working").asBoolean()).isFalse(); // Sunday
        String week1 = json(post("/self/timesheets/2026-12-07/submit"), karim, null, 200).get("id").asText();
        json(put("/self/timesheets/2026-12-07"), karim, week(day("2026-12-07", "8", "0", "0", "0", null)), 409); // submitted

        // A week across November and December: each part is paid in its own month.
        json(put("/self/timesheets/2026-11-30"), karim, week(day("2026-11-30", "8", "1", "0", "0", "Clôture"),
                day("2026-12-01", "8", "0", "1.5", "0", "Clôture du mois")), 200);
        String week0 = json(post("/self/timesheets/2026-11-30/submit"), karim, null, 200).get("id").asText();

        // Validation: the manager sees the team's week; no one decides on their own week; a stranger can't either.
        JsonNode team = json(get("/team/timesheets?week=2026-12-07"), salma, null, 200);
        assertThat(team.get("rows")).hasSize(1);
        assertThat(team.get("rows").get(0).get("status").asText()).isEqualTo("SUBMITTED");
        assertThat(team.get("rows").get(0).get("overtime100").decimalValue()).isEqualByComparingTo("3");
        json(post("/timesheets/" + week1 + "/validate"), karim, null, 403);
        json(post("/timesheets/" + week1 + "/validate"), other, null, 403);
        json(get("/timesheets/" + week1), other, null, 403);
        json(post("/timesheets/" + week1 + "/send-back"), salma, "{\"note\": \"\"}", 400);
        JsonNode back = json(post("/timesheets/" + week1 + "/send-back"), salma, "{\"note\": \"Le dimanche : préciser la livraison\"}", 200);
        assertThat(back.get("status").asText()).isEqualTo("RETURNED");
        assertThat(back.get("decisionNote").asText()).contains("dimanche");
        json(put("/self/timesheets/2026-12-07"), karim, week(
                day("2026-12-07", "8", "0", "0", "0", null), day("2026-12-08", "8", "2", "0", "0", "Inventaire de fin d'année"),
                day("2026-12-13", "0", "0", "0", "3", "Livraison urgente client Atlas")), 200);
        json(post("/self/timesheets/2026-12-07/submit"), karim, null, 200);
        assertThat(json(post("/timesheets/" + week1 + "/validate"), salma, null, 200).get("status").asText()).isEqualTo("VALIDATED");
        json(post("/timesheets/" + week0 + "/validate"), salma, null, 200);
        json(put("/self/timesheets/2026-12-07"), karim, week(day("2026-12-07", "9", "0", "0", "0", null)), 409); // validated

        // A third week waits for the manager: HR can't confirm the month until it is decided.
        json(put("/self/timesheets/2026-12-14"), karim, week(day("2026-12-15", "8", "4", "0", "0", "Salon")), 200);
        String week2 = json(post("/self/timesheets/2026-12-14/submit"), karim, null, 200).get("id").asText();
        JsonNode month = json(get("/hr/time/2026-12"), admin, null, 200);
        JsonNode k = by(month.get("rows"), "employeeId").get(karimEmp);
        assertThat(k.get("overtime25").decimalValue()).isEqualByComparingTo("2"); // 30 November is not December
        assertThat(k.get("overtime50").decimalValue()).isEqualByComparingTo("1.5");
        assertThat(k.get("overtime100").decimalValue()).isEqualByComparingTo("3");
        assertThat(k.get("weeksValidated").asInt()).isEqualTo(2);
        assertThat(k.get("weeksSubmitted").asInt()).isEqualTo(1);
        assertThat(k.get("pendingOvertime").decimalValue()).isEqualByComparingTo("4");
        assertThat(month.get("annualLimit").decimalValue()).isEqualByComparingTo("80"); // décret 2-04-570, art. 2 (V70)
        assertThat(month.get("confirmed").asBoolean()).isFalse();

        // Payroll can't be validated while the month's overtime is not confirmed.
        String run = json(post("/payroll-calcs"), admin, "{\"period\": \"2026-12\"}", 201).get("id").asText();
        assertThat(json(post("/payroll-calcs/" + run + "/validate"), admin, null, 400).get("detail").asText()).contains("Confirm the time");
        json(post("/hr/time/2026-12/confirm"), admin, null, 409);
        json(post("/timesheets/" + week2 + "/send-back"), salma, "{\"note\": \"Le salon était le 16\"}", 200);
        JsonNode confirmed = json(post("/hr/time/2026-12/confirm"), admin, null, 200);
        assertThat(confirmed.get("confirmed").asBoolean()).isTrue();
        json(post("/hr/time/2026-12/confirm"), admin, null, 400);

        // Confirmed: the month's days lock, even for HR's decisions.
        json(put("/self/timesheets/2026-12-14"), karim, week(day("2026-12-16", "8", "4", "0", "0", "Salon")), 400);
        json(post("/timesheets/" + week1 + "/send-back"), salma, "{\"note\": \"Trop tard\"}", 400);

        // The draft was calculated before the time was confirmed: validating recalculates it, keeps the new figures and
        // asks for a review instead of posting payslips without the overtime.
        assertThat(json(post("/payroll-calcs/" + run + "/validate"), admin, null, 409).get("detail").asText())
                .contains("changed since the last calculation");
        assertThat(json(get("/payroll-calcs/" + run), admin, null, 200).get("status").asText()).isEqualTo("DRAFT");
        // The payroll takes the validated overtime of December only.
        JsonNode calc = json(get("/payroll-calcs/" + run), admin, null, 200);
        JsonNode slip = null;
        for (JsonNode p : calc.get("payslips")) if (p.get("employeeName").asText().equals("Karim Alaoui")) slip = p;
        assertThat(slip).isNotNull();
        Map<String, JsonNode> lines = by(slip.get("lines"), "code");
        assertThat(lines.get("OVERTIME_25").get("amount").decimalValue()).isPositive();
        assertThat(lines.get("OVERTIME_50").get("amount").decimalValue()).isPositive();
        assertThat(lines.get("OVERTIME_100").get("amount").decimalValue()).isPositive();
        BigDecimal ot25 = lines.get("OVERTIME_25").get("amount").decimalValue();
        BigDecimal ot100 = lines.get("OVERTIME_100").get("amount").decimalValue();
        // +100 % on 3 hours against +25 % on 2 hours: 3 × 2 ÷ (2 × 1.25) = 2.4 times as much.
        assertThat(ot100.divide(ot25, 2, java.math.RoundingMode.HALF_UP)).isEqualByComparingTo("2.40");

        // Nothing to read before the payroll is validated; then each reads only their own payslip.
        assertThat(json(get("/self/payslips"), karim, null, 200)).isEmpty();
        json(post("/payroll-calcs/" + run + "/validate"), admin, null, 200);
        JsonNode mine = json(get("/self/payslips"), karim, null, 200);
        assertThat(mine).hasSize(1);
        assertThat(mine.get(0).get("period").asText()).isEqualTo("2026-12");
        String slipId = mine.get(0).get("payslipId").asText();
        var pdf = mockMvc.perform(get("/self/payslips/" + slipId + "/pdf").header("Authorization", "Bearer " + karim)).andReturn().getResponse();
        assertThat(pdf.getStatus()).isEqualTo(200);
        assertThat(pdf.getContentType()).isEqualTo("application/pdf");
        json(get("/self/payslips/" + slipId + "/pdf"), salma, null, 404);

        // The time can't reopen under a validated payroll.
        json(post("/hr/time/2026-12/reopen"), admin, null, 400);
    }

    @Test
    void managersDecideTheirTeamsLeaveAndInvitedEmployeesGetPointageOnly() throws Exception {
        String admin = signUpAndLogin();
        UUID orgId = orgIdOf(admin);
        String ventes = json(post("/hr/org-units"), admin, "{\"name\": \"Ventes\", \"parentId\": null, \"costCenterId\": null}", 201)
                .get("id").asText();
        String salmaEmp = employee(admin, "Salma", "Berrada", ventes, null);
        String karimEmp = employee(admin, "Karim", "Alaoui", ventes, null);
        String nadiaEmp = employee(admin, "Nadia", "Tazi", null, "nadia.tazi@example.com");
        json(put("/hr/org-units/" + ventes), admin, "{\"name\": \"Ventes\", \"parentId\": null, \"costCenterId\": null, \"managerEmployeeId\": \"%s\"}"
                .formatted(salmaEmp), 200);
        String salma = tokenForNewUser(orgId, UserRole.MANAGER);
        String karim = tokenForNewUser(orgId, UserRole.VIEWER);
        json(put("/employees/" + salmaEmp + "/account"), admin, "{\"userId\": \"" + userIdOf(salma) + "\"}", 200);
        json(put("/employees/" + karimEmp + "/account"), admin, "{\"userId\": \"" + userIdOf(karim) + "\"}", 200);
        String cp = by(json(get("/self/leave"), karim, null, 200).get("types"), "code").get("CP").get("id").asText();
        String marriage = by(json(get("/hr/leave-types"), admin, null, 200), "code").get("MARIAGE").get("id").asText();

        // The employee asks; the request waits for their manager, who sees it with the team calendar.
        String req = "{\"typeId\": \"%s\", \"startDate\": \"%s\", \"endDate\": \"%s\"}";
        JsonNode asked = json(post("/self/leave-requests"), karim, req.formatted(cp, "2026-12-21", "2026-12-23"), 200);
        assertThat(asked.get("status").asText()).isEqualTo("PENDING");
        assertThat(asked.get("managerName").asText()).isEqualTo("Salma Berrada");
        JsonNode teamLeave = json(get("/team/leave?period=2026-12"), salma, null, 200);
        assertThat(teamLeave.get("pending")).hasSize(1);
        assertThat(teamLeave.get("calendar").get("rows").toString()).contains("Karim Alaoui").doesNotContain("Nadia");
        json(post("/team/leave-requests/" + asked.get("id").asText() + "/approve"), karim, "{}", 403); // not their own
        JsonNode approved = json(post("/team/leave-requests/" + asked.get("id").asText() + "/approve"), salma,
                "{\"overrideReason\": \"Solde anticipé accordé\"}", 200);
        assertThat(approved.get("status").asText()).isEqualTo("APPROVED");
        json(post("/self/leave-requests/" + asked.get("id").asText() + "/cancel"), karim, null, 400); // decided already

        // The manager records an absence for the team, not for someone outside it.
        json(post("/team/absences"), salma, "{\"employeeId\": \"%s\", \"typeId\": \"%s\", \"startDate\": \"2026-12-28\", \"endDate\": \"2026-12-29\"}"
                .formatted(karimEmp, marriage), 200);
        json(post("/team/absences"), salma, "{\"employeeId\": \"%s\", \"typeId\": \"%s\", \"startDate\": \"2026-12-28\", \"endDate\": \"2026-12-29\"}"
                .formatted(nadiaEmp, marriage), 403);
        // The leave shows on the employee's timesheet.
        JsonNode w = json(get("/self/timesheets/2026-12-21"), karim, null, 200);
        assertThat(w.get("calendar").get(0).get("leave").asText()).isEqualTo("Congé payé annuel");

        // Hours typed on a leave day stay on the timesheet but are not worked time: no total, no overtime, nothing paid.
        w = json(put("/self/timesheets/2026-12-21"), karim, week(day("2026-12-21", "8", "2", "0", "0", "Inventaire"),
                day("2026-12-24", "8", "1", "0", "0", "Livraison")), 200);
        assertThat(w.get("days")).hasSize(2);
        assertThat(w.get("hours").decimalValue()).isEqualByComparingTo("8");
        assertThat(w.get("overtime25").decimalValue()).isEqualByComparingTo("1");
        assertThat(w.get("notCountedHours").decimalValue()).isEqualByComparingTo("10");
        String sheet = json(post("/self/timesheets/2026-12-21/submit"), karim, null, 200).get("id").asText();
        JsonNode row = json(get("/team/timesheets?week=2026-12-21"), salma, null, 200).get("rows").get(0);
        assertThat(row.get("hours").decimalValue()).isEqualByComparingTo("8");
        assertThat(row.get("notCountedHours").decimalValue()).isEqualByComparingTo("10");
        json(post("/timesheets/" + sheet + "/validate"), salma, null, 200);
        JsonNode k = by(json(get("/hr/time/2026-12"), admin, null, 200).get("rows"), "employeeId").get(karimEmp);
        assertThat(k.get("overtime25").decimalValue()).isEqualByComparingTo("1");

        // Validation shows only to managers: someone reports to Salma, no one to Karim.
        assertThat(json(get("/auth/me"), salma, null, 200).get("team_manager").asBoolean()).isTrue();
        assertThat(json(get("/auth/me"), karim, null, 200).get("team_manager").asBoolean()).isFalse();

        // HR invites Nadia from her profile; whoever accepts is linked at their first sign-in with the Employee job role.
        JsonNode invited = json(post("/employees/" + nadiaEmp + "/invite"), admin, "{}", 200);
        assertThat(invited.get("status").asText()).isEqualTo("INVITED");
        assertThat(invited.get("invitationEmail").asText()).isEqualTo("nadia.tazi@example.com");
        UUID invitation = UUID.fromString(invited.get("invitationId").asText());
        String nadia = tokenForNewUser(orgId, UserRole.VIEWER);
        UUID nadiaUser = userIdOf(nadia);
        jdbc.update("UPDATE user_invitation SET status = 'ACCEPTED', accepted_user_id = ?, accepted_at = now() WHERE id = ?", nadiaUser, invitation);
        access.claimInvitedEmployee(orgId, nadiaUser);
        access.claimInvitedEmployee(orgId, nadiaUser); // only once
        nadia = reissue(nadia);
        JsonNode meNadia = json(get("/auth/me"), nadia, null, 200);
        assertThat(meNadia.get("job_role").asText()).isEqualTo("EMPLOYEE");
        assertThat(meNadia.get("authorities").toString()).isEqualTo("[\"SELF_SERVICE\"]");
        assertThat(json(get("/self"), nadia, null, 200).get("name").asText()).isEqualTo("Nadia Tazi");
        json(get("/partners"), nadia, null, 403);
        json(get("/employees"), nadia, null, 403);
        assertThat(by(json(get("/hr/accounts"), admin, null, 200), "employeeId").get(nadiaEmp).get("status").asText()).isEqualTo("ACTIVE");
        JsonNode log = json(get("/access/audit"), admin, null, 200);
        assertThat(log.get(0).get("after").asText()).isEqualTo("EMPLOYEE");
        assertThat(log.get(0).has("actorId")).isFalse();
        json(post("/employees/" + nadiaEmp + "/invite"), admin, "{}", 409); // already signs in

        // An HR officer manages accounts; a plain employee can't.
        json(post("/employees/" + karimEmp + "/invite"), karim, "{}", 403);

        // The officer links other people, never themselves (they would read that employee's payslips); an admin may.
        String hr = tokenForNewUser(orgId, UserRole.VIEWER);
        json(put("/access/users/" + userIdOf(hr)), admin, "{\"jobRoleId\": \"%s\", \"added\": [], \"removed\": []}".formatted(
                by(json(get("/access/job-roles"), admin, null, 200), "code").get("HR_OFFICER").get("id").asText()), 200);
        hr = reissue(hr);
        String directorEmp = employee(admin, "Driss", "Directeur", null, null);
        String directorAccount = "/employees/" + directorEmp + "/account";
        json(put(directorAccount), hr, "{\"userId\": \"" + userIdOf(hr) + "\"}", 403);
        json(get("/self/payslips"), hr, null, 404);
        json(put(directorAccount), hr, "{\"userId\": \"" + userIdOf(tokenForNewUser(orgId, UserRole.VIEWER)) + "\"}", 200);
        json(put(directorAccount), hr, "{\"userId\": null}", 200);
        json(put(directorAccount), admin, "{\"userId\": \"" + userIdOf(admin) + "\"}", 200);

        // HR's invitation (no USERS_WRITE) still goes out, as a viewer.
        JsonNode aya = json(post("/employees/" + employee(admin, "Aya", "Idrissi", null, "aya." + UUID.randomUUID() + "@example.com") + "/invite"), hr, "{}", 200);
        assertThat(aya.get("status").asText()).isEqualTo("INVITED");
        assertThat(aya.toString()).doesNotContain("token");
        assertThat(jdbc.queryForObject("SELECT role FROM user_invitation WHERE id = ?", String.class,
                UUID.fromString(aya.get("invitationId").asText()))).isEqualTo("VIEWER");
    }
}
