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
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * HR step 7, loi 09-08: candidates not hired are purged after the organization's retention period. No official text
 * fixes it, so nothing is purged until the organization sets it; then the candidates rejected (or on a closed opening)
 * whose last activity is older are anonymised, their CV deleted and their notes removed, and the counts stay.
 */
class RecruitmentRetentionFlowTest extends IntegrationTestBase {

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

    private String candidate(String token, String opening, String first, String last) throws Exception {
        return json(post("/recruitment/openings/" + opening + "/candidates"), token,
                "{\"firstName\": \"%s\", \"lastName\": \"%s\", \"email\": \"%s@example.com\", \"phone\": \"0661000000\", \"source\": \"Rekrute\"}"
                        .formatted(first, last, first.toLowerCase()), 201).get("id").asText();
    }

    @Test
    void candidatesNotHiredArePurgedAfterTheOrganizationsPeriod() throws Exception {
        String admin = signUpAndLogin();
        UUID orgId = orgIdOf(admin);
        String unit = json(post("/hr/org-units"), admin, "{\"name\": \"Accueil\", \"parentId\": null, \"costCenterId\": null}", 201)
                .get("id").asText();
        String opening = json(post("/recruitment/openings"), admin,
                "{\"title\": \"Agent d'accueil\", \"orgUnitId\": \"%s\", \"contractType\": \"CDI\", \"positions\": 1}".formatted(unit), 201)
                .get("id").asText();
        json(put("/recruitment/openings/" + opening + "/status"), admin, "{\"status\": \"OPEN\"}", 200);
        String old = candidate(admin, opening, "Yassine", "Berrada");     // rejected two years ago
        String recent = candidate(admin, opening, "Ilham", "Saadi");      // rejected last month
        String active = candidate(admin, opening, "Rachid", "Amrani");    // still in the running
        json(multipart("/recruitment/candidates/" + old + "/cv")
                .file(new MockMultipartFile("file", "cv-yassine.pdf", "application/pdf", "%PDF-1.4 cv".getBytes(StandardCharsets.UTF_8))), admin, null, 200);
        json(post("/recruitment/candidates/" + old + "/notes"), admin, "{\"note\": \"Bon profil, trop junior\"}", 200);
        json(put("/recruitment/candidates/" + old + "/stage"), admin, "{\"stage\": \"REJECTED\", \"reason\": \"Expérience\"}", 200);
        json(put("/recruitment/candidates/" + recent + "/stage"), admin, "{\"stage\": \"REJECTED\", \"reason\": \"Salaire\"}", 200);
        jdbc.update("UPDATE hr_candidate SET updated_at = now() - interval '2 years', stage_changed_at = now() - interval '2 years' WHERE id = ?::uuid", old);
        jdbc.update("UPDATE hr_candidate_event SET created_at = now() - interval '2 years' WHERE candidate_id = ?::uuid", old);
        jdbc.update("UPDATE hr_candidate SET updated_at = now() - interval '1 month', stage_changed_at = now() - interval '1 month' WHERE id = ?::uuid", recent);
        jdbc.update("UPDATE hr_candidate_event SET created_at = now() - interval '1 month' WHERE candidate_id = ?::uuid", recent);

        // No period yet: nothing is due, the purge is refused, compliance says none is set.
        JsonNode r = json(get("/recruitment/retention"), admin, null, 200);
        assertThat(r.has("months")).isFalse();
        assertThat(r.get("status").asText()).isEqualTo("A_VERIFIER");
        assertThat(r.get("sourceRef").asText()).contains("298-AU-2014");
        assertThat(r.get("due")).isEmpty();
        json(post("/recruitment/retention/purge"), admin, null, 409);
        JsonNode co = json(get("/hr/compliance"), admin, null, 200);
        assertThat(co.get("checks").toString()).contains("\"kind\":\"CANDIDATE_RETENTION\"", "\"code\":\"NOT_SET\"");

        // The organization sets 12 months: only the candidate rejected two years ago is due.
        json(put("/payroll-settings/parameters/CANDIDATE_RETENTION_MONTHS"), admin,
                "{\"value\": 12, \"effectiveFrom\": \"2020-01-01\", \"reason\": \"Avis du DPO\"}", 200);
        r = json(get("/recruitment/retention"), admin, null, 200);
        assertThat(r.get("months").decimalValue()).isEqualByComparingTo("12");
        assertThat(r.get("status").asText()).isEqualTo("ORGANIZATION");
        assertThat(r.get("due")).hasSize(1);
        assertThat(r.get("due").get(0).get("name").asText()).isEqualTo("Yassine Berrada");
        assertThat(r.get("due").get(0).get("hasCv").asBoolean()).isTrue();
        co = json(get("/hr/compliance"), admin, null, 200);
        assertThat(co.get("checks").toString()).contains("\"code\":\"DUE\"");

        // Someone without HR rights can neither see nor purge.
        String viewer = tokenForNewUser(orgId, UserRole.VIEWER);
        json(get("/recruitment/retention"), viewer, null, 403);
        json(post("/recruitment/retention/purge"), viewer, null, 403);

        JsonNode p = json(post("/recruitment/retention/purge"), admin, null, 200);
        assertThat(p.get("purged").asInt()).isEqualTo(1);
        assertThat(p.get("files").asInt()).isEqualTo(1);
        assertThat(p.get("retention").get("due")).isEmpty();
        assertThat(p.get("retention").get("purged").asInt()).isEqualTo(1);
        var row = jdbc.queryForMap("SELECT first_name, last_name, email, phone, source, cv_file_id, rejection_reason, stage, purged_at FROM hr_candidate WHERE id = ?::uuid", old);
        assertThat(row.get("first_name")).isEqualTo("Candidat");
        assertThat(row.get("email")).isNull();
        assertThat(row.get("phone")).isNull();
        assertThat(row.get("source")).isNull();
        assertThat(row.get("cv_file_id")).isNull();
        assertThat(row.get("rejection_reason")).isNull();
        assertThat(row.get("stage")).isEqualTo("REJECTED");
        assertThat(row.get("purged_at")).isNotNull();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM hr_candidate_event WHERE candidate_id = ?::uuid AND (kind = 'NOTE' OR note IS NOT NULL)",
                Integer.class, old)).isZero();

        // The pipeline no longer lists them; the others are untouched; the counts keep the rejection.
        JsonNode list = json(get("/recruitment/openings/" + opening + "/candidates"), admin, null, 200);
        assertThat(list.toString()).doesNotContain(old).contains(recent, active);
        assertThat(json(get("/recruitment/openings/" + opening), admin, null, 200).get("counts").get("REJECTED").asInt()).isEqualTo(2);
        json(get("/recruitment/candidates/" + old), admin, null, 404);
    }
}
