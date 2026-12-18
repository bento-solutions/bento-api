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

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * HR plan step 6 end to end: HR writes an opening (department, hiring manager, grade and its bracket, hours, planned
 * salary and its cost), opens it, adds candidates with their CV; the hiring manager, signed in with their own account,
 * sees only that opening, reads the CVs, adds notes and moves candidates; HR hires one, which creates the employee with
 * everything the opening knew, and the opening is filled.
 */
class RecruitmentFlowTest extends IntegrationTestBase {

    @Autowired
    private JdbcTemplate jdbc;

    @AfterEach
    void clear() {
        TenantContext.clear();
        jdbc.update("DELETE FROM payroll_parameter WHERE source_ref = 'TEST-RECRUIT'");
        jdbc.update("DELETE FROM payroll_scale WHERE source_ref = 'TEST-RECRUIT'");
    }

    private JsonNode json(MockHttpServletRequestBuilder req, String token, String body, int expected) throws Exception {
        req.header("Authorization", "Bearer " + token);
        if (body != null) req.contentType(MediaType.APPLICATION_JSON).content(body);
        var res = mockMvc.perform(req).andReturn().getResponse();
        String r = res.getContentAsString();
        assertThat(res.getStatus()).as(r).isEqualTo(expected);
        return r.isEmpty() || !r.startsWith("{") && !r.startsWith("[") ? null : objectMapper.readTree(r);
    }

    private static boolean absent(JsonNode n, String field) {
        return !n.has(field) || n.get(field).isNull();
    }

    /** Rates for today so the planned salary's cost can be worked out. */
    private void testParametersForToday() {
        LocalDate first = LocalDate.now().withDayOfMonth(1);
        LocalDate last = first.plusMonths(1).minusDays(1);
        EngineFixtures.candidateValues().forEach((code, value) -> jdbc.update("""
                INSERT INTO payroll_parameter (code, value, unit, effective_from, effective_to, source_ref, status)
                VALUES (?, ?, 'RATE', ?, ?, 'TEST-RECRUIT', 'CONVENTION')
                """, code, value, first, last));
        for (String scale : List.of(PayrollParameters.SENIORITY_SCALE, PayrollParameters.OVERTIME_SCALE)) {
            int pos = 1;
            for (PayrollParameters.Step s : EngineFixtures.candidateScales().get(scale)) {
                jdbc.update("""
                        INSERT INTO payroll_scale (scale, effective_from, effective_to, position, lower_bound, upper_bound, rate, source_ref, status)
                        VALUES (?, ?, ?, ?, ?, ?, ?, 'TEST-RECRUIT', 'CONVENTION')
                        """, scale, first, last, pos++, s.lower(), s.upper(), s.rate());
            }
        }
    }

