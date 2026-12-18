package com.bento.crm.payroll;

import com.bento.crm.common.model.UserRole;
import com.bento.crm.support.IntegrationTestBase;
import com.bento.crm.common.context.TenantContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * The access rules for payroll and finance: payroll and HR read the ledger and never write it, yet validating a payroll
 * month still posts its entry; the finance manager reads the payroll and never changes it; the payroll API scopes read
 * the ledger too.
 */
class PayrollAccessFlowTest extends IntegrationTestBase {

    @Autowired
    private JdbcTemplate jdbc;

    @AfterEach
    void clear() {
        TenantContext.clear();
        jdbc.update("DELETE FROM payroll_parameter WHERE source_ref = 'TEST'");
        jdbc.update("DELETE FROM payroll_scale WHERE source_ref = 'TEST'");
    }

    private int status(MockHttpServletRequestBuilder req, String token, String body) throws Exception {
        req.header("Authorization", "Bearer " + token);
        if (body != null) req.contentType(MediaType.APPLICATION_JSON).content(body);
        return mockMvc.perform(req).andReturn().getResponse().getStatus();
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

    /** A new user of the admin's organization with a built-in job role, signed in again so the token carries it. */
    private String userWithJob(String admin, String jobCode, String... added) throws Exception {
        String user = tokenForNewUser(orgIdOf(admin), UserRole.MANAGER);
        String job = null;
        for (JsonNode j : json(get("/access/job-roles"), admin, null, 200)) {
            if (j.get("code").asText().equals(jobCode)) job = j.get("id").asText();
        }
        String roles = String.join(",", java.util.Arrays.stream(added).map(a -> "\"" + a + "\"").toList());
        json(put("/access/users/" + userIdOf(user)), admin,
                "{\"jobRoleId\": \"" + job + "\", \"added\": [" + roles + "], \"removed\": []}", 200);
        return reissue(user);
    }

    @Test
    void payrollPostsWithoutLedgerWriteAndFinanceReadsPayrollOnly() throws Exception {
        testParametersForDecember2026();
        String admin = signUpAndLogin();
        json(put("/payroll-settings"), admin, "{\"mode\": \"CALCULATED\"}", 200);
        json(post("/employees"), admin, """
                {"firstName": "Leila", "lastName": "Amrani", "hireDate": "2024-01-01", "monthlyGross": 9000}
                """, 201);

        // The payroll officer has PAYROLL_WRITE and LEDGER_READ, not LEDGER_WRITE: validating the month posts its entry.
        String officer = userWithJob(admin, "PAYROLL_OFFICER");
        String id = json(post("/payroll-calcs"), officer, "{\"period\": \"2026-12\"}", 201).get("id").asText();
        JsonNode run = json(post("/payroll-calcs/" + id + "/validate"), officer, null, 200);
        String entryId = run.get("entryId").asText();
        assertThat(json(get("/ledger/entries/" + entryId), officer, null, 200).get("sourceType").asText()).isEqualTo("PAYROLL");
        assertThat(status(get("/ledger/accounts"), officer, null)).isEqualTo(200);
        assertThat(status(delete("/ledger/accounts/" + UUID.randomUUID()), officer, null)).isEqualTo(403);

        // HR reads the ledger, never writes it.
        String hr = userWithJob(admin, "HR_OFFICER");
        assertThat(status(get("/ledger/entries/" + entryId), hr, null)).isEqualTo(200);
        assertThat(status(delete("/ledger/accounts/" + UUID.randomUUID()), hr, null)).isEqualTo(403);

        // The finance manager reads the month and its payslips, and cannot calculate, validate or edit employees.
        String finance = userWithJob(admin, "FINANCE_MANAGER");
        assertThat(json(get("/payroll-calcs/" + id), finance, null, 200).get("payslips")).hasSize(1);
        assertThat(status(get("/employees"), finance, null)).isEqualTo(200);
        assertThat(status(post("/payroll-calcs"), finance, "{\"period\": \"2026-11\"}")).isEqualTo(403);
        assertThat(status(post("/payroll-calcs/" + id + "/reopen"), finance, null)).isEqualTo(403);
        assertThat(status(post("/employees"), finance, """
                {"firstName": "X", "lastName": "Y", "hireDate": "2026-01-01", "monthlyGross": 5000}""")).isEqualTo(403);

        // A payroll:read API token reads the ledger (as its owner may), and still cannot write it.
        String agent = JsonPath.read(json(post("/api-tokens"), admin,
                "{\"name\": \"payroll agent\", \"scopes\": [\"payroll:read\"]}", 201).toString(), "$.token");
        assertThat(status(get("/ledger/accounts"), agent, null)).isEqualTo(200);
        assertThat(status(get("/ledger/entries/" + entryId), agent, null)).isEqualTo(200);
        assertThat(status(get("/employees"), agent, null)).isEqualTo(200);
        assertThat(status(post("/payroll-runs"), agent, "{}")).isEqualTo(403);

        // Only payroll or HR rights grant a payroll scope: an accountant (ledger, no payroll) may not, even though the
        // scope reads the ledger; the same accountant may grant ledger:read.
        String accountant = userWithJob(admin, "ACCOUNTANT", "API_TOKENS");
        assertThat(status(post("/api-tokens"), accountant, "{\"name\": \"a\", \"scopes\": [\"payroll:read\"]}")).isEqualTo(403);
        assertThat(status(post("/api-tokens"), accountant, "{\"name\": \"b\", \"scopes\": [\"ledger:read\"]}")).isEqualTo(201);
    }
}
