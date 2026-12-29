package com.bento.crm.assistant.voice;

import com.bento.crm.apitoken.model.ApiScope;
import com.bento.crm.apitoken.security.ApiTokenPrincipal;
import com.bento.crm.common.model.Permission;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.regex.Matcher;
import java.util.stream.Collectors;

/**
 * The assistant: a free-form request, typed in the chat box or spoken to the voice bar, answered
 * by the model with the Bento tools, as the signed-in user.
 *
 * <p>A change always takes two steps. While answering, the model reads freely; a write tool it
 * calls does not run: the call is checked and queued, with its exact arguments. The reply shows
 * the queued calls, and only when the person confirms (once, within 15 minutes) does Bento run
 * them, in order, exactly as shown. The model is then told what each returned and says what was
 * done; if more is needed it queues again, for a new confirmation. Tools are called as the
 * signed-in user, so their role limits everything, as in the app.
 *
 * <p>Progress and the reply stream back as server-sent events: {@code start}, {@code progress},
 * {@code screen}, {@code reply}, {@code done}, {@code error}. Conversations are kept in the
 * database, so a restart does not lose them, and forgotten after they sit idle; each costed model
 * call is logged against the organization's monthly budget.
 */
@Slf4j
@Service
public class VoiceAssistantService {

    static final Duration PROPOSAL_TTL = Duration.ofMinutes(15);
    /** A request longer than this is refused: a pasted email or a long brief fits, a whole file does not. */
    static final int MAX_REQUEST_CHARS = 8_000;
    private static final Set<String> ALL_SCOPES = Arrays.stream(ApiScope.values()).map(ApiScope::value).collect(Collectors.toUnmodifiableSet());
    /** Every tool is offered at every step, in the same order, so the model's cache of them stays warm. */
    private static final Set<String> OFFERED;
    static {
        Set<String> all = new LinkedHashSet<>(VoiceTools.READ);
        all.addAll(VoiceTools.WRITE);
        OFFERED = java.util.Collections.unmodifiableSet(all);
    }

