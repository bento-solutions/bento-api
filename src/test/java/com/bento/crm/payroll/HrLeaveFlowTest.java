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

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * HR plan step 3 end to end: leave types, requests and approval (balance, the 6-month right, the days a type allows),
 * paid-leave balances with an opening balance and seniority, sick days not counted as leave, the team calendar, sick
 * leave with its waiting days and extensions, what the payroll month takes off the gross and shows on the payslip, the
 * lock once the month is validated, and the employee documents kept in the HR-only drive folder.
 */
class HrLeaveFlowTest extends IntegrationTestBase {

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

    private static Map<String, JsonNode> by(JsonNode list, String field) {
        Map<String, JsonNode> m = new HashMap<>();
        list.forEach(n -> m.put(n.get(field).asText(), n));
        return m;
    }

    private String employee(String token, String first, String last, String hired, int gross, String unitId) throws Exception {
        String profile = unitId == null ? "" : ", \"profile\": {\"orgUnitId\": \"" + unitId + "\"}";
        return json(post("/employees"), token, "{\"firstName\": \"%s\", \"lastName\": \"%s\", \"hireDate\": \"%s\", \"monthlyGross\": %d%s}"
                .formatted(first, last, hired, gross, profile), 201).get("id").asText();
    }

    private static String leave(String employee, String type, String from, String to, String extra) {
        return "{\"employeeId\": \"%s\", \"typeId\": \"%s\", \"startDate\": \"%s\", \"endDate\": \"%s\"%s}".formatted(employee, type, from, to, extra);
    }

