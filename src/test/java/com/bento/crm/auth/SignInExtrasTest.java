package com.bento.crm.auth;

import com.bento.crm.support.IntegrationTestBase;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** HR adds to a session (employee link, manager flags) but can never prevent it: here its tables are really broken. */
class SignInExtrasTest extends IntegrationTestBase {

    @Autowired
    private JdbcTemplate jdbc;

    private JsonNode ok(MockHttpServletRequestBuilder req) throws Exception {
        var res = mockMvc.perform(req.contentType(MediaType.APPLICATION_JSON)).andReturn().getResponse();
        assertThat(res.getStatus()).as(res.getContentAsString()).isEqualTo(200);
        return objectMapper.readTree(res.getContentAsString());
    }

    @Test
    void signInRefreshAndMeSurviveABrokenHrTable() throws Exception {
        String email = "hr-down-" + System.nanoTime() + "@example.com";
        mockMvc.perform(post("/organizations").contentType(MediaType.APPLICATION_JSON).content("""
                {"name": "HR down", "admin_email": "%s", "admin_name": "Admin", "admin_password": "TestPassword123!"}
                """.formatted(email))).andReturn();

        // The claim (an UPDATE), the team and the openings all read this table: each statement fails in PostgreSQL.
        jdbc.execute("ALTER TABLE employee RENAME TO employee_broken");
        try {
            JsonNode session = ok(post("/auth/login").content("{\"email\": \"%s\", \"password\": \"TestPassword123!\"}".formatted(email)));
            assertThat(session.get("user").get("authorities").toString()).contains("ADMIN_ACCESS");
            assertThat(session.get("user").path("team_manager").asBoolean()).isFalse();
            assertThat(session.get("user").path("hiring_manager").asBoolean()).isFalse();

            // The refresh token was really saved, and refreshing works too.
            JsonNode refreshed = ok(post("/auth/refresh").content("{\"refresh_token\": \"" + session.get("refresh_token").asText() + "\"}"));
            JsonNode me = ok(get("/auth/me").header("Authorization", "Bearer " + refreshed.get("access_token").asText()));
            assertThat(me.get("email").asText()).isEqualTo(email);
            assertThat(me.path("team_manager").asBoolean()).isFalse();
        } finally {
            jdbc.execute("ALTER TABLE employee_broken RENAME TO employee");
        }
    }
}
