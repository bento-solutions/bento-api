package com.bento.crm.assistant.voice;

import com.bento.crm.apitoken.model.ApiScope;
import com.bento.crm.apitoken.security.ApiTokenPrincipal;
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
import java.util.stream.Collectors;

/**
 * The voice assistant: a free-form request from the voice bar, answered by the model with the
 * Bento tools, as the signed-in user.
 *
 * <p>A change always takes two steps. The request runs with read tools only; to change data the
 * model ends with a proposal naming the write tools it needs. Only when the person confirms that
 * proposal (once, within 15 minutes) does a second run get those write tools, and no others.
 * Tools are called as the signed-in user, so their role limits everything, as in the app.
 *
 * <p>Progress and the reply stream back as server-sent events: {@code start}, {@code progress},
 * {@code reply}, {@code done}, {@code error}. Conversations live in memory and are forgotten after
 * they sit idle; each costed model call is logged against the organization's monthly budget.
 */
@Slf4j
@Service
public class VoiceAssistantService {

    static final Duration PROPOSAL_TTL = Duration.ofMinutes(15);
    private static final Set<String> ALL_SCOPES = Arrays.stream(ApiScope.values()).map(ApiScope::value).collect(Collectors.toUnmodifiableSet());

    private final VoiceModel model;
    private final VoiceTools tools;
    private final VoiceAssistantStore store;
    private final VoiceAssistantProperties props;
    private final ObjectMapper json;
    private final ExecutorService runs = Executors.newVirtualThreadPerTaskExecutor();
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

    /** Who is asking: taken from the signed-in request before work moves to another thread. */
    public record Caller(UUID organizationId, UUID userId, Set<String> authorities) {
    }

    public record AskRequest(String text, String lang, VoicePrompts.Context context, String conversationId,
                             List<Map<String, Object>> pages, List<String> commands, String screen, List<String> fileIds) {
    }

    /** A file attached in the chat box, stored for this organization. */
    public AssistantFiles.Uploaded upload(Caller caller, org.springframework.web.multipart.MultipartFile file) throws java.io.IOException {
        requireAccess(caller);
        return files.upload(caller.organizationId(), file);
    }

    /** How long the browser has to carry out a screen step and send the new screen back. */
    static final Duration SCREEN_WAIT = Duration.ofSeconds(40);

    static final class Conversation {
        final UUID id = UUID.randomUUID();
        final UUID organizationId;
        final UUID userId;
        final ArrayNode messages;
        final Set<String> pageIds = new HashSet<>();
        volatile boolean commandsSent;
        volatile VoiceReply.Proposal proposal;
        volatile Instant proposedAt;
        volatile Instant lastUsed = Instant.now();
        volatile boolean cancelled;
        /** Screen steps sent to the browser and not yet answered, by call id. */
        final Map<String, CompletableFuture<String>> screenCalls = new ConcurrentHashMap<>();

        Conversation(UUID organizationId, UUID userId, ArrayNode messages) {
            this.organizationId = organizationId;
            this.userId = userId;
            this.messages = messages;
        }
    }

    // ── Access ──

    public enum Access { READY, NOT_SET_UP, OFF, NOT_ALLOWED, BUDGET_REACHED }

    public Access access(Caller caller) {
        if (!model.configured()) return Access.NOT_SET_UP;
        VoiceAssistantStore.Settings settings = store.settings(caller.organizationId());
        if (!settings.enabled()) return Access.OFF;
        if (!settings.userIds().contains(caller.userId())) return Access.NOT_ALLOWED;
        if (store.spentThisMonth(caller.organizationId()).compareTo(settings.monthlyBudgetUsd()) >= 0) return Access.BUDGET_REACHED;
        return Access.READY;
    }

