package com.bento.crm.assistant.voice;

import com.bento.crm.common.model.UserRole;
import com.bento.crm.support.IntegrationTestBase;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MvcResult;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The voice assistant end to end, with a scripted model: who may use it, the two-step change
 * (read-only ask, one-time confirm with only the proposed tools), the budget, and the usage log.
 */
@Import(VoiceAssistantTest.ScriptedModelConfig.class)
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
    private JdbcTemplate jdbc;
    private final ObjectMapper json = new ObjectMapper();

    @BeforeEach
    void clearScript() {
        model.replies.clear();
        model.toolsOffered.clear();
        model.conversations.clear();
    }

    @Test
    void offUntilAnAdminSwitchesItOnForTheUser() throws Exception {
        String admin = signUpAndLogin();
        assertThat(access(admin)).isEqualTo("OFF");
        settings(admin, "{\"enabled\": true, \"monthlyBudgetUsd\": 30, \"userIds\": []}");
        assertThat(access(admin)).isEqualTo("NOT_ALLOWED");
        settings(admin, "{\"userIds\": [\"" + userIdOf(admin) + "\"]}");
        assertThat(access(admin)).isEqualTo("READY");

        String sales = tokenForNewUser(orgIdOf(admin), UserRole.SALESPERSON);
        assertThat(access(sales)).isEqualTo("NOT_ALLOWED");
        mockMvc.perform(put("/assistant/voice/settings").header("Authorization", "Bearer " + sales)
                .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\": false}")).andExpect(status().isForbidden());
        mockMvc.perform(post("/assistant/voice/ask").header("Authorization", "Bearer " + sales)
                .contentType(MediaType.APPLICATION_JSON).content("{\"text\": \"hello\"}")).andExpect(status().isForbidden());
    }

    @Test
    void aChangeIsProposedReadOnly_thenMadeOnceAfterConfirm() throws Exception {
        String admin = readyUser();
        UUID org = orgIdOf(admin);

        // Asked: the model first tries to write directly (refused: no write tools yet), then proposes.
        model.replies.add(toolCall("tasks_create", "{\"title\": \"Call Atlas\"}"));
        model.replies.add(text("Create the task Call Atlas. <proposal>{\"summary\": \"Create task Call Atlas\", \"tools\": [\"tasks_create\"]}</proposal>"));
        String ask = stream(post("/assistant/voice/ask"), admin, "{\"text\": \"remind me to call Atlas\", \"lang\": \"en\"}");
        assertThat(ask).contains("event:reply").contains("Create task Call Atlas").contains("event:done");
        assertThat(model.toolsOffered.get(0)).contains("tasks_list").doesNotContain("tasks_create");
        assertThat(tasks(org, "Call Atlas")).isZero();
        String conversation = json.readTree(dataOf(ask, "reply")).path("conversationId").asText();

        // Confirmed: the write tool is offered, the task is created, and the change is reported.
        model.replies.add(toolCall("tasks_create", "{\"title\": \"Call Atlas\", \"priority\": \"MEDIUM\"}"));
        model.replies.add(text("Done: task Call Atlas created."));
        String confirm = stream(post("/assistant/voice/confirm"), admin, "{\"conversationId\": \"" + conversation + "\"}");
        assertThat(model.toolsOffered.get(2)).contains("tasks_create").doesNotContain("invoices_create_customer_invoice");
        assertThat(json.readTree(dataOf(confirm, "done")).path("changed").get(0).asText()).isEqualTo("tasks_create");
        assertThat(tasks(org, "Call Atlas")).isEqualTo(1);

        // The same proposal cannot be confirmed twice.
        mockMvc.perform(post("/assistant/voice/confirm").header("Authorization", "Bearer " + admin)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"conversationId\": \"" + conversation + "\"}"))
                .andExpect(status().isConflict());

        // Every model call was logged with its tokens and cost.
        Integer calls = jdbc.queryForObject("SELECT COUNT(*) FROM voice_assistant_usage WHERE organization_id = ?", Integer.class, org);
        assertThat(calls).isEqualTo(4);
    }

    @Test
    void worksTheScreenStepByStep_withTheBrowserAnsweringEachStep() throws Exception {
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
        assertThat(model.conversations.get(0)).contains("Billing address");
        assertThat(model.conversations.get(1)).contains("fill f1");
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
    }

    @Test
    void stopsWhenTheMonthlyBudgetIsUsedUp() throws Exception {
        String admin = readyUser();
        settings(admin, "{\"monthlyBudgetUsd\": 0}");
        assertThat(access(admin)).isEqualTo("BUDGET_REACHED");
        mockMvc.perform(post("/assistant/voice/ask").header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON).content("{\"text\": \"hello\"}")).andExpect(status().isPaymentRequired());
    }

    // ── helpers ──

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

    @Test
    void attachedFilesAreReadAndAStatementIsImportedThenMatchedAfterConfirm() throws Exception {
        String admin = readyUser();
        UUID org = orgIdOf(admin);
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

        // A file of another organization is unknown.
        String other = readyUser();
        mockMvc.perform(post("/assistant/voice/ask").header("Authorization", "Bearer " + other).contentType(MediaType.APPLICATION_JSON)
                .content("{\"text\": \"read it\", \"fileIds\": [\"" + statement + "\"]}")).andExpect(status().isNotFound());

        // The statement is read without importing, then the import is proposed.
        model.replies.add(toolCall("bank_read_statement", "{\"fileId\": \"" + statement + "\"}"));
        model.replies.add(text("Statement for Attijari principal, 2 lines. <proposal>{\"summary\": \"Import the statement into Attijari principal\", \"tools\": [\"bank_import_statement\"]}</proposal>"));
        String ask = stream(post("/assistant/voice/ask"), admin, "{\"text\": \"\", \"lang\": \"en\", \"fileIds\": [\"" + statement + "\"]}");
        String conversation = json.readTree(dataOf(ask, "reply")).path("conversationId").asText();
        assertThat(model.toolsOffered.get(model.toolsOffered.size() - 1)).contains("bank_read_statement").doesNotContain("bank_import_statement");
        assertThat(model.conversations.get(model.conversations.size() - 1)).contains(account).contains("VIR RECU ATLAS");
        assertThat(lines(account)).isZero();

        // Confirmed: imported; the transfer does not name the invoice, so it is still unmatched.
        model.replies.add(toolCall("bank_import_statement", "{\"fileId\": \"" + statement + "\", \"accountId\": \"" + account + "\"}"));
        model.replies.add(text("Imported 2 lines."));
        String confirm = stream(post("/assistant/voice/confirm"), admin, "{\"conversationId\": \"" + conversation + "\"}");
        assertThat(json.readTree(dataOf(confirm, "done")).path("changed").get(0).asText()).isEqualTo("bank_import_statement");
        assertThat(lines(account)).isEqualTo(2);
        String importId = jdbc.queryForObject("SELECT id::text FROM bank_import WHERE bank_account_id = ?::uuid", String.class, account);
        String transfer = jdbc.queryForObject("SELECT id::text FROM bank_transaction WHERE bank_account_id = ?::uuid AND description LIKE 'VIR RECU%'",
                String.class, account);

        // Asked to match the rest: the unmatched lines come with their best candidate, the invoice.
        model.replies.add(toolCall("bank_unmatched_lines", "{\"importId\": \"" + importId + "\"}"));
        model.replies.add(text("The transfer pays the invoice. <proposal>{\"summary\": \"Match the transfer to the invoice\", \"tools\": [\"bank_match_lines\"]}</proposal>"));
        stream(post("/assistant/voice/ask"), admin, "{\"text\": \"match the rest\", \"lang\": \"en\", \"conversationId\": \"" + conversation + "\"}");
        String seen = model.conversations.get(model.conversations.size() - 1);
        assertThat(seen).contains(transfer).contains(invoice);

        model.replies.add(toolCall("bank_match_lines", "{\"matches\": [{\"transactionId\": \"" + transfer + "\", \"kind\": \"INVOICE\", \"id\": \"" + invoice + "\"}]}"));
        model.replies.add(text("Matched."));
        stream(post("/assistant/voice/confirm"), admin, "{\"conversationId\": \"" + conversation + "\"}");
        assertThat(jdbc.queryForObject("SELECT status FROM bank_transaction WHERE id = ?::uuid", String.class, transfer)).isEqualTo("MATCHED");
        assertThat(jdbc.queryForObject("SELECT status FROM invoice WHERE id = ?::uuid", String.class, invoice)).isEqualTo("PAID");
        assertThat(org).isNotNull();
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
