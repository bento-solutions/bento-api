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

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/** The family and qualifications of an employee end to end: rights, the payroll they feed, custody, lists and proofs. */
class FamilyQualificationFlowTest extends IntegrationTestBase {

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
        String r = res.getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        assertThat(res.getStatus()).as(r).isEqualTo(expected);
        return r.isEmpty() ? null : objectMapper.readTree(r);
    }

    private static final String EMPLOYEE = """
            {"firstName": "Salma", "lastName": "Berrada", "cin": "%s", "hireDate": "2024-01-01", "monthlyGross": %d, "dependents": %d, "maritalStatus": %s}""";

    private String employee(String token, String cin, int dependents) throws Exception {
        return json(post("/employees"), token, EMPLOYEE.formatted(cin, 12000, dependents, "\"SINGLE\""), 201).get("id").asText();
    }

    private static JsonNode named(JsonNode family, String name) {
        for (JsonNode r : family.get("relatives")) if (r.get("name").asText().equals(name)) return r;
        throw new AssertionError(name + " is not in " + family);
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

    @Test
    void theFamilyReplacesTheTypedDependantsInThePayroll() throws Exception {
        testParametersForDecember2026();
        String token = signUpAndLogin();
        json(put("/payroll-settings"), token, "{\"mode\": \"CALCULATED\"}", 200);
        String salma = employee(token, "AB1", 5);
        String typed = json(post("/employees"), token, """
                {"firstName": "Omar", "lastName": "Kettani", "cin": "AB2", "hireDate": "2024-01-01", "monthlyGross": 12000, "dependents": 4, "maritalStatus": "MARRIED"}
                """, 201).get("id").asText();
        String url = "/employees/" + salma + "/family";
        JsonNode f = json(get(url), token, null, 200);
        assertThat(f.get("relatives")).isEmpty();
        assertThat(f.get("dependents").asInt()).isEqualTo(5);
        assertThat(f.get("dependentsFromFamily").asBoolean()).isFalse();

        f = json(post(url), token, """
                {"relationship": "SPOUSE", "name": "Karim Alami", "cin": "k12", "workStatus": "WORKING", "socialCover": true,
                 "marriages": [{"startedOn": "2015-05-01"}]}""", 201);
        String karim = named(f, "Karim Alami").get("id").asText();
        assertThat(named(f, "Karim Alami").get("insurance").asText()).isEqualTo("COVERED_ELSEWHERE");
        assertThat(named(f, "Karim Alami").get("cin").asText()).isEqualTo("K12");
        json(post(url), token, "{\"relationship\": \"CHILD\", \"name\": \"Lina\", \"birthDate\": \"2017-03-01\", \"otherParentId\": \"" + karim + "\"}", 201);
        json(post(url), token, "{\"relationship\": \"ADOPTED_CHILD\", \"name\": \"Adam\", \"birthDate\": \"1998-01-01\"}", 201);
        f = json(post(url), token, "{\"relationship\": \"OTHER\", \"name\": \"Hajja\", \"atCharge\": true}", 201);
        assertThat(f.get("dependents").asInt()).as("the husband and Lina; Adam is over 27, a parent never counts").isEqualTo(2);
        assertThat(f.get("children").asInt()).isEqualTo(2);
        assertThat(f.get("dependentChildren").asInt()).isEqualTo(1);
        assertThat(f.get("maritalStatus").asText()).isEqualTo("MARRIED");
        assertThat(f.get("typedDependents").asInt()).isEqualTo(5);
        assertThat(named(f, "Adam").get("tax").get("reason").asText()).isEqualTo("AGE_LIMIT");
        assertThat(named(f, "Lina").get("otherParentName").asText()).isEqualTo("Karim Alami");
        // No figure is confirmed for the CNSS allowance: nothing is worked out, and what is missing is named.
        assertThat(named(f, "Lina").get("allowance").get("status").asText()).isEqualTo("TO_CONFIRM");
        assertThat(f.get("toConfirm").toString()).contains("FAMILY_ALLOWANCE_PER_CHILD_MONTH", "FAMILY_ALLOWANCE_CHILD_MAX_AGE");

        // The employee record carries the same; saving its form back does not overwrite what was typed.
        JsonNode e = json(get("/employees/" + salma), token, null, 200);
        assertThat(e.get("dependents").asInt()).isEqualTo(2);
        assertThat(e.get("dependentsFromFamily").asBoolean()).isTrue();
        assertThat(e.get("maritalStatus").asText()).isEqualTo("MARRIED");
        assertThat(e.toString()).as("no relative on the employee record").doesNotContain("Karim");
        e = json(put("/employees/" + salma), token, EMPLOYEE.formatted("AB1", 12500, 2, "\"MARRIED\""), 200);
        assertThat(e.get("dependents").asInt()).isEqualTo(2);
        assertThat(jdbc.queryForMap("SELECT dependents, marital_status FROM employee WHERE id = ?::uuid", salma))
                .containsEntry("dependents", 5).containsEntry("marital_status", "SINGLE");

        // The month: two dependants for Salma, the typed four for Omar.
        JsonNode run = json(post("/payroll-calcs"), token, "{\"period\": \"2026-12\"}", 201);
        run = json(get("/payroll-calcs/" + run.get("id").asText()), token, null, 200);
        for (JsonNode s : run.get("payslips")) {
            boolean isSalma = s.get("employeeId").asText().equals(salma);
            assertThat(s.get("dependents").asInt()).isEqualTo(isSalma ? 2 : 4);
            assertThat(s.get("familyDeduction").decimalValue()).isEqualByComparingTo(isSalma ? "100" : "200");
            assertThat(s.get("maritalStatus").asText()).isEqualTo("MARRIED");
        }
        assertThat(run.get("payslips")).hasSize(2).anyMatch(s -> s.get("employeeId").asText().equals(typed));
        for (JsonNode s : json(get("/payroll-runs/compute?period=2026-12"), token, null, 200).get("payslips")) {
            assertThat(s.get("dependents").asInt()).isEqualTo(s.get("employeeId").asText().equals(salma) ? 2 : 4);
        }

        // Without records, the typed values are back.
        json(delete(url + "/" + karim), token, null, 400); // Lina's father
        for (JsonNode r : json(get(url), token, null, 200).get("relatives")) {
            if (!r.get("id").asText().equals(karim)) json(delete(url + "/" + r.get("id").asText()), token, null, 200);
        }
        f = json(delete(url + "/" + karim), token, null, 200);
        assertThat(f.get("dependents").asInt()).isEqualTo(5);
        assertThat(f.get("maritalStatus").asText()).isEqualTo("SINGLE");
    }

    @Test
    void theAllowanceAccumulatesAfterADivorceUntilCustodyIsFinal() throws Exception {
        String token = signUpAndLogin();
        String url = "/employees/" + employee(token, "AB1", 0) + "/family";
        for (String[] p : new String[][]{{"FAMILY_ALLOWANCE_PER_CHILD_MONTH", "300"}, {"FAMILY_ALLOWANCE_CHILD_MAX_AGE", "21"},
                {"FAMILY_ALLOWANCE_DISABLED_FOR_LIFE", "1"}}) {
            json(put("/payroll-settings/parameters/" + p[0]), token, "{\"value\": " + p[1] + ", \"effectiveFrom\": \"2020-01-01\"}", 200);
        }
        LocalDate today = HrLeaveService.today();
        LocalDate divorce = YearMonth.from(today).minusMonths(3).atDay(1);
        JsonNode f = json(post(url), token, "{\"relationship\": \"SPOUSE\", \"name\": \"Nadia\", \"marriages\": [{\"startedOn\": \"2010-01-01\", "
                + "\"endedOn\": \"" + divorce + "\", \"endReason\": \"DIVORCE\"}]}", 201);
        assertThat(f.get("maritalStatus").asText()).isEqualTo("DIVORCED");
        String nadia = f.get("relatives").get(0).get("id").asText();
        String child = "{\"relationship\": \"CHILD\", \"name\": \"Yanis\", \"birthDate\": \"" + today.minusYears(8) + "\", \"otherParentId\": \"" + nadia + "\"%s}";
        f = json(post(url), token, child.formatted(""), 201);
        JsonNode a = named(f, "Yanis").get("allowance");
        assertThat(a.get("status").asText()).isEqualTo("HELD");
        assertThat(a.get("heldMonths").asInt()).isEqualTo(4);
        assertThat(a.get("heldAmount").decimalValue()).isEqualByComparingTo("1200");
        assertThat(f.get("toConfirm")).isEmpty();

        String yanis = named(f, "Yanis").get("id").asText();
        json(put(url + "/" + yanis), token, child.formatted(", \"custodyHolder\": \"OTHER_PARENT\""), 400); // no date
        json(put(url + "/" + yanis), token, child.formatted(", \"custodyHolder\": \"OTHER_PARENT\", \"custodyDecidedOn\": \"2099-01-01\""), 400);
        f = json(put(url + "/" + yanis), token, child.formatted(", \"custodyHolder\": \"OTHER_PARENT\", \"custodyDecidedOn\": \"" + today + "\""), 200);
        assertThat(named(f, "Yanis").get("allowance").get("status").asText()).as("not final").isEqualTo("HELD");
        f = json(put(url + "/" + yanis), token, child.formatted(", \"custodyHolder\": \"OTHER_PARENT\", \"custodyDecidedOn\": \"" + today
                + "\", \"custodyFinal\": true"), 200);
        a = named(f, "Yanis").get("allowance");
        assertThat(a.get("status").asText()).isEqualTo("ELIGIBLE");
        assertThat(a.get("payee").asText()).isEqualTo("OTHER_PARENT");
        assertThat(a.get("heldAmount").decimalValue()).isEqualByComparingTo("900");

        // A disabled child approved by the CNSS keeps it past the limit.
        f = json(post(url), token, "{\"relationship\": \"CHILD\", \"name\": \"Ilyas\", \"birthDate\": \"1990-01-01\", \"disabled\": true, "
                + "\"disabilityApprovedOn\": \"2008-01-01\"}", 201);
        assertThat(named(f, "Ilyas").get("allowance").get("forLife").asBoolean()).isTrue();
        assertThat(named(f, "Ilyas").get("tax").get("counted").asBoolean()).isTrue();
    }

    @Test
    void impossibleFamiliesAreRefused() throws Exception {
        String token = signUpAndLogin();
        String url = "/employees/" + employee(token, "AB1", 0) + "/family";
        String other = "/employees/" + employee(token, "AB2", 0) + "/family";
        json(post(url), token, "{\"relationship\": \"COUSIN\", \"name\": \"X\"}", 400);
        json(post(url), token, "{\"relationship\": \"OTHER\", \"name\": \" \"}", 400);
        json(post(url), token, "{\"relationship\": \"CHILD\", \"name\": \"X\"}", 400);
        json(post(url), token, "{\"relationship\": \"SPOUSE\", \"name\": \"X\"}", 400);
        String spouse = "{\"relationship\": \"SPOUSE\", \"name\": \"X\", \"marriages\": [%s]}";
        json(post(url), token, spouse.formatted("{\"startedOn\": \"2015-01-01\", \"endedOn\": \"2016-01-01\"}"), 400);
        json(post(url), token, spouse.formatted("{\"startedOn\": \"2015-01-01\", \"endedOn\": \"2014-01-01\", \"endReason\": \"DIVORCE\"}"), 400);
        json(post(url), token, spouse.formatted("{\"startedOn\": \"2010-01-01\"}, {\"startedOn\": \"2015-01-01\"}"), 400);
        json(post(url), token, spouse.formatted("{\"startedOn\": \"2010-01-01\", \"endedOn\": \"2012-01-01\", \"endReason\": \"DEATH\"}, {\"startedOn\": \"2015-01-01\"}"), 400);
        String twice = json(post(url), token, spouse.formatted("{\"startedOn\": \"2015-01-01\"}, {\"startedOn\": \"2010-01-01\", \"endedOn\": \"2012-01-01\", "
                + "\"endReason\": \"DIVORCE\"}"), 201).get("relatives").get(0).get("id").asText();
        // The other parent belongs to the same employee.
        json(post(other), token, "{\"relationship\": \"CHILD\", \"name\": \"Y\", \"birthDate\": \"2015-01-01\", \"otherParentId\": \"" + twice + "\"}", 400);
        json(put(other + "/" + twice), token, spouse.formatted("{\"startedOn\": \"2015-01-01\"}"), 404);
        json(delete(other + "/" + twice), token, null, 404);
    }

    @Test
    void qualificationsTheirListsAndProof() throws Exception {
        String token = signUpAndLogin();
        String emp = employee(token, "AB1", 0);
        String url = "/employees/" + emp + "/qualifications";
        JsonNode lists = json(get("/hr/qualification-lists"), token, null, 200);
        assertThat(lists.get("schools")).isEmpty();
        assertThat(lists.get("specialties")).isEmpty();
        assertThat(lists.get("levels").findValuesAsText("label")).containsExactly("Bac", "Bac+2", "Bac+3", "Bac+5", "Doctorat");
        lists = json(post("/hr/qualification-lists"), token, "{\"kind\": \"LEVEL\", \"label\": \"Certificat\"}", 201);
        assertThat(lists.get("levels").get(5).get("label").asText()).isEqualTo("Certificat");
        json(post("/hr/qualification-lists"), token, "{\"kind\": \"LEVEL\", \"label\": \"bac+5\"}", 400);
        json(post("/hr/qualification-lists"), token, "{\"kind\": \"COLOUR\", \"label\": \"x\"}", 400);

        String document = json(multipart("/hr/documents").file(new MockMultipartFile("file", "master.pdf", "application/pdf", "%PDF-1.4 test".getBytes()))
                .param("employeeId", emp).param("kind", "DIPLOMA").param("title", "Master"), token, null, 201).get("id").asText();
        json(post(url), token, "{\"category\": \"PERSONAL\"}", 400);
        json(post(url), token, "{\"title\": \"Master\", \"category\": \"GIFT\"}", 400);
        json(post(url), token, "{\"title\": \"Master\", \"category\": \"PERSONAL\", \"documentId\": \"" + UUID.randomUUID() + "\"}", 400);
        json(post(url), token, "{\"title\": \"Master\", \"category\": \"PERSONAL\", \"obtainedYear\": 2999}", 400);
        json(post(url), token, "{\"title\": \"PMP\", \"category\": \"COMPANY\", \"obtainedYear\": 2020}", 201);
        JsonNode list = json(post(url), token, """
                {"title": "Master", "school": "ENCG", "level": "Bac+5", "specialty": "Audit", "obtainedOn": "2022-07-01", "mention": "Bien",
                 "category": "RECRUITMENT", "documentId": "%s"}""".formatted(document), 201);
        assertThat(list).hasSize(2);
        assertThat(list.get(0).get("obtainedYear").asInt()).isEqualTo(2022);
        assertThat(list.get(0).get("documentTitle").asText()).isEqualTo("Master");

        // Renaming a level renames it on the qualifications; removing it leaves them.
        String level = null;
        for (JsonNode l : lists.get("levels")) if (l.get("label").asText().equals("Bac+5")) level = l.get("id").asText();
        json(put("/hr/qualification-lists/" + level), token, "{\"label\": \"Master (Bac+5)\"}", 200);
        assertThat(json(get(url), token, null, 200).get(0).get("level").asText()).isEqualTo("Master (Bac+5)");
        json(delete("/hr/qualification-lists/" + level), token, null, 200);
        json(delete("/hr/documents/" + document), token, null, 204);
        JsonNode first = json(get(url), token, null, 200).get(0);
        assertThat(first.get("level").asText()).isEqualTo("Master (Bac+5)");
        assertThat(first.hasNonNull("documentId")).isFalse();
        json(delete(url + "/" + first.get("id").asText()), token, null, 204);
        assertThat(json(get(url), token, null, 200)).hasSize(1);
    }

    @Test
    void theEmployeeRecordsRightsApplyAndOrganizationsAreApart() throws Exception {
        String admin = signUpAndLogin();
        String emp = employee(admin, "AB1", 0);
        String spouse = "{\"relationship\": \"SPOUSE\", \"name\": \"Nadia\", \"marriages\": [{\"startedOn\": \"2015-01-01\"}]}";
        String id = json(post("/employees/" + emp + "/family"), admin, spouse, 201).get("relatives").get(0).get("id").asText();
        String diploma = "{\"title\": \"Master\", \"category\": \"PERSONAL\"}";
        String q = json(post("/employees/" + emp + "/qualifications"), admin, diploma, 201).get(0).get("id").asText();

        // Neither HR nor payroll: nothing.
        String viewer = tokenForNewUser(orgIdOf(admin), UserRole.VIEWER);
        for (String path : List.of("/family", "/qualifications")) json(get("/employees/" + emp + path), viewer, null, 403);
        json(get("/hr/qualification-lists"), viewer, null, 403);
        json(post("/employees/" + emp + "/family"), viewer, spouse, 403);

        // Payroll reads the employee record, so it reads these too; only HR changes them.
        String finance = tokenForNewUser(orgIdOf(admin), UserRole.MANAGER);
        String job = null;
        for (JsonNode j : json(get("/access/job-roles"), admin, null, 200)) if (j.get("code").asText().equals("FINANCE_MANAGER")) job = j.get("id").asText();
        json(put("/access/users/" + userIdOf(finance)), admin, "{\"jobRoleId\": \"" + job + "\", \"added\": [], \"removed\": []}", 200);
        finance = reissue(finance);
        json(get("/employees/" + emp + "/family"), finance, null, 200);
        json(get("/employees/" + emp + "/qualifications"), finance, null, 200);
        json(post("/employees/" + emp + "/family"), finance, spouse, 403);
        json(put("/employees/" + emp + "/family/" + id), finance, spouse, 403);
        json(delete("/employees/" + emp + "/family/" + id), finance, null, 403);
        json(post("/employees/" + emp + "/qualifications"), finance, diploma, 403);
        json(post("/hr/qualification-lists"), finance, "{\"kind\": \"SCHOOL\", \"label\": \"X\"}", 403);

        // An API token that reads employees does not open their family.
        String agent = json(post("/api-tokens"), admin, "{\"name\": \"agent\", \"scopes\": [\"payroll:read\", \"payroll:write\"]}", 201).get("token").asText();
        json(get("/employees/" + emp), agent, null, 200);
        json(get("/employees/" + emp + "/family"), agent, null, 403);

        // Another organization finds nothing.
        String elsewhere = signUpAndLogin();
        json(get("/employees/" + emp + "/family"), elsewhere, null, 404);
        json(put("/employees/" + emp + "/family/" + id), elsewhere, spouse, 404);
        json(delete("/employees/" + emp + "/family/" + id), elsewhere, null, 404);
        json(get("/employees/" + emp + "/qualifications"), elsewhere, null, 404);
        json(delete("/employees/" + emp + "/qualifications/" + q), elsewhere, null, 404);
    }
}