    @Test
    void anOpeningIsFilledFromItsCandidates() throws Exception {
        testParametersForToday();
        String admin = signUpAndLogin();
        UUID orgId = orgIdOf(admin);

        // Hierarchies: the department, its manager, and the grade with its bracket.
        String ventes = json(post("/hr/org-units"), admin, "{\"name\": \"Ventes\", \"parentId\": null, \"costCenterId\": null}", 201)
                .get("id").asText();
        String salmaEmp = json(post("/employees"), admin, """
                {"firstName": "Salma", "lastName": "Berrada", "hireDate": "2024-01-01", "monthlyGross": 15000,
                 "profile": {"orgUnitId": "%s"}}""".formatted(ventes), 201).get("id").asText();
        json(put("/hr/org-units/" + ventes), admin, "{\"name\": \"Ventes\", \"parentId\": null, \"costCenterId\": null, \"managerEmployeeId\": \"%s\"}"
                .formatted(salmaEmp), 200);
        String grade = json(post("/hr/grades"), admin, "{\"code\": \"C2\", \"name\": \"Commercial confirmé\", \"rank\": 2}", 201).get("id").asText();
        json(put("/hr/grades/" + grade + "/brackets"), admin,
                "{\"effectiveFrom\": \"2026-01-01\", \"min\": 8000, \"mid\": 10000, \"max\": 12000}", 200);

        // Salma signs in with her own account; another employee does too.
        String salma = tokenForNewUser(orgId, UserRole.VIEWER);
        json(put("/employees/" + salmaEmp + "/account"), admin, "{\"userId\": \"" + userIdOf(salma) + "\"}", 200);
        String otherEmp = json(post("/employees"), admin, "{\"firstName\": \"Karim\", \"lastName\": \"Alaoui\", \"hireDate\": \"2024-01-01\"}", 201)
                .get("id").asText();
        String other = tokenForNewUser(orgId, UserRole.VIEWER);
        json(put("/employees/" + otherEmp + "/account"), admin, "{\"userId\": \"" + userIdOf(other) + "\"}", 200);

        // ── The opening ──
        String body = """
                {"title": "Commercial terrain", "orgUnitId": "%s", "hiringManagerId": "%s", "gradeId": "%s", "contractType": "CDI",
                 "positions": 1, "education": "Bac+3 commerce", "experience": "3 ans", "skills": "Prospection, négociation",
                 "languages": "Arabe, français", "description": "Développer le portefeuille clients de Casablanca.",
                 "weeklyHours": 44, "timeBasis": "FULL_TIME", "schedule": "SHIFT", "workMode": "HYBRID", "remoteDays": 1,
                 "targetStart": "2027-02-01", "plannedSalary": 10000}""".formatted(ventes, salmaEmp, grade);
        json(post("/recruitment/openings"), admin, body.replace("\"remoteDays\": 1", "\"remoteDays\": null"), 400); // hybrid needs days
        json(post("/recruitment/openings"), admin, body.replace("\"CDI\"", "\"FREELANCE\""), 400);
        JsonNode o = json(post("/recruitment/openings"), admin, body, 201);
        String opening = o.get("id").asText();
        assertThat(o.get("status").asText()).isEqualTo("DRAFT");
        assertThat(o.get("bracket").get("min").decimalValue()).isEqualByComparingTo("8000");
        assertThat(o.get("bracketStatus").asText()).isEqualTo("INSIDE");
        assertThat(o.get("unitManagerName").asText()).isEqualTo("Salma Berrada");
        assertThat(o.get("hiringManagerName").asText()).isEqualTo("Salma Berrada");
        assertThat(o.get("cost").get("monthlyCost").decimalValue()).isGreaterThan(o.get("plannedSalary").decimalValue());
        assertThat(o.get("cost").get("annualCost").decimalValue()).isEqualByComparingTo(o.get("cost").get("monthlyCost").decimalValue().multiply(java.math.BigDecimal.valueOf(12)));

        // A draft: the hiring manager does not see it yet, and takes no candidates.
        assertThat(json(get("/recruitment/openings"), salma, null, 200)).isEmpty();
        assertThat(json(get("/auth/me"), salma, null, 200).get("hiring_manager").asBoolean()).isFalse();
        json(post("/recruitment/openings/" + opening + "/candidates"), admin, "{\"firstName\": \"Amine\", \"lastName\": \"Tazi\"}", 409);
        json(put("/recruitment/openings/" + opening + "/status"), admin, "{\"status\": \"FILLED\"}", 409);
        o = json(put("/recruitment/openings/" + opening + "/status"), admin, "{\"status\": \"OPEN\"}", 200);
        assertThat(o.get("status").asText()).isEqualTo("OPEN");
        assertThat(o.get("openedOn").asText()).isEqualTo(LocalDate.now(java.time.ZoneId.of("Africa/Casablanca")).toString());

        // The job description file.
        byte[] pdf = "%PDF-1.4 fiche de poste".getBytes(StandardCharsets.UTF_8);
        o = json(multipart("/recruitment/openings/" + opening + "/description-file")
                .file(new MockMultipartFile("file", "fiche-commercial.pdf", "application/pdf", pdf)), admin, null, 200);
        assertThat(o.get("descriptionFileName").asText()).isEqualTo("fiche-commercial.pdf");

        // ── Candidates ──
        String amine = json(post("/recruitment/openings/" + opening + "/candidates"), admin, """
                {"firstName": "Amine", "lastName": "Tazi", "email": "amine.tazi@example.com", "phone": "0661000001",
                 "source": "Rekrute", "expectedSalary": 11000}""", 201).get("id").asText();
        json(post("/recruitment/openings/" + opening + "/candidates"), admin,
                "{\"firstName\": \"Amine\", \"lastName\": \"T.\", \"email\": \"AMINE.TAZI@example.com\"}", 409); // applied already
        String nora = json(post("/recruitment/openings/" + opening + "/candidates"), admin,
                "{\"firstName\": \"Nora\", \"lastName\": \"Idrissi\", \"email\": \"nora@example.com\"}", 201).get("id").asText();
        String hamid = json(post("/recruitment/openings/" + opening + "/candidates"), admin,
                "{\"firstName\": \"Hamid\", \"lastName\": \"Fassi\"}", 201).get("id").asText();
        byte[] cv = "%PDF-1.4 cv amine".getBytes(StandardCharsets.UTF_8);
        JsonNode c = json(multipart("/recruitment/candidates/" + amine + "/cv")
                .file(new MockMultipartFile("file", "cv-amine.pdf", "application/pdf", cv)), admin, null, 200);
        assertThat(c.get("cvFileName").asText()).isEqualTo("cv-amine.pdf");
        json(multipart("/recruitment/candidates/" + amine + "/cv")
                .file(new MockMultipartFile("file", "cv.exe", "application/x-msdownload", cv)), admin, null, 400);

        // ── The hiring manager: only this opening ──
        assertThat(json(get("/auth/me"), salma, null, 200).get("hiring_manager").asBoolean()).isTrue();
        assertThat(json(get("/auth/me"), other, null, 200).get("hiring_manager").asBoolean()).isFalse();
        JsonNode mine = json(get("/recruitment/openings"), salma, null, 200);
        assertThat(mine).hasSize(1);
        assertThat(mine.get(0).get("canEdit").asBoolean()).isFalse();
        assertThat(json(get("/recruitment"), salma, null, 200).get("activeCandidates").asInt()).isEqualTo(3);
        assertThat(json(get("/recruitment/openings/" + opening + "/candidates"), salma, null, 200)).hasSize(3);
        var res = mockMvc.perform(get("/recruitment/candidates/" + amine + "/cv").header("Authorization", "Bearer " + salma)).andReturn().getResponse();
        assertThat(res.getStatus()).isEqualTo(200);
        assertThat(res.getContentAsByteArray()).isEqualTo(cv);
        c = json(put("/recruitment/candidates/" + amine + "/stage"), salma, "{\"stage\": \"INTERVIEW\"}", 200);
        assertThat(c.get("stage").asText()).isEqualTo("INTERVIEW");
        c = json(post("/recruitment/candidates/" + amine + "/notes"), salma, "{\"note\": \"Très bon entretien, connaît le terrain.\"}", 200);
        assertThat(c.get("notes").asInt()).isEqualTo(1);
        assertThat(c.get("events")).hasSize(3); // received, interview, note
        json(put("/recruitment/candidates/" + nora + "/stage"), salma, "{\"stage\": \"REJECTED\", \"reason\": \"Pas de permis de conduire\"}", 200);
        // ...but not what stays with HR.
        json(put("/recruitment/openings/" + opening), salma, body, 403);
        json(post("/recruitment/openings/" + opening + "/candidates"), salma, "{\"firstName\": \"X\", \"lastName\": \"Y\"}", 403);
        json(post("/recruitment/candidates/" + amine + "/hire"), salma, "{\"hireDate\": \"2027-02-01\"}", 403);
        json(put("/recruitment/candidates/" + amine + "/stage"), salma, "{\"stage\": \"HIRED\"}", 400); // only through Hire
        // Another employee sees nothing.
        assertThat(json(get("/recruitment/openings"), other, null, 200)).isEmpty();
        json(get("/recruitment/openings/" + opening + "/candidates"), other, null, 403);
        json(get("/recruitment/candidates/" + amine), other, null, 403);
        json(post("/recruitment/candidates/" + amine + "/notes"), other, "{\"note\": \"?\"}", 403);

        // ── Hire ──
        json(put("/recruitment/candidates/" + amine + "/stage"), admin, "{\"stage\": \"OFFER\"}", 200);
        json(put("/recruitment/candidates/" + amine), admin, """
                {"firstName": "Amine", "lastName": "Tazi", "email": "amine.tazi@example.com", "phone": "0661000001",
                 "source": "Rekrute", "expectedSalary": 11000, "offeredSalary": 12500}""", 200);
        json(post("/recruitment/candidates/" + nora + "/hire"), admin, "{\"hireDate\": \"2027-02-01\"}", 409); // rejected
        json(post("/recruitment/candidates/" + amine + "/hire"), admin, "{\"hireDate\": \"2027-02-01\"}", 400); // 12 500 above the bracket
        JsonNode h = json(post("/recruitment/candidates/" + amine + "/hire"), admin,
                "{\"hireDate\": \"2027-02-01\", \"cin\": \"BK123456\", \"bracketReason\": \"Expérience rare sur le secteur\"}", 200);
        assertThat(h.get("openingStatus").asText()).isEqualTo("FILLED");
        assertThat(h.get("candidate").get("stage").asText()).isEqualTo("HIRED");
        assertThat(h.get("invited").asBoolean()).isFalse();
        String emp = h.get("employeeId").asText();
        JsonNode e = json(get("/employees/" + emp), admin, null, 200);
        assertThat(e.get("firstName").asText()).isEqualTo("Amine");
        assertThat(e.get("cin").asText()).isEqualTo("BK123456");
        assertThat(e.get("jobTitle").asText()).isEqualTo("Commercial terrain");
        assertThat(e.get("contractType").asText()).isEqualTo("CDI");
        assertThat(e.get("hireDate").asText()).isEqualTo("2027-02-01");
        assertThat(e.get("monthlyGross").decimalValue()).isEqualByComparingTo("12500");
        assertThat(e.get("email").asText()).isEqualTo("amine.tazi@example.com");
        JsonNode p = e.get("profile");
        assertThat(p.get("gradeCode").asText()).isEqualTo("C2");
        assertThat(p.get("orgUnitName").asText()).isEqualTo("Ventes");
        assertThat(p.get("managerName").asText()).isEqualTo("Salma Berrada");
        assertThat(p.get("weeklyHours").decimalValue()).isEqualByComparingTo("44");
        assertThat(p.get("workMode").asText()).isEqualTo("HYBRID");
        assertThat(p.get("timeBasis").asText()).isEqualTo("FULL_TIME"); // step 7: from the opening
        assertThat(p.get("schedule").asText()).isEqualTo("SHIFT");
        assertThat(p.get("remoteDays").asInt()).isEqualTo(1);
        assertThat(p.get("bracketStatus").asText()).isEqualTo("ABOVE");

        // Filled: no second hire, the hire is not moved, a hired candidate is not deleted.
        json(post("/recruitment/candidates/" + hamid + "/hire"), admin, "{\"hireDate\": \"2027-02-01\", \"salary\": 9000}", 409);
        json(put("/recruitment/candidates/" + amine + "/stage"), admin, "{\"stage\": \"OFFER\"}", 409);
        json(delete("/recruitment/candidates/" + amine), admin, null, 409);
        json(post("/recruitment/candidates/" + amine + "/hire"), admin, "{\"hireDate\": \"2027-02-01\"}", 409);
        JsonNode ov = json(get("/recruitment"), admin, null, 200);
        assertThat(ov.get("hiredThisYear").asInt()).isEqualTo(1);
        assertThat(ov.get("openOpenings").asInt()).isZero();

        // A rejected candidate can be removed, with their CV and contact details.
        json(delete("/recruitment/candidates/" + nora), admin, null, 204);
        assertThat(json(get("/recruitment/openings/" + opening + "/candidates"), admin, null, 200)).hasSize(2);
        assertThat(jdbc.queryForObject("SELECT email FROM hr_candidate WHERE id = ?", String.class, UUID.fromString(nora))).isNull();

        // A second position re-opens it; an opening with candidates is closed, not deleted.
        body = body.replace("\"positions\": 1", "\"positions\": 2");
        assertThat(json(put("/recruitment/openings/" + opening), admin, body, 200).get("status").asText()).isEqualTo("OPEN");
        json(delete("/recruitment/openings/" + opening), admin, null, 409);
        o = json(put("/recruitment/openings/" + opening + "/status"), admin, "{\"status\": \"CLOSED\"}", 200);
        assertThat(o.get("closedOn").asText()).isNotEmpty();
        json(put("/recruitment/openings/" + opening), admin, body, 409); // closed: open it again first

        // A draft with nothing on it is deleted.
        String draft = json(post("/recruitment/openings"), admin, "{\"title\": \"Stagiaire comptable\", \"contractType\": \"INTERN\"}", 201)
                .get("id").asText();
        json(put("/recruitment/openings/" + draft + "/status"), admin, "{\"status\": \"OPEN\"}", 400); // needs a department
        json(delete("/recruitment/openings/" + draft), admin, null, 204);
        assertThat(absent(json(get("/recruitment/openings/" + opening), admin, null, 200), "simulationId")).isTrue();
    }
}
