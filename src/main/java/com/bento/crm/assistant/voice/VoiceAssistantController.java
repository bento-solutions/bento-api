package com.bento.crm.assistant.voice;

import com.bento.crm.access.AccessService;
import com.bento.crm.common.context.TenantContext;
import com.bento.crm.common.model.Permission;
import com.bento.crm.common.security.CurrentUser;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The voice assistant for signed-in users ({@code /assistant/voice}): ask, confirm a proposed
 * change, cancel, and see whether it is available to me. Admins may always use it once it is on;
 * they choose who else may, set the organization's monthly budget, and see this month's usage.
 */
@RestController
@RequestMapping("/assistant/voice")
@Tag(name = "Voice assistant")
public class VoiceAssistantController {

    private final VoiceAssistantService assistant;
    private final VoiceAssistantStore store;
    private final VoiceModel model;
    private final VoiceTranscription transcription;
    private final AccessService access;

    public VoiceAssistantController(VoiceAssistantService assistant, VoiceAssistantStore store, VoiceModel model,
                                    VoiceTranscription transcription, AccessService access) {
        this.access = access;
        this.transcription = transcription;
        this.assistant = assistant;
        this.store = store;
        this.model = model;
    }

    public record ConversationRequest(String conversationId) {
    }

    public record SettingsRequest(Boolean enabled, BigDecimal monthlyBudgetUsd, List<UUID> userIds) {
    }

    /**
     * Whether the voice assistant answers me, and why not when it does not; and whether the server
     * transcribes my recordings ({@code POST /transcribe}) or the browser has to.
     */
    @GetMapping("/status")
    @PreAuthorize("isAuthenticated()")
    public Map<String, Object> status() {
        VoiceAssistantService.Caller caller = caller();
        return Map.of("access", assistant.access(caller).name(), "transcription", transcription.available(caller));
    }

    /**
     * What was said in a push-to-talk recording: 16 kHz mono 16-bit little-endian PCM, up to a
     * minute. The recording is not kept. {@code language} (en or fr) is the one most likely spoken.
     */
    @PostMapping(value = "/transcribe", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize("isAuthenticated()")
    public Map<String, Object> transcribe(@org.springframework.web.bind.annotation.RequestPart("file") org.springframework.web.multipart.MultipartFile file,
                                          @org.springframework.web.bind.annotation.RequestParam(required = false) String language)
            throws java.io.IOException {
        return Map.of("text", transcription.transcribe(caller(), file, language));
    }

    @PostMapping(value = "/ask", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @PreAuthorize("isAuthenticated()")
    public SseEmitter ask(@RequestBody VoiceAssistantService.AskRequest request, jakarta.servlet.http.HttpServletResponse response) {
        unbuffered(response);
        return assistant.ask(caller(), request);
    }

    /** A file attached in the chat box: stored in the drive, then named by id in the next request. */
    @PostMapping(value = "/files", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize("isAuthenticated()")
    public Map<String, Object> upload(@org.springframework.web.bind.annotation.RequestPart("file") org.springframework.web.multipart.MultipartFile file)
            throws java.io.IOException {
        return AssistantFiles.json(assistant.upload(caller(), file));
    }

    @PostMapping(value = "/confirm", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @PreAuthorize("isAuthenticated()")
    public SseEmitter confirm(@RequestBody ConversationRequest request, jakarta.servlet.http.HttpServletResponse response) {
        unbuffered(response);
        return assistant.confirm(caller(), request.conversationId());
    }

    public record ScreenResultRequest(String conversationId, String callId, String result) {
    }

    /** The browser carried out a screen step: what it did and the new screen. */
    @PostMapping("/screen-result")
    @PreAuthorize("isAuthenticated()")
    public Map<String, Object> screenResult(@RequestBody ScreenResultRequest request) {
        assistant.screenResult(caller(), request.conversationId(), request.callId(), request.result());
        return Map.of("received", true);
    }

    @PostMapping("/cancel")
    @PreAuthorize("isAuthenticated()")
    public Map<String, Object> cancel(@RequestBody ConversationRequest request) {
        assistant.cancel(caller(), request.conversationId());
        return Map.of("cancelled", true);
    }

    @GetMapping("/settings")
    @PreAuthorize("hasAuthority('ADMIN_ACCESS')")
    public Map<String, Object> settings() {
        UUID org = TenantContext.getCurrentOrganizationId();
        VoiceAssistantStore.Settings s = store.settings(org);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("configured", model.configured());
        out.put("model", model.modelName());
        out.put("enabled", s.enabled());
        out.put("monthlyBudgetUsd", s.monthlyBudgetUsd());
        out.put("userIds", s.userIds());
        out.put("adminIds", access.activeUsersWith(org, Permission.ADMIN_ACCESS));
        out.put("spentThisMonthUsd", store.spentThisMonth(org));
        out.put("usageByUser", store.usageByUserThisMonth(org));
        return out;
    }

    @PutMapping("/settings")
    @PreAuthorize("hasAuthority('ADMIN_ACCESS')")
    public Map<String, Object> saveSettings(@RequestBody SettingsRequest request) {
        UUID org = TenantContext.getCurrentOrganizationId();
        VoiceAssistantStore.Settings current = store.settings(org);
        BigDecimal budget = request.monthlyBudgetUsd() == null ? current.monthlyBudgetUsd() : request.monthlyBudgetUsd();
        if (budget.signum() < 0 || budget.compareTo(new BigDecimal("10000")) > 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "The monthly budget must be between 0 and 10000 USD");
        }
        Set<UUID> users = request.userIds() == null ? current.userIds() : new LinkedHashSet<>(request.userIds());
        boolean enabled = request.enabled() == null ? current.enabled() : request.enabled();
        store.save(org, new VoiceAssistantStore.Settings(enabled, budget, users), CurrentUser.idOrNull());
        return settings();
    }

    /** Events must reach the browser as they are sent: a proxy in front is told not to hold them back. */
    private static void unbuffered(jakarta.servlet.http.HttpServletResponse response) {
        response.setHeader("X-Accel-Buffering", "no");
        response.setHeader("Cache-Control", "no-cache, no-transform");
    }

    private static VoiceAssistantService.Caller caller() {
        UUID user = CurrentUser.idOrNull();
        UUID org = TenantContext.getCurrentOrganizationId();
        if (user == null || org == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to use the voice assistant");
        }
        return new VoiceAssistantService.Caller(org, user, CurrentUser.authorities());
    }
}