    private void requireAccess(Caller caller) {
        switch (access(caller)) {
            case READY -> { }
            case NOT_SET_UP -> throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "The voice assistant is not set up on this server");
            case OFF -> throw new ResponseStatusException(HttpStatus.FORBIDDEN, "The voice assistant is switched off for this organization");
            case NOT_ALLOWED -> throw new ResponseStatusException(HttpStatus.FORBIDDEN, "You do not have access to the voice assistant: ask an admin");
            case BUDGET_REACHED -> throw new ResponseStatusException(HttpStatus.PAYMENT_REQUIRED, "This month's voice assistant budget is used up");
        }
    }

    // ── Requests ──

    public SseEmitter ask(Caller caller, AskRequest request) {
        String text = request.text() == null ? "" : request.text().trim();
        boolean attached = request.fileIds() != null && !request.fileIds().isEmpty();
        if ((text.isEmpty() && !attached) || text.length() > 2000) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Say something (at most 2000 characters)");
        }
        requireAccess(caller);
        String attachments = attached ? files.describe(caller.organizationId(), request.fileIds()) : "";
        if (text.isEmpty()) text = "(The person attached files without a message: say what they hold and what you can do with them.)";
        Conversation existing = conversation(caller, request.conversationId());
        if (existing == null) {
            ArrayNode messages = json.createArrayNode();
            messages.add(message("system", VoicePrompts.system(request.lang())));
            existing = new Conversation(caller.organizationId(), caller.userId(), messages);
            conversations.put(existing.id, existing);
        }
        Conversation c = existing;
        List<VoicePrompts.Page> pages = VoicePrompts.pages(request.pages());
        pages.forEach(p -> c.pageIds.add(p.id()));
        // The command list is long: the model gets it once per conversation and keeps it.
        List<String> commands = c.commandsSent ? List.of() : VoicePrompts.commands(request.commands());
        String asked = VoicePrompts.request(text, request.context(), pages, commands, request.screen());
        String prompt = attachments.isEmpty() ? asked : asked + "\n" + attachments;
        c.proposal = null;
        return start(caller, c, emitter -> {
            send(emitter, "start", Map.of("conversationId", c.id.toString()));
            Turn turn = turn(caller, c, prompt, VoiceTools.READ, "ask", emitter);
            if (!commands.isEmpty()) c.commandsSent = true;
            VoiceReply reply = VoiceReply.parse(turn.text(), c.pageIds, json);
            if (reply.proposal() != null) {
                c.proposal = reply.proposal();
                c.proposedAt = Instant.now();
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("conversationId", c.id.toString());
            out.put("text", reply.text());
            out.put("proposal", reply.proposal());
            out.put("open", reply.open());
            out.put("run", reply.run());
            send(emitter, "reply", out);
            send(emitter, "done", Map.of("changed", List.of()));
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
        Set<String> allowed = new LinkedHashSet<>(VoiceTools.READ);
        allowed.addAll(proposal.tools());
        return start(caller, conv, emitter -> {
            send(emitter, "start", Map.of("conversationId", conv.id.toString()));
            Turn turn = turn(caller, conv, VoicePrompts.CONFIRM, allowed, "confirm", emitter);
            VoiceReply reply = VoiceReply.parse(turn.text(), Set.of(), json);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("conversationId", conv.id.toString());
            out.put("text", reply.text());
            out.put("proposal", null);
            send(emitter, "reply", out);
            send(emitter, "done", Map.of("changed", turn.changed()));
        });
    }

    /** Drops the proposal and stops a request at its next step. */
    public void cancel(Caller caller, String conversationId) {
        Conversation conv = conversation(caller, conversationId);
        if (conv != null) {
            conv.proposal = null;
            conv.cancelled = true;
            conv.screenCalls.values().forEach(f -> f.complete("Error: stopped by the person"));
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

    // ── The loop ──

    record Turn(String text, List<String> changed) {
    }

    private Turn turn(Caller caller, Conversation conv, String prompt, Set<String> allowed, String kind, SseEmitter emitter) {
        conv.cancelled = false;
        conv.messages.add(message("user", prompt));
        ArrayNode definitions = tools.definitions(allowed);
        definitions.addAll(ScreenTools.definitions(json));
        ApiTokenPrincipal as = principal(caller);
        List<String> changed = new ArrayList<>();
        for (int step = 0; step < props.getMaxSteps(); step++) {
            if (conv.cancelled) {
                throw new Cancelled();
            }
            JsonNode completion = model.complete(conv.messages, definitions);
            recordUsage(caller, kind, completion);
            JsonNode message = completion.path("choices").path(0).path("message");
            if (message.isMissingNode()) {
                throw new VoiceModel.VoiceModelException("The AI service gave an empty answer", null);
            }
            // The whole message goes back with later calls: providers need its reasoning and tool calls.
            ObjectNode kept = json.createObjectNode();
            kept.put("role", "assistant");
            kept.set("content", message.path("content").isMissingNode() ? json.nullNode() : message.get("content"));
            if (message.hasNonNull("reasoning_content")) kept.set("reasoning_content", message.get("reasoning_content"));
            JsonNode calls = message.path("tool_calls");
            if (calls.isArray() && !calls.isEmpty()) kept.set("tool_calls", calls);
            conv.messages.add(kept);
            if (!calls.isArray() || calls.isEmpty()) {
                return new Turn(message.path("content").asText(""), changed);
            }
            for (JsonNode call : calls) {
                String name = call.path("function").path("name").asText("");
                String result;
                if (ScreenTools.NAMES.contains(name)) {
                    send(emitter, "progress", Map.of("tool", name, "label", ScreenTools.LABELS.get(name)));
                    result = onScreen(conv, emitter, name, call.path("function").path("arguments").asText("{}"));
                } else if (!allowed.contains(name)) {
                    result = "Error: " + name + " is not available now. Changes need the person's confirmation: end your reply with a proposal.";
                } else {
                    send(emitter, "progress", Map.of("tool", name, "label", VoiceTools.label(name)));
                    VoiceTools.Result r = tools.call(name, call.path("function").path("arguments").asText(""), as);
                    if (r.ok() && VoiceTools.WRITE.contains(name)) changed.add(name);
                    result = r.content();
                }
                ObjectNode toolMessage = json.createObjectNode();
                toolMessage.put("role", "tool");
                toolMessage.put("tool_call_id", call.path("id").asText(""));
                toolMessage.put("content", result);
                conv.messages.add(toolMessage);
            }
        }
        return new Turn("I stopped: this needed too many steps. Try a narrower request.", changed);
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

    private interface Work {
        void run(SseEmitter emitter) throws Exception;
    }

    private static final class Cancelled extends RuntimeException {
    }

    /** One request at a time per user; the work runs off the request thread and streams back. */
    private SseEmitter start(Caller caller, Conversation conv, Work work) {
        if (!busyUsers.add(caller.userId())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "The assistant is still on your previous request");
        }
        SseEmitter emitter = new SseEmitter(Duration.ofSeconds(props.getTimeoutSeconds() * 2L).toMillis());
        emitter.onCompletion(() -> busyUsers.remove(caller.userId()));
        emitter.onTimeout(() -> { conv.cancelled = true; busyUsers.remove(caller.userId()); });
        emitter.onError(e -> { conv.cancelled = true; busyUsers.remove(caller.userId()); });
        runs.submit(() -> {
            try {
                work.run(emitter);
            } catch (Cancelled e) {
                send(emitter, "error", Map.of("message", "Stopped"));
            } catch (VoiceModel.VoiceModelException e) {
                log.warn("Voice assistant model call failed: {}", e.getMessage());
                send(emitter, "error", Map.of("message", e.getMessage()));
            } catch (Exception e) {
                log.error("Voice assistant request failed", e);
                send(emitter, "error", Map.of("message", "The assistant could not finish this request"));
            } finally {
                conv.lastUsed = Instant.now();
                busyUsers.remove(caller.userId());
                emitter.complete();
            }
        });
        return emitter;
    }

    private Conversation conversation(Caller caller, String id) {
        Instant idle = Instant.now().minus(Duration.ofMinutes(props.getConversationMinutes()));
        conversations.values().removeIf(c -> c.lastUsed.isBefore(idle));
        if (id == null || id.isBlank()) return null;
        try {
            Conversation c = conversations.get(UUID.fromString(id));
            // Only its own user, in the same organization, may continue a conversation.
            return c != null && c.userId.equals(caller.userId()) && c.organizationId.equals(caller.organizationId()) ? c : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private ObjectNode message(String role, String content) {
        ObjectNode m = json.createObjectNode();
        m.put("role", role);
        m.put("content", content);
        return m;
    }

    private void send(SseEmitter emitter, String event, Object data) {
        try {
            emitter.send(SseEmitter.event().name(event).data(json.writeValueAsString(data)));
        } catch (IOException | IllegalStateException e) {
            // The browser went away: the work still finishes, nothing more is sent.
        }
    }
}
