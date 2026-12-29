package com.bento.crm.assistant.voice;

import com.anthropic.models.messages.ContentBlock;
import com.anthropic.models.messages.Message;
import com.anthropic.models.messages.StopReason;
import com.anthropic.models.messages.TextBlock;
import com.anthropic.models.messages.Usage;
import com.bento.crm.ai.ClaudeClient;
import com.bento.crm.common.model.UserRole;
import com.bento.crm.support.IntegrationTestBase;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MvcResult;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The assistant end to end, with a scripted model: who may use it; the two-step change (write
 * calls queued with their exact arguments while answering, then run by Bento exactly as shown
 * after one confirmation); follow-up changes; conversations that survive a restart; documents,
 * pictures included; the budget and the usage log.
 */
@Import(VoiceAssistantTest.ScriptedModelConfig.class)
// MockMvc's result printer reads the response's headers while the stream's own thread writes them: off here.
@org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc(print = org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint.NONE)
class VoiceAssistantTest extends IntegrationTestBase {

    /** Plays back prepared completions and keeps what it was sent. */
    static final class ScriptedModel implements VoiceModel {
        final ConcurrentLinkedQueue<JsonNode> replies = new ConcurrentLinkedQueue<>();
        final List<List<String>> toolsOffered = new CopyOnWriteArrayList<>();
        final List<String> conversations = new CopyOnWriteArrayList<>();

        @Override public boolean configured() { return true; }
        @Override public String modelName() { return "scripted"; }

        @Override
        public JsonNode complete(ArrayNode messages, ArrayNode tools) {
            List<String> names = new ArrayList<>();
            tools.forEach(t -> names.add(t.path("function").path("name").asText()));
            toolsOffered.add(names);
            conversations.add(messages.toString());
            JsonNode next = replies.poll();
            if (next == null) throw new VoiceModelException("script ran out", null);
            return next;
        }
    }

    @TestConfiguration
    static class ScriptedModelConfig {
        @Bean
        @Primary
        ScriptedModel scriptedModel() {
            return new ScriptedModel();
        }
    }

    @Autowired
    private ScriptedModel model;
    @Autowired
    private VoiceAssistantService service;
    @Autowired
    private VoiceAssistantProperties props;
    @Autowired
    private JdbcTemplate jdbc;
    /** Claude, which transcribes pictures and scans: not set up unless a test says so, and never called for real. */
    @MockitoBean
    private ClaudeClient claude;
    private final ObjectMapper json = new ObjectMapper();

    @BeforeEach
    void clearScript() throws InterruptedException {
        model.replies.clear();
        // A request left running by an earlier test ends on the empty script before this one starts.
        for (int i = 0; i < 100 && !service.idle(); i++) Thread.sleep(50);
        model.toolsOffered.clear();
        model.conversations.clear();
    }

    @Test
    void offUntilAnAdminSwitchesItOn_thenOpenToAdminsAndToTheUsersTheyChoose() throws Exception {
        String admin = signUpAndLogin();
        assertThat(access(admin)).isEqualTo("OFF");
        settings(admin, "{\"enabled\": true, \"monthlyBudgetUsd\": 30, \"userIds\": []}");
        assertThat(access(admin)).isEqualTo("READY");
        // An admin who joins after the list was saved is not on it, and needs no place there.
        String laterAdmin = tokenForNewUser(orgIdOf(admin), UserRole.ADMIN);
        assertThat(access(laterAdmin)).isEqualTo("READY");

        String sales = tokenForNewUser(orgIdOf(admin), UserRole.SALESPERSON);
        assertThat(access(sales)).isEqualTo("NOT_ALLOWED");
        mockMvc.perform(put("/assistant/voice/settings").header("Authorization", "Bearer " + sales)
                .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\": false}")).andExpect(status().isForbidden());
        mockMvc.perform(post("/assistant/voice/ask").header("Authorization", "Bearer " + sales)
                .contentType(MediaType.APPLICATION_JSON).content("{\"text\": \"hello\"}")).andExpect(status().isForbidden());