    private final VoiceModel model;
    private final VoiceTools tools;
    private final VoiceAssistantStore store;
    private final VoiceAssistantProperties props;
    private final ObjectMapper json;
    private final ExecutorService runs = Executors.newVirtualThreadPerTaskExecutor();
    private final ScheduledExecutorService heartbeat = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "voice-assistant-heartbeat");
        t.setDaemon(true);
        return t;
    });
    private final Map<UUID, Conversation> conversations = new ConcurrentHashMap<>();
    private final Set<UUID> busyUsers = ConcurrentHashMap.newKeySet();

    private final AssistantFiles files;

    VoiceAssistantService(VoiceModel model, VoiceTools tools, VoiceAssistantStore store,
                          VoiceAssistantProperties props, ObjectMapper json) {
        this(model, tools, store, props, json, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public VoiceAssistantService(VoiceModel model, VoiceTools tools, VoiceAssistantStore store,
                                 VoiceAssistantProperties props, ObjectMapper json, AssistantFiles files) {
        this.files = files;
        this.model = model;
        this.tools = tools;
        this.store = store;
        this.props = props;
        this.json = json;
    }

    @jakarta.annotation.PreDestroy
    void stop() {
        heartbeat.shutdownNow();
    }

    /** Who is asking: taken from the signed-in request before work moves to another thread. */
    public record Caller(UUID organizationId, UUID userId, Set<String> authorities) {
    }

    /**
     * @param via "typed" (the chat box) or "spoken" (the voice bar): decides how long the answer may be
     */
    public record AskRequest(String text, String lang, VoicePrompts.Context context, String conversationId,
                             List<Map<String, Object>> pages, List<String> commands, String screen, List<String> fileIds,
                             String via) {
    }

    /** A file attached in the chat box, stored for this organization. */
    public AssistantFiles.Uploaded upload(Caller caller, org.springframework.web.multipart.MultipartFile file) throws java.io.IOException {
        requireAccess(caller);
        return files.upload(caller.organizationId(), file);
    }

    /** How long the browser has to carry out a screen step and send the new screen back. */
    static final Duration SCREEN_WAIT = Duration.ofSeconds(40);

    static final class Conversation {
        final UUID id;
        final UUID organizationId;
        final UUID userId;
        final ArrayNode messages;
        final Set<String> pageIds = ConcurrentHashMap.newKeySet();
        volatile boolean commandsSent;
        volatile boolean pagesSent;
        volatile VoiceReply.Proposal proposal;
        volatile Instant proposedAt;
        volatile Instant lastUsed = Instant.now();
        volatile boolean cancelled;
        /** Screen steps sent to the browser and not yet answered, by call id. */
        final Map<String, CompletableFuture<String>> screenCalls = new ConcurrentHashMap<>();

        Conversation(UUID id, UUID organizationId, UUID userId, ArrayNode messages) {
            this.id = id;
            this.organizationId = organizationId;
            this.userId = userId;
            this.messages = messages;
        }
    }

    // ── Access ──

    public enum Access { READY, NOT_SET_UP, OFF, NOT_ALLOWED, BUDGET_REACHED }

    public Access access(Caller caller) {
        return model.configured() ? permission(caller) : Access.NOT_SET_UP;
    }

    /**
     * What the organization's settings allow this person, whichever AI provider the request needs. An admin
     * needs no place on the list: they are the ones who fill it, and "ask an admin" is no answer to them.
     */
    Access permission(Caller caller) {
        VoiceAssistantStore.Settings settings = store.settings(caller.organizationId());
        if (!settings.enabled()) return Access.OFF;
        boolean admin = caller.authorities().contains(Permission.ADMIN_ACCESS.getAuthority());
        if (!admin && !settings.userIds().contains(caller.userId())) return Access.NOT_ALLOWED;
        if (store.spentThisMonth(caller.organizationId()).compareTo(settings.monthlyBudgetUsd()) >= 0) return Access.BUDGET_REACHED;
        return Access.READY;
    }

    private void requireAccess(Caller caller) {
        require(access(caller));
    }

    static void require(Access access) {
        switch (access) {
            case READY -> { }
            case NOT_SET_UP -> throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "The voice assistant is not set up on this server");
            case OFF -> throw new ResponseStatusException(HttpStatus.FORBIDDEN, "The voice assistant is switched off for this organization");
            case NOT_ALLOWED -> throw new ResponseStatusException(HttpStatus.FORBIDDEN, "You do not have access to the voice assistant: ask an admin");
            case BUDGET_REACHED -> throw new ResponseStatusException(HttpStatus.PAYMENT_REQUIRED, "This month's voice assistant budget is used up");
        }
    }

    // ── Requests ──

    public SseEmitter ask(Caller caller, AskRequest request) {
        String said = request.text() == null ? "" : request.text().trim();
        boolean attached = request.fileIds() != null && !request.fileIds().isEmpty();
        if ((said.isEmpty() && !attached) || said.length() > MAX_REQUEST_CHARS) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Say something (at most " + MAX_REQUEST_CHARS + " characters)");
        }
        requireAccess(caller);
        if (attached) files.check(caller.organizationId(), request.fileIds());
        String text = said.isEmpty() ? "(The person attached files without a message: say what they hold and what you can do with them.)" : said;
        Conversation existing = conversation(caller, request.conversationId());
        if (existing == null) {
            ArrayNode messages = json.createArrayNode();
            messages.add(message("system", VoicePrompts.system(request.lang())));
            existing = new Conversation(UUID.randomUUID(), caller.organizationId(), caller.userId(), messages);
            conversations.put(existing.id, existing);
        }
        Conversation c = existing;
        boolean typed = !"spoken".equalsIgnoreCase(request.via());
        return start(caller, c, emitter -> {
            // Asking something else drops a change that was waiting: it is never run later by surprise.
            c.proposal = null;
            String attachments = "";
            if (attached) {
                // A picture or a scan is transcribed here, which takes a moment: the person sees why they wait.
                send(emitter, "progress", Map.of("tool", "files_read", "label", "Reading the attached files"));
                attachments = files.describe(caller.organizationId(), caller.userId(), request.fileIds());
            }
            trim(c);
            List<VoicePrompts.Page> pages = VoicePrompts.pages(request.pages());
            pages.forEach(p -> c.pageIds.add(p.id()));
            // The page and command lists are long: the model gets them once per conversation and keeps them.
            List<String> commands = c.commandsSent ? List.of() : VoicePrompts.commands(request.commands());
            String asked = VoicePrompts.request(text, typed, request.context(), c.pagesSent ? List.of() : pages, commands, request.screen());
            Turn turn = turn(caller, c, attachments.isEmpty() ? asked : asked + "\n" + attachments, "ask", emitter);
            if (!commands.isEmpty()) c.commandsSent = true;
            if (!pages.isEmpty()) c.pagesSent = true;
            reply(emitter, c, turn, List.of());
            return Map.of("changed", List.of());
        });
    }

    public SseEmitter confirm(Caller caller, String conversationId) {
        requireAccess(caller);
        Conversation conv = conversation(caller, conversationId);
        if (conv == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Nothing to confirm: ask again");
        }
        VoiceReply.Proposal proposal = conv.proposal;
        // A proposal is confirmed at most once, and not long after it was made.
        conv.proposal = null;
        if (proposal == null || conv.proposedAt == null || conv.proposedAt.plus(PROPOSAL_TTL).isBefore(Instant.now())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "That proposal has expired or was already used: ask again");
        }
        return start(caller, conv, emitter -> {
            Applied applied = apply(caller, conv, proposal, emitter);
            Turn turn;
            try {
                turn = turn(caller, conv, VoicePrompts.confirmed(applied.told(), applied.allDone()), "confirm", emitter);
            } catch (VoiceModel.VoiceModelException | Cancelled e) {
                // The changes are made whatever happens to the summary: the person is told so, not shown an error.
                log.warn("Voice assistant could not summarize a confirmed change: {}", e.getMessage());
                turn = new Turn(applied.allDone() ? "Done." : "Not everything could be done: see the steps below.", List.of());
                repair(conv);
                conv.messages.add(message("assistant", turn.text()));
            }
            reply(emitter, conv, turn, applied.results());
            return Map.of("changed", applied.changed());
        });
    }

    /** Sends the model's answer, with the change it queued (if any) as the proposal to confirm. */
    private void reply(SseEmitter emitter, Conversation conv, Turn turn, List<Map<String, Object>> results) {
        VoiceReply reply = VoiceReply.parse(turn.text(), conv.pageIds);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("conversationId", conv.id.toString());
        if (turn.queued().isEmpty()) {
            out.put("text", reply.text());
            out.put("proposal", null);
            out.put("open", reply.open());
            out.put("run", reply.run());
        } else {
            String summary = reply.text().isBlank() ? "Confirm to make these changes." : reply.text();
            VoiceReply.Proposal proposal = new VoiceReply.Proposal(summary, List.copyOf(turn.queued()));
            conv.proposal = proposal;
            conv.proposedAt = Instant.now();
            out.put("text", summary);
            out.put("proposal", proposalView(proposal));
            out.put("open", null);
            out.put("run", null);
        }
        if (!results.isEmpty()) out.put("results", results);
        send(emitter, "reply", out);
    }

    /** The proposal as the app shows it: each call with its label and the values it will write. */
    private Map<String, Object> proposalView(VoiceReply.Proposal proposal) {
        List<Map<String, Object>> steps = new ArrayList<>();
        for (VoiceReply.Call call : proposal.calls()) {
            Map<String, Object> step = new LinkedHashMap<>();
            step.put("tool", call.tool());
            step.put("label", VoiceTools.label(call.tool()));
            step.put("arguments", call.arguments());
            steps.add(step);
        }
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("summary", proposal.summary());
        view.put("tools", proposal.tools());
        view.put("steps", steps);
        return view;
    }

    /** Drops the proposal and stops a request at its next step. */
    public void cancel(Caller caller, String conversationId) {
        Conversation conv = conversation(caller, conversationId);
        if (conv != null) {
            conv.proposal = null;
            conv.cancelled = true;
            conv.screenCalls.values().forEach(f -> f.complete("Error: stopped by the person"));
            if (!busyUsers.contains(caller.userId())) save(conv);
        }
    }

    /** The browser's answer to a screen step: what it did and the new screen. */
    public void screenResult(Caller caller, String conversationId, String callId, String result) {
        Conversation conv = conversation(caller, conversationId);
        CompletableFuture<String> waiting = conv == null || callId == null ? null : conv.screenCalls.get(callId);
        if (waiting == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No screen step is waiting for this answer");
        }
        String r = result == null ? "" : result;
        waiting.complete(r.length() > 30_000 ? r.substring(0, 30_000) + "…(cut)" : r);
    }

    // ── Confirmed changes ──

    /**
     * @param told    what the model is told about each call, in order
     * @param results what the app shows about each call: tool, label, ok and, when it failed, why
     */
    record Applied(List<String> told, List<Map<String, Object>> results, List<String> changed, boolean allDone) {
    }

    /**
     * Runs the confirmed calls in order, exactly as they were shown. A call that fails stops the
     * rest: what follows usually builds on it, and the person is told what was left undone.
     */
    private Applied apply(Caller caller, Conversation conv, VoiceReply.Proposal proposal, SseEmitter emitter) {
        conv.cancelled = false;
        ApiTokenPrincipal as = principal(caller);
        List<String> told = new ArrayList<>();
        List<Map<String, Object>> shown = new ArrayList<>();
        List<String> changed = new ArrayList<>();
        List<JsonNode> values = new ArrayList<>();
        String stopped = null;
        for (VoiceReply.Call call : proposal.calls()) {
            String label = VoiceTools.label(call.tool());
            if (stopped == null && conv.cancelled) stopped = "the person stopped it";
            if (stopped != null) {
                values.add(null);
                told.add(call.tool() + ": NOT RUN (" + stopped + ")");
                shown.add(result(call.tool(), label, false, "Not run"));
                continue;
            }
            send(emitter, "progress", Map.of("tool", call.tool(), "label", label));
            VoiceTools.Result r;
            try {
                r = tools.call(call.tool(), resolve(call.arguments(), values), as);
            } catch (Unresolved e) {
                r = VoiceTools.Result.error("Error: " + e.getMessage());
            }
            values.add(r.value());
            if (r.ok()) {
                changed.add(call.tool());
                told.add(call.tool() + ": done. Returned " + cut(r.content(), 4_000));
                shown.add(result(call.tool(), label, true, null));
            } else {
                stopped = "an earlier call failed";
                told.add(call.tool() + ": FAILED. " + r.content());
                shown.add(result(call.tool(), label, false, r.content().replaceFirst("^Error: ", "")));
            }
        }
        return new Applied(told, shown, changed, stopped == null);
    }

    private static Map<String, Object> result(String tool, String label, boolean ok, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("tool", tool);
        m.put("label", label);
        m.put("ok", ok);
        if (message != null) m.put("message", cut(message, 300));
        return m;
    }

    private static final class Unresolved extends RuntimeException {
        Unresolved(String message) {
            super(message);
        }
    }

    /** The arguments with every "$N.field" swapped for that field of what call N returned. */
    private JsonNode resolve(JsonNode value, List<JsonNode> earlier) {
        if (value.isTextual()) {
            Matcher m = VoiceTools.REFERENCE.matcher(value.asText());
            if (!m.matches()) return value;
            int n = Integer.parseInt(m.group(1));
            JsonNode found = n >= 1 && n <= earlier.size() ? earlier.get(n - 1) : null;
            String path = m.group(2) == null ? "id" : m.group(2);
            for (String part : path.split("\\.")) {
                if (found == null) break;
                found = found.isArray() && part.matches("\\d+") ? found.get(Integer.parseInt(part)) : found.get(part);
            }
            if (found == null || found.isNull() || found.isMissingNode()) {
                throw new Unresolved("step " + n + " returned no \"" + path + "\" to use here");
            }
            return found;
        }
        if (value.isArray()) {
            ArrayNode copy = json.createArrayNode();
            value.forEach(v -> copy.add(resolve(v, earlier)));
            return copy;
        }
        if (value.isObject()) {
            ObjectNode copy = json.createObjectNode();
            value.fields().forEachRemaining(e -> copy.set(e.getKey(), resolve(e.getValue(), earlier)));
            return copy;
        }
        return value;
    }

    /**
     * A write tool the model called while answering: checked, then kept for the person to confirm.
     * Returns what the model is told.
     */
    private String queue(List<VoiceReply.Call> queued, String name, String argumentsJson) {
        JsonNode args;
        try {
            args = argumentsJson == null || argumentsJson.isBlank() ? json.createObjectNode() : json.readTree(argumentsJson);
        } catch (Exception e) {
            return "Error: not queued, the arguments were not valid JSON";
        }
        String wrong = tools.check(name, args);
        if (wrong == null) wrong = badReference(args, queued.size());
        if (wrong != null) {
            return "Error: not queued, " + wrong + ". Call it again with the right arguments.";
        }
        if (queued.size() >= props.getMaxQueuedCalls()) {
            return "Error: not queued, " + props.getMaxQueuedCalls() + " changes are already waiting. Reply now so the person can confirm them, then go on.";
        }
        queued.add(new VoiceReply.Call(name, args));
        int step = queued.size();
        return "Queued as step " + step + ": nothing is written yet. It runs, exactly as given, when the person confirms. "
                + "A later call can use what it creates with \"$" + step + ".id\".";
    }

    /** A "$N" that does not point at a call queued before this one. */
    private String badReference(JsonNode value, int queuedBefore) {
        if (value.isTextual()) {
            Matcher m = VoiceTools.REFERENCE.matcher(value.asText());
            if (m.matches()) {
                int n = Integer.parseInt(m.group(1));
                if (n < 1 || n > queuedBefore) {
                    return "\"" + value.asText() + "\" points at step " + n + ", but "
                            + (queuedBefore == 0 ? "no call is queued yet" : "only steps 1 to " + queuedBefore + " are queued") ;
                }
            }
            return null;
        }
        for (JsonNode child : value) {
            String wrong = badReference(child, queuedBefore);
            if (wrong != null) return wrong;
        }
        return null;
    }

    // ── The loop ──

    /**
     * @param queued the changes the model queued while answering, for the person to confirm
     */
    record Turn(String text, List<VoiceReply.Call> queued) {
    }

    private Turn turn(Caller caller, Conversation conv, String prompt, String kind, SseEmitter emitter) {
        conv.cancelled = false;
        if (prompt.contains(VoicePrompts.SCREEN_OPEN)) forgetOlderScreens(conv);
        conv.messages.add(message("user", prompt));
        ArrayNode definitions = tools.definitions(OFFERED);
        definitions.addAll(ScreenTools.definitions(json));
        definitions.add(discardDefinition());
        ApiTokenPrincipal as = principal(caller);
        List<VoiceReply.Call> queued = new ArrayList<>();
        Instant deadline = Instant.now().plus(Duration.ofMinutes(props.getRequestMinutes())).minusSeconds(props.getTimeoutSeconds());
        for (int step = 0; step < props.getMaxSteps(); step++) {
            if (conv.cancelled) {
                throw new Cancelled();
            }
            if (step > 0 && Instant.now().isAfter(deadline)) {
                return closing(caller, conv, kind, definitions, queued, "This is taking too long: stop here.");
            }
            if (step > 0 && step % 8 == 0 && overBudget(caller)) {
                return closing(caller, conv, kind, definitions, queued, "This month's budget for the assistant is used up: stop here.");
            }
            shrink(conv);
            JsonNode message = complete(caller, conv, kind, definitions);
            JsonNode calls = message.path("tool_calls");
            if (!calls.isArray() || calls.isEmpty()) {
                return new Turn(message.path("content").asText(""), queued);
            }
            for (JsonNode call : calls) {
                String name = call.path("function").path("name").asText("");
                String arguments = call.path("function").path("arguments").asText("");
                String result;
                boolean screen = ScreenTools.NAMES.contains(name);
                if (screen) {
                    send(emitter, "progress", Map.of("tool", name, "label", ScreenTools.LABELS.get(name)));
                    forgetOlderScreens(conv);
                    result = onScreen(conv, emitter, name, arguments.isBlank() ? "{}" : arguments);
                } else if (DISCARD.equals(name)) {
                    int dropped = queued.size();
                    queued.clear();
                    result = dropped == 0 ? "Nothing was queued." : "The " + dropped + " queued changes were discarded; nothing was written. "
                            + "Queue the right ones again; step numbers start again at 1.";
                } else if (VoiceTools.WRITE.contains(name)) {
                    result = queue(queued, name, arguments);
                } else if (VoiceTools.READ.contains(name)) {
                    send(emitter, "progress", Map.of("tool", name, "label", VoiceTools.label(name)));
                    result = tools.call(name, arguments, as).content();
                } else {
                    result = "Error: there is no tool called " + name;
                }
                ObjectNode toolMessage = json.createObjectNode();
                toolMessage.put("role", "tool");
                toolMessage.put("tool_call_id", call.path("id").asText(""));
                toolMessage.put("content", result);
                conv.messages.add(toolMessage);
            }
        }
        return closing(caller, conv, kind, definitions, queued, "You have used all the steps this request may take: stop here.");
    }

    /** Lets the model take back what it queued in this request, when it sees it got something wrong. */
    static final String DISCARD = "changes_discard";

    private ObjectNode discardDefinition() {
        ObjectNode tool = json.createObjectNode().put("type", "function");
        ObjectNode function = tool.putObject("function");
        function.put("name", DISCARD);
        function.put("description", "Discard every change queued so far in this request (nothing was written yet), "
                + "to queue the right ones again. Use it when a queued change turns out to be wrong.");
        function.putObject("parameters").put("type", "object").putObject("properties");
        return tool;
    }

    /** One model call; its message is kept whole, since providers need its reasoning and tool calls back. */
    private JsonNode complete(Caller caller, Conversation conv, String kind, ArrayNode definitions) {
        JsonNode completion = model.complete(conv.messages, definitions);
        recordUsage(caller, kind, completion);
        JsonNode message = completion.path("choices").path(0).path("message");
        if (message.isMissingNode()) {
            throw new VoiceModel.VoiceModelException("The AI service gave an empty answer", null);
        }
        ObjectNode kept = json.createObjectNode();
        kept.put("role", "assistant");
        kept.set("content", message.path("content").isMissingNode() ? json.nullNode() : message.get("content"));
        if (message.hasNonNull("reasoning_content")) kept.set("reasoning_content", message.get("reasoning_content"));
        JsonNode calls = message.path("tool_calls");
        if (calls.isArray() && !calls.isEmpty()) kept.set("tool_calls", calls);
        conv.messages.add(kept);
        return message;
    }

    /**
     * The request ran out of steps, time or budget: the model gets one last call, told to use no tool, to
     * say where things stand, so the person is not left with a bare "too many steps". What it had
     * queued is still offered for confirmation.
     */
    private Turn closing(Caller caller, Conversation conv, String kind, ArrayNode definitions, List<VoiceReply.Call> queued, String why) {
        conv.messages.add(message("user", "[" + why + " Do not call any tool. Say in a few lines what you did, what is left, "
                + "and what the person should ask next to finish. Changes you queued are still shown for confirmation.]"));
        try {
            JsonNode message = complete(caller, conv, kind, definitions);
            String text = message.path("tool_calls").isArray() && !message.path("tool_calls").isEmpty() ? "" : message.path("content").asText("");
            if (!text.isBlank()) return new Turn(text, queued);
            // A model that called a tool anyway: its calls are answered so the conversation stays well formed.
            for (JsonNode call : message.path("tool_calls")) {
                ObjectNode toolMessage = json.createObjectNode();
                toolMessage.put("role", "tool");
                toolMessage.put("tool_call_id", call.path("id").asText(""));
                toolMessage.put("content", "Error: not run, the request was stopped");
                conv.messages.add(toolMessage);
            }
        } catch (VoiceModel.VoiceModelException e) {
            log.warn("Voice assistant could not close a long request: {}", e.getMessage());
        }
        String fallback = "I stopped before finishing: this needed more steps than one request may take. Ask me to continue.";
        conv.messages.add(message("assistant", fallback));
        return new Turn(fallback, queued);
    }

    private boolean overBudget(Caller caller) {
        try {
            return store.spentThisMonth(caller.organizationId()).compareTo(store.settings(caller.organizationId()).monthlyBudgetUsd()) >= 0;
        } catch (RuntimeException e) {
            return false;
        }
    }

    // ── What the model keeps of a long conversation ──

    /**
     * Only the latest screen is worth the model's attention (and its price): every earlier one,
     * sent with a request or returned by a screen step, is replaced by a one-line note.
     */
    private void forgetOlderScreens(Conversation conv) {
        for (JsonNode node : conv.messages) {
            if (!(node instanceof ObjectNode m)) continue;
            String role = m.path("role").asText();
            String content = m.path("content").asText("");
            if (role.equals("user")) {
                int open = content.indexOf(VoicePrompts.SCREEN_OPEN);
                int close = open < 0 ? -1 : content.indexOf(VoicePrompts.SCREEN_CLOSE, open);
                if (close > open) {
                    m.put("content", content.substring(0, open) + VoicePrompts.OLDER_SCREEN
                            + content.substring(close + VoicePrompts.SCREEN_CLOSE.length()));
                }
            } else if (role.equals("tool") && content.startsWith("{") && content.contains("\"screen\"")) {
                try {
                    if (json.readTree(content) instanceof ObjectNode o && o.path("screen").isTextual()
                            && !o.get("screen").asText().equals(VoicePrompts.OLDER_SCREEN)) {
                        o.put("screen", VoicePrompts.OLDER_SCREEN);
                        m.put("content", json.writeValueAsString(o));
                    }
                } catch (Exception e) {
                    // A result cut mid-way is no longer JSON: its screen goes with the cut.
                    m.put("content", cut(content, 600) + VoicePrompts.OLDER_SCREEN);
                }
            }
        }
    }

    /**
     * Within one long request the results of its earliest steps are let go once the conversation
     * outgrows the cap: the model has used them, and can call the tool again.
     */
    private void shrink(Conversation conv) {
        int size = 0;
        for (JsonNode m : conv.messages) size += m.path("content").asText("").length();
        for (int i = 1; i < conv.messages.size() - 6 && size > props.getMaxHistoryChars(); i++) {
            if (!(conv.messages.get(i) instanceof ObjectNode m) || !m.path("role").asText().equals("tool")) continue;
            int length = m.path("content").asText("").length();
            if (length <= DROPPED_RESULT.length() + 200) continue;
            m.put("content", DROPPED_RESULT);
            size -= length - DROPPED_RESULT.length();
        }
    }

    private static final String DROPPED_RESULT = "(This result was dropped to keep the conversation short: call the tool again if you need it.)";

    /**
     * A conversation that grew past the cap drops its oldest exchanges, whole (a request with the
     * steps and the answer it got), keeping the rules and the latest ones.
     */
    private void trim(Conversation conv) {
        int size = 0;
        for (JsonNode m : conv.messages) size += m.toString().length();
        if (size <= props.getMaxHistoryChars()) return;
        // Requests start at "user" messages; the last one always stays.
        List<Integer> starts = new ArrayList<>();
        for (int i = 1; i < conv.messages.size(); i++) {
            if (conv.messages.get(i).path("role").asText().equals("user")) starts.add(i);
        }
        int dropTo = 1;
        for (int k = 1; k < starts.size() && size > props.getMaxHistoryChars() / 2; k++) {
            for (int i = dropTo; i < starts.get(k); i++) size -= conv.messages.get(i).toString().length();
            dropTo = starts.get(k);
        }
        if (dropTo == 1 && starts.size() <= 1) {
            // One endless exchange: nothing can be cut cleanly, so it starts over.
            dropTo = conv.messages.size();
        }
        for (int i = dropTo - 1; i >= 1; i--) conv.messages.remove(i);
        if (dropTo > 1) {
            // The page and command lists went with the first request: they are sent again.
            conv.commandsSent = false;
            conv.pagesSent = false;
            conv.messages.insert(1, message("user", "[Earlier parts of this conversation were dropped to keep it short. Read data again with the tools rather than relying on them.]"));
            conv.messages.insert(2, message("assistant", "Understood."));
        }
    }

    /** Hands a screen step to the browser and waits for the new screen, or for the person to stop. */
    private String onScreen(Conversation conv, SseEmitter emitter, String tool, String arguments) {
        String callId = UUID.randomUUID().toString();
        CompletableFuture<String> answer = new CompletableFuture<>();
        conv.screenCalls.put(callId, answer);
        try {
            Map<String, Object> step = new LinkedHashMap<>();
            step.put("callId", callId);
            step.put("tool", tool);
            step.put("arguments", arguments);
            send(emitter, "screen", step);
            long deadline = System.nanoTime() + SCREEN_WAIT.toNanos();
            while (true) {
                if (conv.cancelled) throw new Cancelled();
                try {
                    return answer.get(500, TimeUnit.MILLISECONDS);
                } catch (TimeoutException e) {
                    if (System.nanoTime() > deadline) return "Error: the screen did not answer in time";
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Cancelled();
        } catch (java.util.concurrent.ExecutionException e) {
            return "Error: the screen step failed";
        } finally {
            conv.screenCalls.remove(callId);
        }
    }

    /** The signed-in user as a tool caller: their own role's rights, through every tool's checks. */
    private ApiTokenPrincipal principal(Caller caller) {
        return new ApiTokenPrincipal(null, caller.organizationId(), caller.userId(), "voice assistant", null,
                ALL_SCOPES, caller.authorities(), null, null);
    }

    private void recordUsage(Caller caller, String kind, JsonNode completion) {
        JsonNode usage = completion.path("usage");
        int prompt = usage.path("prompt_tokens").asInt(0);
        int hit = usage.has("prompt_cache_hit_tokens") ? usage.path("prompt_cache_hit_tokens").asInt(0)
                : usage.path("prompt_tokens_details").path("cached_tokens").asInt(0);
        int miss = usage.has("prompt_cache_miss_tokens") ? usage.path("prompt_cache_miss_tokens").asInt(0) : Math.max(0, prompt - hit);
        int output = usage.path("completion_tokens").asInt(0);
        try {
            store.record(caller.organizationId(), new VoiceAssistantStore.Usage(caller.userId(), kind, model.modelName(),
                    hit + miss, hit, output, cost(miss, hit, output, ZonedDateTime.now())));
        } catch (RuntimeException e) {
            log.warn("Could not record voice assistant usage", e);
        }
    }

    BigDecimal cost(int inputMiss, int inputHit, int output, ZonedDateTime when) {
        BigDecimal million = BigDecimal.valueOf(1_000_000);
        BigDecimal cost = props.getPriceInputMiss().multiply(BigDecimal.valueOf(inputMiss))
                .add(props.getPriceInputHit().multiply(BigDecimal.valueOf(inputHit)))
                .add(props.getPriceOutput().multiply(BigDecimal.valueOf(output)))
                .divide(million, 8, RoundingMode.HALF_UP);
        if (!props.isPeak(when)) cost = cost.multiply(props.getOffPeakFactor());
        return cost.setScale(6, RoundingMode.HALF_UP);
    }

    // ── Plumbing ──

    /** A request's work; returns what the closing {@code done} event carries. */
    private interface Work {
        Map<String, Object> run(SseEmitter emitter) throws Exception;
    }

    private static final class Cancelled extends RuntimeException {
        Cancelled() {
            super("stopped");
        }
    }

    private static final Duration HANDOVER = Duration.ofMillis(150);

    /** Whether no request is running, for tests. */
    boolean idle() {
        return busyUsers.isEmpty();
    }

    /** One request at a time per user; the work runs off the request thread and streams back. */
    private SseEmitter start(Caller caller, Conversation conv, Work work) {
        if (!busyUsers.add(caller.userId())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "The assistant is still on your previous request");
        }
        SseEmitter emitter = new SseEmitter(Duration.ofMinutes(props.getRequestMinutes()).toMillis());
        // A comment line every few seconds: a proxy in between never sees the stream go quiet while the model thinks.
        ScheduledFuture<?> beat = heartbeat.scheduleAtFixedRate(() -> {
            try {
                emitter.send(SseEmitter.event().comment("working"));
            } catch (IOException | IllegalStateException e) {
                // The browser went away; the work notices at its next step.
            }
        }, 10, 10, TimeUnit.SECONDS);
        emitter.onCompletion(() -> { beat.cancel(false); busyUsers.remove(caller.userId()); });
        emitter.onTimeout(() -> { conv.cancelled = true; beat.cancel(false); busyUsers.remove(caller.userId()); });
        emitter.onError(e -> { conv.cancelled = true; beat.cancel(false); busyUsers.remove(caller.userId()); });
        // Sent before the emitter is handed back, so Spring holds it and writes it on the request's own thread.
        send(emitter, "start", Map.of("conversationId", conv.id.toString()));
        runs.submit(() -> {
            String event = "done";
            Object data;
            try {
                // The request's thread is still unwinding (its filters add headers) when this one starts:
                // it is given a moment before this thread writes to the same response.
                Thread.sleep(HANDOVER.toMillis());
                data = work.run(emitter);
            } catch (Cancelled | InterruptedException e) {
                event = "error";
                data = Map.of("message", "Stopped");
            } catch (VoiceModel.VoiceModelException e) {
                log.warn("Voice assistant model call failed: {}", e.getMessage());
                event = "error";
                data = Map.of("message", e.getMessage());
            } catch (ResponseStatusException e) {
                event = "error";
                data = Map.of("message", e.getReason() == null ? "The assistant could not finish this request" : e.getReason());
            } catch (Exception e) {
                log.error("Voice assistant request failed", e);
                event = "error";
                data = Map.of("message", "The assistant could not finish this request");
            }
            try {
                beat.cancel(false);
                conv.lastUsed = Instant.now();
                repair(conv);
                save(conv);
            } finally {
                // Only once the conversation is saved and the person free to ask again does the stream end.
                busyUsers.remove(caller.userId());
                send(emitter, event, data);
                emitter.complete();
            }
        });
        return emitter;
    }

    /**
     * A request that stopped mid-step (cancelled, the model unreachable) can leave tool calls with no
     * answer, which providers refuse at the next request: each gets one.
     */
    private void repair(Conversation conv) {
        Set<String> answered = new HashSet<>();
        for (JsonNode m : conv.messages) {
            if (m.path("role").asText().equals("tool")) answered.add(m.path("tool_call_id").asText());
        }
        for (int i = 0; i < conv.messages.size(); i++) {
            JsonNode m = conv.messages.get(i);
            if (!m.path("role").asText().equals("assistant") || !m.path("tool_calls").isArray()) continue;
            int at = i + 1;
            while (at < conv.messages.size() && conv.messages.get(at).path("role").asText().equals("tool")) at++;
            for (JsonNode call : m.path("tool_calls")) {
                String id = call.path("id").asText("");
                if (answered.add(id)) {
                    ObjectNode toolMessage = json.createObjectNode();
                    toolMessage.put("role", "tool");
                    toolMessage.put("tool_call_id", id);
                    toolMessage.put("content", "Error: not run, the request was stopped");
                    conv.messages.insert(at++, toolMessage);
                }
            }
        }
        // The next request starts after an answer, never straight after a tool's result.
        if (conv.messages.size() > 1 && conv.messages.get(conv.messages.size() - 1).path("role").asText().equals("tool")) {
            conv.messages.add(message("assistant", "(Stopped before finishing.)"));
        }
    }

    /** Forgets the conversations held in memory, as a restart does. For tests. */
    void forgetCached() {
        conversations.clear();
    }

    private Conversation conversation(Caller caller, String id) {
        Instant idle = Instant.now().minus(Duration.ofMinutes(props.getConversationMinutes()));
        // Out of memory after a quiet hour (the database still has it), out of the database after the full idle time.
        Instant cold = Instant.now().minus(Duration.ofMinutes(Math.min(60, props.getConversationMinutes())));
        conversations.values().removeIf(c -> c.lastUsed.isBefore(cold) && !busyUsers.contains(c.userId));
        if (id == null || id.isBlank()) return null;
        UUID key;
        try {
            key = UUID.fromString(id);
        } catch (IllegalArgumentException e) {
            return null;
        }
        Conversation c = conversations.get(key);
        if (c == null) {
            c = load(key, caller, idle);
            if (c != null) {
                Conversation raced = conversations.putIfAbsent(key, c);
                if (raced != null) c = raced;
            }
        }
        // Only its own user, in the same organization, may continue a conversation.
        return c != null && c.userId.equals(caller.userId()) && c.organizationId.equals(caller.organizationId()) ? c : null;
    }

    private Conversation load(UUID id, Caller caller, Instant idle) {
        try {
            VoiceAssistantStore.SavedConversation saved = store.loadConversation(id, caller.organizationId(), caller.userId());
            if (saved == null || saved.lastUsed().isBefore(idle)) return null;
            JsonNode state = json.readTree(saved.state());
            // Rules or tools changed since it was written: it would be continued on stale ones.
            if (state.path("version").asInt(0) != VoicePrompts.VERSION) return null;
            if (!(json.readTree(saved.messages()) instanceof ArrayNode messages) || messages.isEmpty()) return null;
            Conversation c = new Conversation(saved.id(), saved.organizationId(), saved.userId(), messages);
            c.lastUsed = saved.lastUsed();
            c.commandsSent = state.path("commandsSent").asBoolean(false);
            c.pagesSent = state.path("pagesSent").asBoolean(false);
            state.path("pageIds").forEach(p -> c.pageIds.add(p.asText()));
            JsonNode proposal = state.path("proposal");
            if (proposal.isObject() && state.hasNonNull("proposedAt")) {
                List<VoiceReply.Call> calls = new ArrayList<>();
                for (JsonNode call : proposal.path("calls")) {
                    String tool = call.path("tool").asText("");
                    if (VoiceTools.WRITE.contains(tool) && call.path("arguments").isObject()) {
                        calls.add(new VoiceReply.Call(tool, call.get("arguments")));
                    }
                }
                if (!calls.isEmpty() && calls.size() == proposal.path("calls").size()) {
                    c.proposal = new VoiceReply.Proposal(proposal.path("summary").asText(""), calls);
                    c.proposedAt = Instant.parse(state.get("proposedAt").asText());
                }
            }
            return c;
        } catch (Exception e) {
            log.warn("Could not load voice assistant conversation {}: {}", id, e.getMessage());
            return null;
        }
    }

    private void save(Conversation conv) {
        try {
            ObjectNode state = json.createObjectNode();
            state.put("version", VoicePrompts.VERSION);
            state.put("commandsSent", conv.commandsSent);
            state.put("pagesSent", conv.pagesSent);
            ArrayNode pageIds = state.putArray("pageIds");
            conv.pageIds.stream().sorted().forEach(pageIds::add);
            VoiceReply.Proposal proposal = conv.proposal;
            Instant proposedAt = conv.proposedAt;
            if (proposal != null && proposedAt != null) {
                ObjectNode p = state.putObject("proposal");
                p.put("summary", proposal.summary());
                ArrayNode calls = p.putArray("calls");
                for (VoiceReply.Call call : proposal.calls()) {
                    calls.addObject().put("tool", call.tool()).set("arguments", call.arguments());
                }
                state.put("proposedAt", proposedAt.toString());
            }
            store.saveConversation(new VoiceAssistantStore.SavedConversation(conv.id, conv.organizationId, conv.userId,
                    json.writeValueAsString(conv.messages), json.writeValueAsString(state), conv.lastUsed));
        } catch (Exception e) {
            log.warn("Could not save voice assistant conversation {}: {}", conv.id, e.getMessage());
        }
    }

    /** Conversations nobody came back to are deleted, hourly. */
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 3_600_000, initialDelay = 600_000)
    void forgetIdleConversations() {
        try {
            store.deleteConversationsIdleSince(Instant.now().minus(Duration.ofMinutes(props.getConversationMinutes())));
        } catch (RuntimeException e) {
            log.warn("Could not clear idle voice assistant conversations: {}", e.getMessage());
        }
    }

    /** A picture or a scan was transcribed for this organization: it counts against the same monthly budget. */
    @org.springframework.context.event.EventListener
    void onTranscribed(com.bento.crm.ai.DocumentReader.Transcribed event) {
        if (event.userId() == null) {
            log.info("File {} transcribed outside a signed-in request: {} in, {} out tokens", event.fileId(), event.inputTokens(), event.outputTokens());
            return;
        }
        try {
            store.record(event.organizationId(), new VoiceAssistantStore.Usage(event.userId(), "read", event.model(),
                    (int) event.inputTokens(), 0, (int) event.outputTokens(), event.costUsd()));
        } catch (RuntimeException e) {
            log.warn("Could not record a transcription's cost", e);
        }
    }

    private ObjectNode message(String role, String content) {
        ObjectNode m = json.createObjectNode();
        m.put("role", role);
        m.put("content", content);
        return m;
    }

    private static String cut(String s, int max) {
        return s == null ? "" : s.length() > max ? s.substring(0, max) + "…" : s;
    }

    private void send(SseEmitter emitter, String event, Object data) {
        try {
            emitter.send(SseEmitter.event().name(event).data(json.writeValueAsString(data)));
        } catch (IOException | IllegalStateException e) {
            // The browser went away: the work still finishes, nothing more is sent.
        }
    }
}