    @Test
    void leaveRequestsAreApprovedAgainstTheBalanceAndShowOnTheCalendar() throws Exception {
        String token = signUpAndLogin();
        JsonNode settings = json(get("/hr/leave/settings"), token, null, 200);
        assertThat(settings.get("workingDays").toString()).contains("SAT").doesNotContain("SUN");
        assertThat(settings.get("waitingDaysPaid").asBoolean()).isFalse();
        assertThat(settings.get("rules").get("daysPerMonth").decimalValue()).isEqualByComparingTo("1.5");
        assertThat(settings.get("rules").get("annualMax").decimalValue()).isEqualByComparingTo("30");
        json(put("/hr/leave/settings"), token, "{\"workingDays\": [\"MON\", \"XYZ\"], \"waitingDaysPaid\": false, \"sickSalaryMaintained\": false}", 400);
        json(put("/hr/leave/settings"), token, "{\"workingDays\": [\"FRI\", \"MON\", \"TUE\", \"WED\", \"THU\"], \"waitingDaysPaid\": false, "
                + "\"sickSalaryMaintained\": false}", 200);
        json(post("/hr/holidays"), token, "{\"day\": \"2026-12-18\", \"name\": \"Jour férié de test\"}", 201);
        json(post("/hr/holidays"), token, "{\"day\": \"2026-12-18\", \"name\": \"Doublon\"}", 400);

        // The types the law sets, and the organization's own.
        Map<String, JsonNode> types = by(json(get("/hr/leave-types"), token, null, 200), "code");
        assertThat(types.keySet()).contains("CP", "SANS_SOLDE", "MARIAGE", "PATERNITE", "MATERNITE");
        assertThat(types.get("MARIAGE").get("maxDays").decimalValue()).isEqualByComparingTo("4");
        assertThat(types.get("MATERNITE").get("paidBy").asText()).isEqualTo("CNSS");
        assertThat(types.get("CP").get("sourceRef").asText()).contains("art. 231");
        json(post("/hr/leave-types"), token, "{\"code\": \"x\", \"name\": \"Autre CP\", \"kind\": \"OTHER\", \"paidBy\": \"EMPLOYER\", \"usesBalance\": true}", 400);
        String formation = json(post("/hr/leave-types"), token,
                "{\"code\": \"formation\", \"name\": \"Formation\", \"kind\": \"OTHER\", \"paidBy\": \"EMPLOYER\"}", 201).get("id").asText();
        String cp = types.get("CP").get("id").asText();
        String mariage = types.get("MARIAGE").get("id").asText();

        // Salma manages Ventes; Karim (10 years of service in March) works there; Nadia joined in October.
        String salma = employee(token, "Salma", "Berrada", "2025-01-01", 12000, null);
        String dg = json(post("/hr/org-units"), token, "{\"name\": \"Direction\"}", 201).get("id").asText();
        String ventes = json(post("/hr/org-units"), token, "{\"name\": \"Ventes\", \"parentId\": \"%s\", \"managerEmployeeId\": \"%s\"}"
                .formatted(dg, salma), 201).get("id").asText();
        String karim = employee(token, "Karim", "Alaoui", "2016-03-01", 8000, ventes);
        String nadia = employee(token, "Nadia", "Tazi", "2026-10-01", 7000, ventes);

        // An opening balance of 5 days on 1 January 2026, then 2026 accrues 20.75 days (19.5 a year, 21 from March).
        json(post("/hr/leave-adjustments"), token, "{\"employeeId\": \"%s\", \"kind\": \"OPENING\", \"onDate\": \"2026-01-01\", \"days\": 5, "
                .formatted(karim) + "\"reason\": \"Reprise du solde\"}", 201);
        JsonNode bal = json(get("/hr/leave-balances/" + karim + "?asOf=2026-12-31"), token, null, 200).get("balance");
        assertThat(bal.get("accrued").decimalValue()).isEqualByComparingTo("20.75");
        assertThat(bal.get("balance").decimalValue()).isEqualByComparingTo("25.75");
        assertThat(bal.get("annualRight").decimalValue()).isEqualByComparingTo("21");

        // 14–24 December, Monday to Friday, less the holiday on the 18th: 8 days; the manager comes from the org chart.
        JsonNode preview = json(post("/hr/leave-requests/preview"), token, leave(karim, cp, "2026-12-14", "2026-12-24", ""), 200);
        assertThat(preview.get("days").asInt()).isEqualTo(8);
        assertThat(preview.get("balanceBefore").decimalValue()).isEqualByComparingTo("24.00"); // 11 months accrued by the 24th
        assertThat(preview.get("warnings")).isEmpty();
        assertThat(preview.get("managerName").asText()).isEqualTo("Salma Berrada");
        String req = json(post("/hr/leave-requests"), token, leave(karim, cp, "2026-12-14", "2026-12-24", ", \"reason\": \"Fin d'année\""),
                201).get("id").asText();
        json(post("/hr/leave-requests"), token, leave(karim, formation, "2026-12-24", "2026-12-28", ""), 400); // overlaps
        JsonNode approved = json(post("/hr/leave-requests/" + req + "/approve"), token, "{\"note\": \"OK\"}", 200);
        assertThat(approved.get("status").asText()).isEqualTo("APPROVED");
        assertThat(approved.get("managerName").asText()).isEqualTo("Salma Berrada");
        assertThat(json(get("/hr/leave-balances/" + karim + "?asOf=2026-12-31"), token, null, 200).get("balance").get("balance").decimalValue())
                .isEqualByComparingTo("17.75");

        // Before six months of service the right is not open: approving needs a reason.
        preview = json(post("/hr/leave-requests/preview"), token, leave(nadia, cp, "2026-12-21", "2026-12-22", ""), 200);
        assertThat(preview.get("warnings").toString()).contains("NOT_ELIGIBLE").doesNotContain("BALANCE");
        json(post("/hr/leave-requests"), token, leave(nadia, cp, "2026-12-21", "2026-12-22", ", \"approve\": true"), 400);
        json(post("/hr/leave-requests"), token, leave(nadia, cp, "2026-12-21", "2026-12-22",
                ", \"approve\": true, \"overrideReason\": \"Accord de la direction\""), 201);

        // A wedding is 4 days (art. 274): five need a reason.
        String wedding = json(post("/hr/leave-requests"), token, leave(salma, mariage, "2026-12-07", "2026-12-11", ""), 201).get("id").asText();
        json(post("/hr/leave-requests/" + wedding + "/approve"), token, "{}", 400);
        json(post("/hr/leave-requests/" + wedding + "/approve"), token, "{\"overrideReason\": \"Un jour pris sur accord\"}", 200);
        String training = json(post("/hr/leave-requests"), token, leave(salma, formation, "2026-12-28", "2026-12-29", ""), 201).get("id").asText();
        assertThat(json(get("/hr/leave/summary"), token, null, 200).get("pending").asInt()).isEqualTo(1);
        assertThat(json(post("/hr/leave-requests/" + training + "/refuse"), token, "{\"note\": \"Période chargée\"}", 200)
                .get("status").asText()).isEqualTo("REFUSED");
        json(post("/hr/leave-requests/" + training + "/approve"), token, "{}", 400);

        // Sick during the leave: those days are not leave (art. 235), the balance gets them back.
        json(post("/hr/sick-leaves"), token, "{\"employeeId\": \"%s\", \"startDate\": \"2026-12-21\", \"endDate\": \"2026-12-23\"}"
                .formatted(karim), 201);
        assertThat(json(get("/hr/leave-balances/" + karim + "?asOf=2026-12-31"), token, null, 200).get("balance").get("balance").decimalValue())
                .isEqualByComparingTo("20.75");
        // Two days of sickness stay within the waiting days: nothing to file with the CNSS.
        JsonNode shortSick = json(post("/hr/sick-leaves"), token, "{\"employeeId\": \"%s\", \"startDate\": \"2026-12-28\", \"endDate\": \"2026-12-29\"}"
                .formatted(nadia), 201);
        assertThat(shortSick.get("cnssDays").asInt()).isZero();
        assertThat(shortSick.get("warnings").toString()).doesNotContain("CNSS");

        // The calendar: holidays and rest days, each employee's leave and sick leave.
        JsonNode cal = json(get("/hr/leave/calendar?month=2026-12"), token, null, 200);
        assertThat(cal.get("days")).hasSize(31);
        assertThat(cal.get("days").get(17).get("holiday").asText()).isEqualTo("Jour férié de test");
        assertThat(cal.get("days").get(5).get("working").asBoolean()).isFalse(); // Sunday 6 December
        JsonNode karimRow = by(cal.get("rows"), "name").get("Karim Alaoui");
        assertThat(karimRow.get("entries").toString()).contains("\"CP\"", "\"SICK\"");
        assertThat(json(get("/hr/leave-requests?status=APPROVED"), token, null, 200)).hasSize(3);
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

    private static String labelOf(JsonNode slip, String code) {
        for (JsonNode l : slip.get("lines")) if (l.get("code").asText().equals(code)) return l.get("label").asText();
        return null;
    }

    @Test
    void sickAndUnpaidDaysComeOffTheGrossAndTheMonthLocksThem() throws Exception {
        testParametersForDecember2026();
        String token = signUpAndLogin();
        json(put("/payroll-settings"), token, "{\"mode\": \"CALCULATED\"}", 200);
        String omar = employee(token, "Omar", "Kettani", "2025-01-01", 9300, null); // 300 a calendar day in December
        String leila = employee(token, "Leila", "Fassi", "2025-01-01", 6200, null); // 200 a calendar day
        String unpaid = by(json(get("/hr/leave-types"), token, null, 200), "code").get("SANS_SOLDE").get("id").asText();

        // A 5-day sick leave without certificate, then an extension: it continues the sickness (no new waiting days).
        String sick = "{\"employeeId\": \"%s\", \"startDate\": \"%s\", \"endDate\": \"%s\"%s}";
        JsonNode first = json(post("/hr/sick-leaves"), token, sick.formatted(omar, "2026-12-01", "2026-12-05", ""), 201);
        assertThat(first.get("waitingDays").asInt()).isEqualTo(3);
        assertThat(first.get("cnssDays").asInt()).isEqualTo(2);
        assertThat(first.get("cnssDeadline").asText()).isEqualTo("2026-12-31");
        assertThat(first.get("warnings").toString()).contains("CERTIFICATE_MISSING", "CNSS_");
        json(post("/hr/sick-leaves"), token, sick.formatted(omar, "2026-12-04", "2026-12-06", ""), 400); // overlaps
        JsonNode ext = json(post("/hr/sick-leaves"), token, sick.formatted(omar, "2026-12-06", "2026-12-08", ""), 201);
        assertThat(ext.get("extendsId").asText()).isEqualTo(first.get("id").asText());
        assertThat(ext.get("sicknessStart").asText()).isEqualTo("2026-12-01");
        assertThat(ext.get("waitingDays").asInt()).isZero();
        assertThat(ext.get("cnssDays").asInt()).isEqualTo(3);
        json(post("/hr/sick-leaves/" + first.get("id").asText() + "/cancel"), token, null, 400); // the extension follows it
        json(post("/hr/leave-requests"), token, leave(leila, unpaid, "2026-12-14", "2026-12-16", ", \"approve\": true"), 201);

        // The month: waiting days not paid (the law does not oblige the employer: art. 273), the CNSS days off the gross.
        String id = json(post("/payroll-calcs"), token, "{\"period\": \"2026-12\"}", 201).get("id").asText();
        JsonNode run = json(get("/payroll-calcs/" + id), token, null, 200);
        JsonNode o = slipOf(run, "Omar Kettani");
        assertThat(line(o, "SICK_WAITING")).isEqualByComparingTo("-900");
        assertThat(line(o, "SICK_CNSS")).isEqualByComparingTo("-1500");
        assertThat(o.get("gross").decimalValue()).isEqualByComparingTo("6900");
        assertThat(o.get("sickDaysUnpaid").asInt()).isEqualTo(3);
        assertThat(o.get("sickDaysCnss").asInt()).isEqualTo(5);
        assertThat(o.get("daysPresent").asInt()).isEqualTo(20); // 27 working days (Monday to Saturday) less 7 sick ones
        assertThat(o.get("paidLeaveBalance").decimalValue()).isEqualByComparingTo("36"); // 24 months × 1.5
        JsonNode l = slipOf(run, "Leila Fassi");
        assertThat(line(l, "UNPAID_LEAVE")).isEqualByComparingTo("-600");
        assertThat(labelOf(l, "UNPAID_LEAVE")).isEqualTo("Congé sans solde");
        assertThat(l.get("otherAbsenceDays").decimalValue()).isEqualByComparingTo("3");

        // The organization pays the waiting days: recalculated, they stay in the salary.
        json(put("/hr/leave/settings"), token, "{\"workingDays\": [\"MON\", \"TUE\", \"WED\", \"THU\", \"FRI\", \"SAT\"], "
                + "\"waitingDaysPaid\": true, \"sickSalaryMaintained\": false}", 200);
        run = json(post("/payroll-calcs/" + id + "/recalculate"), token, null, 200);
        run = json(get("/payroll-calcs/" + id), token, null, 200);
        o = slipOf(run, "Omar Kettani");
        assertThat(line(o, "SICK_WAITING")).isNull();
        assertThat(o.get("gross").decimalValue()).isEqualByComparingTo("7800");
        assertThat(o.get("sickDaysEmployer").asInt()).isEqualTo(3);

        // Validated, the month is locked: no new sick leave, no cancelled leave, no new holiday in it.
        run = json(post("/payroll-calcs/" + id + "/validate"), token, null, 200);
        JsonNode entry = json(get("/ledger/entries/" + run.get("entryId").asText()), token, null, 200);
        assertThat(entry.get("totalDebit").decimalValue()).isEqualByComparingTo(entry.get("totalCredit").decimalValue());
        json(post("/hr/sick-leaves"), token, sick.formatted(leila, "2026-12-21", "2026-12-22", ""), 400);
        String leilaLeave = json(get("/hr/leave-requests?employeeId=" + leila), token, null, 200).get(0).get("id").asText();
        assertThat(json(get("/hr/leave-requests?employeeId=" + leila), token, null, 200).get(0).get("locked").asBoolean()).isTrue();
        json(post("/hr/leave-requests/" + leilaLeave + "/cancel"), token, null, 400);
        json(post("/hr/holidays"), token, "{\"day\": \"2026-12-25\", \"name\": \"Trop tard\"}", 400);
        // The CNSS filing date can still be completed.
        JsonNode filed = json(put("/hr/sick-leaves/" + first.get("id").asText()), token,
                "{\"employeeId\": \"%s\", \"startDate\": \"2026-12-01\", \"endDate\": \"2026-12-05\", \"cnssFiledOn\": \"2026-12-10\", "
                        .formatted(omar) + "\"certificateReceivedOn\": \"2026-12-02\"}", 200);
        assertThat(filed.get("warnings")).isEmpty();
    }

    @Test
    void documentsLiveInTheEmployeesHrOnlyFolder() throws Exception {
        String token = signUpAndLogin();
        String omar = employee(token, "Omar", "Kettani", "2025-01-01", 9300, null);
        byte[] pdf = "%PDF-1.4 certificat de test".getBytes(StandardCharsets.UTF_8);
        LocalDate soon = LocalDate.now().plusDays(10);

        var upload = multipart("/hr/documents")
                .file(new MockMultipartFile("file", "certificat-omar.pdf", "application/pdf", pdf))
                .param("employeeId", omar).param("kind", "MEDICAL").param("title", "Certificat médical")
                .param("expiresOn", soon.toString());
        JsonNode doc = json(upload, token, null, 201);
        assertThat(doc.get("expiry").asText()).isEqualTo("SOON");
        assertThat(doc.get("sizeBytes").asLong()).isEqualTo(pdf.length);
        json(multipart("/hr/documents").file(new MockMultipartFile("file", "x.exe", "application/x-msdownload", pdf))
                .param("employeeId", omar).param("kind", "OTHER"), token, null, 400);
        json(multipart("/hr/documents").file(new MockMultipartFile("file", "a.pdf", "application/pdf", pdf))
                .param("employeeId", omar).param("kind", "PASSPORT"), token, null, 400);

        String docId = doc.get("id").asText();
        var res = mockMvc.perform(get("/hr/documents/" + docId + "/content").header("Authorization", "Bearer " + token)).andReturn().getResponse();
        assertThat(res.getStatus()).isEqualTo(200);
        assertThat(res.getContentAsByteArray()).isEqualTo(pdf);
        assertThat(json(get("/hr/documents?expiring=true"), token, null, 200)).hasSize(1);
        assertThat(json(get("/hr/leave/summary"), token, null, 200).get("documentsExpiring").asInt()).isEqualTo(1);

        // The certificate attached to a sick leave.
        JsonNode sick = json(post("/hr/sick-leaves"), token, "{\"employeeId\": \"%s\", \"startDate\": \"2026-11-02\", \"endDate\": \"2026-11-03\", "
                .formatted(omar) + "\"documentId\": \"" + docId + "\"}", 201);
        assertThat(sick.get("documentTitle").asText()).isEqualTo("Certificat médical");

        // In the drive, under "Salariés" / the employee: HR sees it, a salesperson does not.
        assertThat(json(get("/drive/folders"), token, null, 200).toString()).contains("Salariés", "Omar Kettani");
        assertThat(json(get("/drive?q=certificat"), token, null, 200).get("files").toString()).contains("certificat-omar.pdf");
        String sales = tokenForNewUser(orgIdOf(token), UserRole.SALESPERSON);
        assertThat(json(get("/drive/folders"), sales, null, 200).toString()).doesNotContain("Salariés");
        assertThat(json(get("/drive?q=certificat"), sales, null, 200).get("files")).isEmpty();
        json(get("/hr/documents"), sales, null, 403);
        json(delete("/drive/files/" + doc.get("fileId").asText()), token, null, 409); // removed from HR, not from the drive

        json(put("/hr/documents/" + docId), token, "{\"kind\": \"MEDICAL\", \"title\": \"Certificat (original)\", \"issuedOn\": \"2026-11-02\"}", 200);
        json(delete("/hr/documents/" + docId), token, null, 204);
        assertThat(json(get("/hr/documents?employeeId=" + omar), token, null, 200)).isEmpty();
        assertThat(json(get("/hr/sick-leaves?employeeId=" + omar), token, null, 200).get(0).hasNonNull("documentId")).isFalse();
    }
}
