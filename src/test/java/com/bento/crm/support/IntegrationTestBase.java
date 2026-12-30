package com.bento.crm.support;

import com.bento.crm.auth.service.JwtService;
import com.bento.crm.common.model.UserRole;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Shared Testcontainers + MockMvc scaffolding for controller integration tests, plus a helper
 * that signs up a fresh organization/admin user and returns a bearer token. Going through the
 * real signup -> login flow (rather than @WithMockUser) exercises the actual JWT/authority wiring,
 * which is what caught bugs like the broken /auth/refresh contract and the Partner response casing
 * mismatch during this audit.
 *
 * <p><b>Singleton container pattern.</b> The containers are {@code static} and started once from a
 * static initialiser, with no {@code @Testcontainers}/{@code @Container} lifecycle management.
 * Those annotations stop static containers in {@code afterAll} of <em>each</em> test class, but
 * Spring caches the application context (identical config across the suite) and keeps pointing it
 * at the now-dead port — which is why every class after the first failed with
 * "Could not open JPA EntityManager". Started once and left running (Ryuk reaps them when the JVM
 * exits), one Postgres and one Redis serve the whole suite and the cached context stays valid.
 *
 * <p>The schema is built by <b>Flyway running the real migrations</b>, then Hibernate is left on
 * {@code ddl-auto=validate} — the production setting. A mismatch between an entity and a migration
 * now fails a test instead of only surfacing at production startup.
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.flyway.enabled=true",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.PostgreSQLDialect",
        "app.rate-limit.enabled=false",
        "app.payments.mock-enabled=true",
        "JWT_SECRET=test-only-secret-key-not-for-production-use-minimum-32-bytes"
})
public abstract class IntegrationTestBase {

    public static final PostgreSQLContainer<?> postgres;
    public static final GenericContainer<?> redis;
    private static final Path fileStorage;
    /** Stand-in for the Baileys bot, shared by the whole suite like the containers. */
    protected static final FakeBot fakeBot = new FakeBot();
    /** Stand-in for Google's OAuth and Calendar endpoints. */
    protected static final FakeGoogle fakeGoogle = new FakeGoogle();