        // The settings page is told who has it as an admin, apart from the people chosen.
        settings(admin, "{\"userIds\": [\"" + userIdOf(sales) + "\"]}");
        assertThat(access(sales)).isEqualTo("READY");
        JsonNode saved = json.readTree(mockMvc.perform(get("/assistant/voice/settings").header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        List<String> admins = new ArrayList<>();
        saved.path("adminIds").forEach(id -> admins.add(id.asText()));
        assertThat(admins).containsExactlyInAnyOrder(String.valueOf(userIdOf(admin)), String.valueOf(userIdOf(laterAdmin)));
        assertThat(saved.path("userIds")).hasSize(1);

        // Off means off for everyone, admins included.
        settings(admin, "{\"enabled\": false}");
        assertThat(access(laterAdmin)).isEqualTo("OFF");
    }

    @Test
    void aChangeIsQueuedWithItsArguments_thenRunExactlyAsShownOnceConfirmed() throws Exception {
        String admin = readyUser();
        UUID org = orgIdOf(admin);

        // Asked: a write call with a wrong argument is not queued; a wrong one is queued then discarded;
        // the right one is queued. Nothing is written while answering.
        model.replies.add(toolCall("tasks_create", "{\"titel\": \"Call Atlas\"}"));
        model.replies.add(toolCall("tasks_create", "{\"title\": \"Call Atlsa\"}"));
        model.replies.add(toolCall(VoiceAssistantService.DISCARD, "{}"));
        model.replies.add(toolCall("tasks_create", "{\"title\": \"Call Atlas\", \"priority\": \"URGENT\", \"dueDate\": \"2027-01-15\"}"));
        model.replies.add(text("I will create the urgent task Call Atlas, due 2027-01-15."));
        String ask = stream(post("/assistant/voice/ask"), admin, "{\"text\": \"remind me to call Atlas\", \"lang\": \"en\", \"via\": \"typed\"}");
        assertThat(model.toolsOffered.get(0)).contains("tasks_list", "tasks_create", "crm_partner_overview", "files_read",
                VoiceAssistantService.DISCARD, "screen_act");
        assertThat(model.conversations.get(1)).contains("not queued").contains("titel is not an argument of tasks_create");
        assertThat(model.conversations.get(2)).contains("Queued as step 1");
        assertThat(model.conversations.get(3)).contains("were discarded");
        assertThat(tasks(org, "Call Atlas")).isZero();
        assertThat(tasks(org, "Call Atlsa")).isZero();

        JsonNode reply = json.readTree(dataOf(ask, "reply"));
        String conversation = reply.path("conversationId").asText();
        JsonNode proposal = reply.path("proposal");
        assertThat(proposal.path("summary").asText()).contains("urgent task Call Atlas");
        assertThat(proposal.path("steps")).hasSize(1);
        assertThat(proposal.path("steps").get(0).path("tool").asText()).isEqualTo("tasks_create");
        assertThat(proposal.path("steps").get(0).path("arguments").path("title").asText()).isEqualTo("Call Atlas");

        // Confirmed: Bento runs the queued call itself, with exactly those arguments; the model only says what was done.
        model.replies.add(text("Done: task Call Atlas created."));
        String confirm = stream(post("/assistant/voice/confirm"), admin, "{\"conversationId\": \"" + conversation + "\"}");
        assertThat(json.readTree(dataOf(confirm, "done")).path("changed").get(0).asText()).isEqualTo("tasks_create");
        assertThat(tasks(org, "Call Atlas")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT priority FROM task WHERE organization_id = ? AND title = 'Call Atlas'", String.class, org))
                .isEqualTo("URGENT");
        JsonNode done = json.readTree(dataOf(confirm, "reply"));
        assertThat(done.path("text").asText()).isEqualTo("Done: task Call Atlas created.");
        assertThat(done.path("results").get(0).path("ok").asBoolean()).isTrue();
        assertThat(done.path("proposal").isObject()).isFalse();
        assertThat(model.conversations.get(model.conversations.size() - 1)).contains("The person confirmed").contains("tasks_create: done");

        // The same proposal cannot be confirmed twice.
        mockMvc.perform(post("/assistant/voice/confirm").header("Authorization", "Bearer " + admin)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"conversationId\": \"" + conversation + "\"}"))
                .andExpect(status().isConflict());

        // Every model call was logged with its tokens and cost: five while answering, one after the confirmation.
        Integer calls = jdbc.queryForObject("SELECT COUNT(*) FROM voice_assistant_usage WHERE organization_id = ?", Integer.class, org);
        assertThat(calls).isEqualTo(6);
    }

    @Test
    void queuedChangesBuildOnEachOther_andAFollowUpChangeIsProposedAfterTheConfirmation() throws Exception {
        String admin = readyUser();
        UUID org = orgIdOf(admin);

        // A company registration paper: the contact, its legal identity and its person, the last two pointing at the first.
        model.replies.add(toolCall("crm_create_partner", "{\"type\": \"CUSTOMER\", \"name\": \"Atlas Distribution\", "
                + "\"city\": \"Casablanca\", \"stage\": \"QUALIFIED\", \"source\": \"REFERRAL\", \"temperature\": \"HOT\"}"));
        model.replies.add(toolCall("crm_save_customer_card", "{\"partnerId\": \"$1.id\", \"ice\": \"001 234 567 000 089\", "
                + "\"ifNumber\": \"40123456\", \"rc\": \"345678\", \"rcCity\": \"Casablanca\", "
                + "\"addressStreet\": \"12 Rue Ibnou Mounir\", \"addressCity\": \"Casablanca\"}"));
        model.replies.add(toolCall("crm_add_contact", "{\"partnerId\": \"$1.id\", \"name\": \"Karim Alaoui\", \"jobTitle\": \"DAF\", "
                + "\"email\": \"karim@atlas.example\"}"));
        model.replies.add(text("I will create Atlas Distribution with its ICE, IF and RC, and add Karim Alaoui, its DAF."));
        String ask = stream(post("/assistant/voice/ask"), admin, "{\"text\": \"add this company\", \"lang\": \"en\"}");
        JsonNode proposal = json.readTree(dataOf(ask, "reply")).path("proposal");
        assertThat(proposal.path("steps")).hasSize(3);
        assertThat(proposal.path("steps").get(1).path("arguments").path("partnerId").asText()).isEqualTo("$1.id");
        assertThat(partners(org, "Atlas Distribution")).isZero();
        String conversation = json.readTree(dataOf(ask, "reply")).path("conversationId").asText();

        // A reference to a step that does not exist is refused when queued.
        model.replies.add(toolCall("crm_add_contact", "{\"partnerId\": \"$4.id\", \"name\": \"Nobody\"}"));
        model.replies.add(text("Fine."));
        stream(post("/assistant/voice/ask"), admin, "{\"text\": \"and nobody\", \"conversationId\": \"" + conversation + "\"}");
        assertThat(model.conversations.get(model.conversations.size() - 1)).contains("points at step 4");
        // That request dropped the earlier proposal: asking something else replaces it.
        mockMvc.perform(post("/assistant/voice/confirm").header("Authorization", "Bearer " + admin)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"conversationId\": \"" + conversation + "\"}"))
                .andExpect(status().isConflict());

        // Asked again, then confirmed: all three run, each later one with the id the first one created.
        model.replies.add(toolCall("crm_create_partner", "{\"type\": \"CUSTOMER\", \"name\": \"Atlas Distribution\", "
                + "\"city\": \"Casablanca\", \"stage\": \"QUALIFIED\", \"source\": \"REFERRAL\", \"temperature\": \"HOT\"}"));
        model.replies.add(toolCall("crm_save_customer_card", "{\"partnerId\": \"$1.id\", \"ice\": \"001 234 567 000 089\", "
                + "\"ifNumber\": \"40123456\", \"rc\": \"345678\", \"rcCity\": \"Casablanca\", "
                + "\"addressStreet\": \"12 Rue Ibnou Mounir\", \"addressCity\": \"Casablanca\"}"));
        model.replies.add(toolCall("crm_add_contact", "{\"partnerId\": \"$1.id\", \"name\": \"Karim Alaoui\", \"jobTitle\": \"DAF\"}"));
        model.replies.add(text("I will create Atlas Distribution with its legal card and Karim Alaoui."));
        stream(post("/assistant/voice/ask"), admin, "{\"text\": \"add the company after all\", \"conversationId\": \"" + conversation + "\"}");

        // After the confirmation the model queues one more change: it comes back as a new proposal.
        model.replies.add(toolCall("tasks_create", "{\"title\": \"Send Atlas the price list\"}"));
        model.replies.add(text("Done. Shall I also add a task to send them the price list?"));
        String confirm = stream(post("/assistant/voice/confirm"), admin, "{\"conversationId\": \"" + conversation + "\"}");
        assertThat(json.readTree(dataOf(confirm, "done")).path("changed")).hasSize(3);
        assertThat(partners(org, "Atlas Distribution")).isEqualTo(1);
        String partnerId = jdbc.queryForObject("SELECT id::text FROM partner WHERE organization_id = ? AND name = 'Atlas Distribution'",
                String.class, org);
        assertThat(jdbc.queryForObject("SELECT stage || ' ' || source || ' ' || temperature FROM partner WHERE id = ?::uuid", String.class, partnerId))
                .isEqualTo("QUALIFIED REFERRAL HOT");
        assertThat(jdbc.queryForObject("SELECT ice || ' ' || if_number || ' ' || rc || ' ' || rc_city FROM customer_card WHERE partner_id = ?::uuid",
                String.class, partnerId)).isEqualTo("001234567000089 40123456 345678 Casablanca");
        assertThat(jdbc.queryForObject("SELECT addresses::text FROM customer_card WHERE partner_id = ?::uuid", String.class, partnerId))
                .contains("12 Rue Ibnou Mounir");
        assertThat(jdbc.queryForObject("SELECT name || ' ' || job_title FROM lead_contact WHERE partner_id = ?::uuid", String.class, partnerId))
                .isEqualTo("Karim Alaoui DAF");
        JsonNode followUp = json.readTree(dataOf(confirm, "reply"));
        assertThat(followUp.path("results")).hasSize(3);
        assertThat(followUp.path("proposal").path("steps").get(0).path("tool").asText()).isEqualTo("tasks_create");
        assertThat(tasks(org, "Send Atlas the price list")).isZero();

        model.replies.add(text("Task added."));
        stream(post("/assistant/voice/confirm"), admin, "{\"conversationId\": \"" + conversation + "\"}");
        assertThat(tasks(org, "Send Atlas the price list")).isEqualTo(1);
    }

    @Test
    void aFailedStepStopsTheRest_andTheModelIsToldWhatWasNotDone() throws Exception {
        String admin = readyUser();
        UUID org = orgIdOf(admin);
        model.replies.add(toolCall("crm_update_partner", "{\"partnerId\": \"" + UUID.randomUUID() + "\", \"city\": \"Rabat\"}"));
        model.replies.add(toolCall("tasks_create", "{\"title\": \"Visit in Rabat\"}"));
        model.replies.add(text("I will move the contact to Rabat and add a visit."));
        String ask = stream(post("/assistant/voice/ask"), admin, "{\"text\": \"he moved to Rabat, plan a visit\"}");
        String conversation = json.readTree(dataOf(ask, "reply")).path("conversationId").asText();

        model.replies.add(text("The contact could not be found, so nothing was changed."));
        String confirm = stream(post("/assistant/voice/confirm"), admin, "{\"conversationId\": \"" + conversation + "\"}");
        assertThat(json.readTree(dataOf(confirm, "done")).path("changed")).isEmpty();
        JsonNode results = json.readTree(dataOf(confirm, "reply")).path("results");
        assertThat(results.get(0).path("ok").asBoolean()).isFalse();
        assertThat(results.get(1).path("message").asText()).isEqualTo("Not run");
        assertThat(tasks(org, "Visit in Rabat")).isZero();
        assertThat(model.conversations.get(model.conversations.size() - 1)).contains("crm_update_partner: FAILED").contains("tasks_create: NOT RUN");
    }