    static {
        // Match the production/dev image (docker-compose*.yml) so schema behaviour the tests
        // verify is the behaviour that will run in production.
        postgres = new PostgreSQLContainer<>("postgres:15-alpine")
                .withDatabaseName("crm_test_db")
                .withUsername("postgres")
                .withPassword("postgres");
        redis = new GenericContainer<>("redis:7-alpine")
                .withExposedPorts(6379);
        postgres.start();
        redis.start();
        // The default FILE_STORAGE_PATH (/data/uploads) only exists inside the container image.
        try {
            fileStorage = Files.createTempDirectory("crm-test-uploads");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // Testcontainers assigns random host ports, so the datasource/redis coordinates baked into
    // application.yml (localhost:5432/6379) never match. Without this, Spring silently falls
    // back to those defaults and either hits a developer's local Postgres or fails outright --
    // which is what happened before this fix (see the audit note in AuthControllerTest).
    @DynamicPropertySource
    static void containerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
        registry.add("FILE_STORAGE_PATH", fileStorage::toString);
        registry.add("whatsapp.baileys.base-url", fakeBot::baseUrl);
        registry.add("whatsapp.baileys.api-key", () -> FakeBot.API_KEY);
        registry.add("whatsapp.baileys.webhook-secret", () -> FakeBot.WEBHOOK_SECRET);
        registry.add("app.calendar.google.client-id", () -> FakeGoogle.CLIENT_ID);
        registry.add("app.calendar.google.client-secret", () -> FakeGoogle.CLIENT_SECRET);
        registry.add("app.calendar.google.token-key", () -> FakeGoogle.TOKEN_KEY);
        registry.add("app.calendar.google.redirect-uri", () -> "http://localhost:4310/calendar");
        registry.add("app.calendar.google.auth-url", () -> fakeGoogle.baseUrl() + "/auth");
        registry.add("app.calendar.google.token-url", () -> fakeGoogle.baseUrl() + "/token");
        registry.add("app.calendar.google.revoke-url", () -> fakeGoogle.baseUrl() + "/revoke");
        registry.add("app.calendar.google.api-url", () -> fakeGoogle.baseUrl() + "/calendar");
        // The tests ask for a sync themselves; the scheduler must not run one in the middle of a test.
        registry.add("app.calendar.google.sync-initial-delay-ms", () -> "86400000");
    }

    @Autowired
    protected MockMvc mockMvc;

    @Autowired
    protected ObjectMapper objectMapper;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private JdbcTemplate testJdbc;

    @Autowired
    private com.bento.crm.access.AccessService accessService;

    protected int testSequence = 0;

    @BeforeEach
    void resetSequence() {
        testSequence++;
    }

    /** The organization id carried by an access token's {@code org} claim. */
    /**
     * The id of one of the organization's seeded cost centers (DIR, COM, PROD, ADM, IT, MKT): an
     * expense needs one.
     */
    protected String costCenter(String accessToken, String code) throws Exception {
        String body = mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/ledger/cost-centers").header("Authorization", "Bearer " + accessToken))
                .andReturn().getResponse().getContentAsString();
        for (com.fasterxml.jackson.databind.JsonNode c : objectMapper.readTree(body)) {
            if (code.equals(c.get("code").asText())) return c.get("id").asText();
        }
        throw new AssertionError("No cost center " + code + " in " + body);
    }

    /** The ADM cost center's id, for expenses whose cost center does not matter to the test. */
    protected String costCenter(String accessToken) throws Exception {
        return costCenter(accessToken, "ADM");
    }

    protected UUID orgIdOf(String accessToken) throws Exception {
        return UUID.fromString(claimsOf(accessToken).get("org").asText());
    }

    /** The user id carried by an access token's subject. */
    protected UUID userIdOf(String accessToken) throws Exception {
        return UUID.fromString(claimsOf(accessToken).get("sub").asText());
    }

    /**
     * Adds a user with {@code role} to the organization and returns a real access token for them.
     * Cheaper than the invitation flow (which needs a mocked mailer, and so a separate Spring
     * context); the filters only verify the token, exactly as they do for a logged-in user.
     */
    protected String tokenForNewUser(UUID orgId, UserRole role) {
        UUID userId = UUID.randomUUID();
        UUID accountId = UUID.randomUUID();
        String email = role.name().toLowerCase() + "-" + userId + "@example.com";
        testJdbc.update("INSERT INTO account (id, email, password_hash) VALUES (?, ?, 'not-a-real-hash')",
                accountId, email);
        testJdbc.update("INSERT INTO app_user (id, organization_id, account_id, email, display_name, role) "
                        + "VALUES (?, ?, ?, ?, ?, ?)",
                userId, orgId, accountId, email, "Test " + role.name(), role.name());
        return jwtService.generateAccessToken(userId, orgId, role);
    }

    /**
     * A fresh access token for the user behind {@code accessToken}, carrying their current job role and access roles,
     * as the next sign-in or refresh would.
     */
    protected String reissue(String accessToken) throws Exception {
        UUID orgId = orgIdOf(accessToken);
        UUID userId = userIdOf(accessToken);
        com.bento.crm.common.model.UserRole role = com.bento.crm.common.model.UserRole.valueOf(
                testJdbc.queryForObject("SELECT role FROM app_user WHERE id = ?", String.class, userId));
        return jwtService.generateAccessToken(userId, orgId, role, accessService.permissions(orgId, userId, role));
    }

    private com.fasterxml.jackson.databind.JsonNode claimsOf(String accessToken) throws Exception {
        String payload = new String(Base64.getUrlDecoder().decode(accessToken.split("\\.")[1]), StandardCharsets.UTF_8);
        return objectMapper.readTree(payload);
    }

    /**
     * Signs up a brand-new organization with a fresh admin user (unique email per call so tests
     * don't collide) and returns the admin's access token.
     */
    protected String signUpAndLogin() throws Exception {
        String uniqueSuffix = System.nanoTime() + "-" + testSequence;
        String email = "admin-" + uniqueSuffix + "@example.com";
        String password = "TestPassword123!";

        String signupPayload = """
                {
                  "name": "Test Org %s",
                  "industry": "Technology",
                  "default_currency": "USD",
                  "timezone": "UTC",
                  "admin_email": "%s",
                  "admin_name": "Test Admin",
                  "admin_password": "%s"
                }
                """.formatted(uniqueSuffix, email, password);

        mockMvc.perform(post("/organizations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(signupPayload))
                .andReturn();

        String loginPayload = """
                {
                  "email": "%s",
                  "password": "%s"
                }
                """.formatted(email, password);

        String loginResponse = mockMvc.perform(post("/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loginPayload))
                .andReturn().getResponse().getContentAsString();

        return objectMapper.readTree(loginResponse).get("access_token").asText();
    }
}