    @Test
    void worksTheScreenStepByStep_keepingOnlyTheLatestScreen() throws Exception {
        String admin = readyUser();
        model.replies.add(toolCall("screen_act", "{\"actions\": [{\"do\": \"fill\", \"id\": \"f1\", \"value\": \"Hickory, North Carolina 123\"}]}"));
        model.replies.add(text("Billing address filled: check it and press Save draft."));

        MvcResult result = mockMvc.perform(post("/assistant/voice/ask").header("Authorization", "Bearer " + admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\": \"billing address Hickory North Carolina 123\", \"screen\": \"Screen: dialog \\\"Invoice\\\"\\nf1 text \\\"Billing address\\\" = \\\"\\\"\"}"))
                .andExpect(request().asyncStarted()).andReturn();
        String step = waitFor(result, "event:screen");
        JsonNode screen = json.readTree(dataOf(step, "screen"));
        assertThat(screen.path("tool").asText()).isEqualTo("screen_act");
        assertThat(screen.path("arguments").asText()).contains("Hickory");
        String conversation = json.readTree(dataOf(step, "start")).path("conversationId").asText();

        // The browser did it and sends the new screen back; the model reads it on its next step.
        mockMvc.perform(post("/assistant/voice/screen-result").header("Authorization", "Bearer " + admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(java.util.Map.of("conversationId", conversation,
                                "callId", screen.path("callId").asText(),
                                "result", "{\"done\": [\"fill f1\"], \"screen\": \"f1 text Billing address = Hickory\"}"))))
                .andExpect(status().isOk());
        String done = waitFor(result, "event:done");
        assertThat(done).contains("check it and press Save draft");
        assertThat(model.toolsOffered.get(0)).contains("screen_act", "app_command", "open_page");
        assertThat(model.conversations.get(0)).contains("<screen>").contains("Billing address");
        // The first screen was replaced by a note once the new one came back.
        assertThat(model.conversations.get(1)).contains("fill f1").contains("Hickory").contains("An earlier screen")
                .doesNotContain("Screen: dialog");
    }

    @Test
    void theRequestSaysHowItCameAndWhichRecordIsOpen() throws Exception {
        String admin = readyUser();
        String id = UUID.randomUUID().toString();
        model.replies.add(text("Atlas owes 1 000,00 MAD."));
        String ask = stream(post("/assistant/voice/ask"), admin, """
                {"text": "how much does he owe?", "via": "spoken",
                 "context": {"route": "/partners/lead/%s", "recordType": "PARTNER", "recordId": "%s", "recordTitle": "Atlas Distribution"}}
                """.formatted(id, id));
        String seen = model.conversations.get(0);
        assertThat(seen).contains("[Spoken]").contains("Today is").contains("Record open: PARTNER " + id + " (Atlas Distribution)");
        String conversation = json.readTree(dataOf(ask, "reply")).path("conversationId").asText();

        model.replies.add(text("- 1 invoice\n- due 2027-01-10"));
        String typed = stream(post("/assistant/voice/ask"), admin,
                "{\"text\": \"details?\", \"via\": \"typed\", \"conversationId\": \"" + conversation + "\"}");
        assertThat(model.conversations.get(1)).contains("[Typed]");
        // A typed answer keeps its lines.
        assertThat(json.readTree(dataOf(typed, "reply")).path("text").asText()).isEqualTo("- 1 invoice\n- due 2027-01-10");
    }

    @Test
    void aConversationAndItsPendingChangeSurviveARestart() throws Exception {
        String admin = readyUser();
        UUID org = orgIdOf(admin);
        model.replies.add(toolCall("tasks_create", "{\"title\": \"Renew the Atlas contract\"}"));
        model.replies.add(text("I will add the task Renew the Atlas contract."));
        String ask = stream(post("/assistant/voice/ask"), admin, "{\"text\": \"remind me to renew Atlas\"}");
        String conversation = json.readTree(dataOf(ask, "reply")).path("conversationId").asText();

        service.forgetCached();
        model.replies.add(text("Done."));
        stream(post("/assistant/voice/confirm"), admin, "{\"conversationId\": \"" + conversation + "\"}");
        assertThat(tasks(org, "Renew the Atlas contract")).isEqualTo(1);

        service.forgetCached();
        model.replies.add(text("You asked me to add a task to renew the Atlas contract."));
        stream(post("/assistant/voice/ask"), admin, "{\"text\": \"what did I ask?\", \"conversationId\": \"" + conversation + "\"}");
        assertThat(model.conversations.get(model.conversations.size() - 1)).contains("remind me to renew Atlas").contains("tasks_create: done");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM voice_assistant_conversation WHERE id = ?::uuid", Integer.class, conversation))
                .isEqualTo(1);
    }

    @Test
    void aLongConversationDropsItsOldestExchanges() throws Exception {
        String admin = readyUser();
        int cap = props.getMaxHistoryChars();
        props.setMaxHistoryChars(1);
        try {
            model.replies.add(text("First answer."));
            String ask = stream(post("/assistant/voice/ask"), admin, "{\"text\": \"first question\"}");
            String conversation = json.readTree(dataOf(ask, "reply")).path("conversationId").asText();
            model.replies.add(text("Second answer."));
            stream(post("/assistant/voice/ask"), admin, "{\"text\": \"second question\", \"conversationId\": \"" + conversation + "\"}");
            assertThat(model.conversations.get(1)).doesNotContain("first question").contains("were dropped").contains("second question");
        } finally {
            props.setMaxHistoryChars(cap);
        }
    }

    @Test
    void outOfStepsTheModelSaysWhereThingsStand() throws Exception {
        String admin = readyUser();
        int steps = props.getMaxSteps();
        props.setMaxSteps(2);
        try {
            model.replies.add(toolCall("tasks_list", "{}"));
            model.replies.add(toolCall("campaigns_list", "{}"));
            model.replies.add(text("I read your tasks but did not finish: ask me to continue."));
            String ask = stream(post("/assistant/voice/ask"), admin, "{\"text\": \"review all my tasks and campaigns\"}");
            assertThat(json.readTree(dataOf(ask, "reply")).path("text").asText()).contains("ask me to continue");
            // The assistant reads with the person's own role: an admin may read campaigns.
            assertThat(model.conversations.get(2)).contains("used all the steps").doesNotContain("does not allow");
        } finally {
            props.setMaxSteps(steps);
        }
    }

    @Test
    void anotherUserCannotContinueSomeonesConversation() throws Exception {
        String admin = readyUser();
        model.replies.add(text("You have no unpaid bills."));
        String ask = stream(post("/assistant/voice/ask"), admin, "{\"text\": \"unpaid bills?\"}");
        String conversation = json.readTree(dataOf(ask, "reply")).path("conversationId").asText();

        String other = tokenForNewUser(orgIdOf(admin), UserRole.ADMIN);
        settings(admin, "{\"userIds\": [\"" + userIdOf(admin) + "\", \"" + userIdOf(other) + "\"]}");
        mockMvc.perform(post("/assistant/voice/confirm").header("Authorization", "Bearer " + other)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"conversationId\": \"" + conversation + "\"}"))
                .andExpect(status().isNotFound());
        // Nor, after a restart, read it from the database.
        service.forgetCached();
        model.replies.add(text("Hello."));
        stream(post("/assistant/voice/ask"), other, "{\"text\": \"hi\", \"conversationId\": \"" + conversation + "\"}");
        assertThat(model.conversations.get(model.conversations.size() - 1)).doesNotContain("unpaid bills");
    }

    @Test
    void stopsWhenTheMonthlyBudgetIsUsedUp() throws Exception {
        String admin = readyUser();
        settings(admin, "{\"monthlyBudgetUsd\": 0}");
        assertThat(access(admin)).isEqualTo("BUDGET_REACHED");
        mockMvc.perform(post("/assistant/voice/ask").header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON).content("{\"text\": \"hello\"}")).andExpect(status().isPaymentRequired());
    }

    @Test
    void attachedFilesAreReadAndAStatementIsImportedThenMatchedAfterConfirm() throws Exception {
        String admin = readyUser();
        String customer = json.readTree(rest(post("/partners"), admin, "{\"type\": \"CUSTOMER\", \"name\": \"Atlas Distribution\"}")).path("id").asText();
        String invoice = json.readTree(rest(post("/invoices"), admin, """
                {"type": "CUSTOMER", "partnerId": "%s", "status": "SENT", "dueDate": "%s",
                 "lines": [{"description": "Prestation", "qty": 1, "unitPrice": 1000, "vatRate": 0}]}
                """.formatted(customer, java.time.LocalDate.now().plusDays(10)))).path("id").asText();
        String account = json.readTree(rest(post("/bank/accounts"), admin,
                "{\"name\": \"Attijari principal\", \"accountNumber\": \"007 780 0001234567890123 45\"}")).path("id").asText();

        // Files are stored for the organization; other kinds are refused.
        String statement = attach(admin, "releve-octobre.csv", "text/csv", statementCsv(), 200);
        String order = attach(admin, "BC-118.pdf", "application/pdf", orderPdf(), 200);
        attach(admin, "script.exe", "application/octet-stream", new byte[]{'M', 'Z', 1, 2, 3}, 415);

        // A PDF's text goes to the model with the request, fenced as the document's content.
        model.replies.add(text("This is order BC-118 for annual maintenance."));
        stream(post("/assistant/voice/ask"), admin, "{\"text\": \"what is this?\", \"lang\": \"en\", \"fileIds\": [\"" + order + "\"]}");
        assertThat(model.conversations.get(model.conversations.size() - 1))
                .contains("BC-118.pdf").contains(order).contains("Bon de commande BC-118").contains("Maintenance annuelle");

        // A file of another organization is unknown, before anything starts.
        String other = readyUser();
        mockMvc.perform(post("/assistant/voice/ask").header("Authorization", "Bearer " + other).contentType(MediaType.APPLICATION_JSON)
                .content("{\"text\": \"read it\", \"fileIds\": [\"" + statement + "\"]}")).andExpect(status().isNotFound());

        // The statement is read, and its import queued into the account.
        model.replies.add(toolCall("bank_read_statement", "{\"fileId\": \"" + statement + "\"}"));
        model.replies.add(toolCall("bank_import_statement", "{\"fileId\": \"" + statement + "\", \"accountId\": \"" + account + "\"}"));
        model.replies.add(text("Statement for Attijari principal, 2 lines: I will import it."));
        String ask = stream(post("/assistant/voice/ask"), admin, "{\"text\": \"\", \"lang\": \"en\", \"fileIds\": [\"" + statement + "\"]}");
        String conversation = json.readTree(dataOf(ask, "reply")).path("conversationId").asText();
        assertThat(model.conversations.get(model.conversations.size() - 1)).contains(account).contains("VIR RECU ATLAS");
        assertThat(lines(account)).isZero();

        // Confirmed: imported; the transfer does not name the invoice, so it is still unmatched.
        model.replies.add(text("Imported 2 lines."));
        String confirm = stream(post("/assistant/voice/confirm"), admin, "{\"conversationId\": \"" + conversation + "\"}");
        assertThat(json.readTree(dataOf(confirm, "done")).path("changed").get(0).asText()).isEqualTo("bank_import_statement");
        assertThat(lines(account)).isEqualTo(2);
        String importId = jdbc.queryForObject("SELECT id::text FROM bank_import WHERE bank_account_id = ?::uuid", String.class, account);
        String transfer = jdbc.queryForObject("SELECT id::text FROM bank_transaction WHERE bank_account_id = ?::uuid AND description LIKE 'VIR RECU%'",
                String.class, account);

        // Asked to match the rest: the unmatched lines come with their best candidate, the invoice.
        model.replies.add(toolCall("bank_unmatched_lines", "{\"importId\": \"" + importId + "\"}"));
        model.replies.add(toolCall("bank_match_lines", "{\"matches\": [{\"transactionId\": \"" + transfer + "\", \"kind\": \"INVOICE\", \"id\": \"" + invoice + "\"}]}"));
        model.replies.add(text("The transfer pays the invoice: I will match it."));
        stream(post("/assistant/voice/ask"), admin, "{\"text\": \"match the rest\", \"lang\": \"en\", \"conversationId\": \"" + conversation + "\"}");
        String seen = model.conversations.get(model.conversations.size() - 1);
        assertThat(seen).contains(transfer).contains(invoice);

        model.replies.add(text("Matched."));
        stream(post("/assistant/voice/confirm"), admin, "{\"conversationId\": \"" + conversation + "\"}");
        assertThat(jdbc.queryForObject("SELECT status FROM bank_transaction WHERE id = ?::uuid", String.class, transfer)).isEqualTo("MATCHED");
        assertThat(jdbc.queryForObject("SELECT status FROM invoice WHERE id = ?::uuid", String.class, invoice)).isEqualTo("PAID");
    }

    @Test
    void aPictureIsTranscribedOnce_countedInTheBudget_andNotWhenTheBudgetIsUsedUp() throws Exception {
        String admin = readyUser();
        UUID org = orgIdOf(admin);

        // Without Claude set up, the model is told it cannot see the picture.
        String card = attach(admin, "carte-karim.png", "image/png", png(Color.WHITE), 200);
        model.replies.add(text("I cannot read that picture here."));
        stream(post("/assistant/voice/ask"), admin, "{\"text\": \"add this person\", \"fileIds\": [\"" + card + "\"]}");
        assertThat(model.conversations.get(0)).contains("reading pictures and scans is not set up");

        // With Claude: transcribed once, the text goes to the model, the cost counts against the budget.
        transcribes("Atlas Distribution\nKarim Alaoui - DAF\nkarim@atlas.example\nICE : 001234567000089");
        model.replies.add(text("This is Karim Alaoui's business card."));
        stream(post("/assistant/voice/ask"), admin, "{\"text\": \"add this person\", \"fileIds\": [\"" + card + "\"]}");
        assertThat(model.conversations.get(1)).contains("Transcribed from the picture").contains("Karim Alaoui - DAF").contains("001234567000089");
        model.replies.add(text("Same card."));
        stream(post("/assistant/voice/ask"), admin, "{\"text\": \"again\", \"fileIds\": [\"" + card + "\"]}");
        assertThat(model.conversations.get(2)).contains("Karim Alaoui - DAF");
        verify(claude, times(1)).create(any());
        // 3000 tokens in at 4 USD and 500 out at 20 USD per million.
        assertThat(jdbc.queryForObject("SELECT cost_usd FROM voice_assistant_usage WHERE organization_id = ? AND kind = 'read'",
                BigDecimal.class, org)).isEqualByComparingTo("0.022");

        // The budget used up: another picture is not sent to Claude, even through an outside agent's token.
        String other = attach(admin, "carte-2.png", "image/png", png(Color.BLACK), 200);
        settings(admin, "{\"monthlyBudgetUsd\": 0.01}");
        String agent = JsonPath.read(mockMvc.perform(post("/api-tokens").header("Authorization", "Bearer " + admin)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\": \"agent\", \"scopes\": [\"files:read\"]}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString(), "$.token");
        String read = mockMvc.perform(post("/mcp").contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM)
                        .header("Authorization", "Bearer " + agent)
                        .content("{\"jsonrpc\": \"2.0\", \"id\": 1, \"method\": \"tools/call\", \"params\": "
                                + "{\"name\": \"files_read\", \"arguments\": {\"fileId\": \"" + other + "\"}}}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(read).contains("budget is used up");
        verify(claude, times(1)).create(any());
    }

    // ── helpers ──

    /** Claude answers every transcription with this text. */
    private void transcribes(String text) {
        TextBlock block = mock(TextBlock.class);
        when(block.text()).thenReturn(text);
        ContentBlock content = mock(ContentBlock.class);
        when(content.text()).thenReturn(Optional.of(block));
        Usage usage = mock(Usage.class);
        when(usage.inputTokens()).thenReturn(3000L);
        when(usage.outputTokens()).thenReturn(500L);
        Message message = mock(Message.class);
        when(message.content()).thenReturn(List.of(content));
        when(message.stopReason()).thenReturn(Optional.of(StopReason.END_TURN));
        when(message.usage()).thenReturn(usage);
        when(claude.configured()).thenReturn(true);
        when(claude.create(any())).thenReturn(message);
    }

    /** A picture big enough to be taken for a document (tiny ones are logos and are refused). */
    private static byte[] png(Color color) throws Exception {
        BufferedImage image = new BufferedImage(240, 160, BufferedImage.TYPE_INT_RGB);
        java.util.Random noise = new java.util.Random(color.getRGB());
        for (int x = 0; x < 240; x++) for (int y = 0; y < 160; y++) image.setRGB(x, y, noise.nextInt() ^ color.getRGB());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "png", out);
        return out.toByteArray();
    }

    /** An Attijariwafa-style export whose transfer does not name the invoice: left for the assistant to match. */
    private static byte[] statementCsv() {
        return """
                ATTIJARIWAFA BANK
                Relevé de compte;;;;;
                RIB : 007 780 0001234567890123 45;;;;;
                Date opération;Date valeur;Libellé;Débit;Crédit;Solde
                ;;SOLDE INITIAL;;;10 000,00
                02/10/2026;02/10/2026;VIR RECU ATLAS DISTRIBUTION;;1 000,00;11 000,00
                05/10/2026;05/10/2026;PRLV CNSS SEPTEMBRE;300,00;;10 700,00
                ;;SOLDE FINAL;;;10 700,00
                """.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
    }

    private static byte[] orderPdf() throws Exception {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        com.lowagie.text.Document doc = new com.lowagie.text.Document();
        com.lowagie.text.pdf.PdfWriter.getInstance(doc, out);
        doc.open();
        doc.add(new com.lowagie.text.Paragraph("Bon de commande BC-118"));
        doc.add(new com.lowagie.text.Paragraph("Maintenance annuelle 12000 MAD HT"));
        doc.close();
        return out.toByteArray();
    }

    private String attach(String token, String name, String type, byte[] content, int expected) throws Exception {
        String body = mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart("/assistant/voice/files")
                        .file(new org.springframework.mock.web.MockMultipartFile("file", name, type, content))
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().is(expected)).andReturn().getResponse().getContentAsString();
        return expected == 200 ? json.readTree(body).path("fileId").asText() : null;
    }

    private String rest(org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder req, String token, String body) throws Exception {
        return mockMvc.perform(req.header("Authorization", "Bearer " + token).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().is2xxSuccessful()).andReturn().getResponse().getContentAsString();
    }

    private int lines(String account) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM bank_transaction WHERE bank_account_id = ?::uuid", Integer.class, account);
        return n == null ? 0 : n;
    }

    private String readyUser() throws Exception {
        String admin = signUpAndLogin();
        settings(admin, "{\"enabled\": true, \"monthlyBudgetUsd\": 30, \"userIds\": [\"" + userIdOf(admin) + "\"]}");
        return admin;
    }

    private void settings(String token, String body) throws Exception {
        mockMvc.perform(put("/assistant/voice/settings").header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isOk());
    }

    private String access(String token) throws Exception {
        String body = mockMvc.perform(get("/assistant/voice/status").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return json.readTree(body).path("access").asText();
    }

    /** Sends a streaming request and waits until it ends. */
    private String stream(org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder req, String token, String body) throws Exception {
        MvcResult result = mockMvc.perform(req.header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(request().asyncStarted()).andReturn();
        for (int i = 0; i < 200; i++) {
            String content = result.getResponse().getContentAsString();
            if (content.contains("event:done") || content.contains("event:error")) {
                assertThat(content).as("the request failed").doesNotContain("event:error");
                return content;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("The stream did not end: " + result.getResponse().getContentAsString());
    }

    private static String waitFor(MvcResult result, String marker) throws Exception {
        for (int i = 0; i < 200; i++) {
            String content = result.getResponse().getContentAsString();
            if (content.contains(marker) || content.contains("event:error")) return content;
            Thread.sleep(50);
        }
        throw new AssertionError("No " + marker + " in: " + result.getResponse().getContentAsString());
    }

    private static String dataOf(String stream, String event) {
        for (String block : stream.split("\n\n")) {
            if (block.contains("event:" + event)) {
                for (String line : block.split("\n")) {
                    if (line.startsWith("data:")) return line.substring(5);
                }
            }
        }
        throw new AssertionError("No " + event + " event in: " + stream);
    }

    private int tasks(UUID org, String title) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM task WHERE organization_id = ? AND title = ?", Integer.class, org, title);
        return n == null ? 0 : n;
    }

    private int partners(UUID org, String name) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM partner WHERE organization_id = ? AND name = ? AND deleted_at IS NULL",
                Integer.class, org, name);
        return n == null ? 0 : n;
    }

    private JsonNode text(String content) {
        ObjectNode message = json.createObjectNode().put("role", "assistant").put("content", content);
        return completion(message);
    }

    private JsonNode toolCall(String name, String arguments) {
        ObjectNode message = json.createObjectNode().put("role", "assistant");
        message.putNull("content");
        message.put("reasoning_content", "thinking");
        ObjectNode call = message.putArray("tool_calls").addObject();
        call.put("id", "call_" + UUID.randomUUID());
        call.put("type", "function");
        call.putObject("function").put("name", name).put("arguments", arguments);
        return completion(message);
    }

    private JsonNode completion(ObjectNode message) {
        ObjectNode c = json.createObjectNode();
        c.putArray("choices").addObject().set("message", message);
        c.putObject("usage").put("prompt_tokens", 1200).put("completion_tokens", 80)
                .put("prompt_cache_hit_tokens", 1000).put("prompt_cache_miss_tokens", 200);
        return c;
    }
}
