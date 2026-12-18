package com.bento.crm.assistant.voice;

import com.bento.crm.ai.ClaudeClient;
import com.bento.crm.ai.TextModel;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** The assistant's chat model (one key, one bill) asked for a JSON object instead of a conversation. */
@Component
@RequiredArgsConstructor
public class ChatCompletionsTextModel implements TextModel {

    private final ChatCompletionsModel chat;
    private final VoiceAssistantProperties props;
    private final ObjectMapper mapper;

    @Override
    public boolean configured() {
        return props.isConfigured();
    }

    @Override
    public String modelName() {
        return props.getModel();
    }

    @Override
    public Answer json(String system, String user) {
        ObjectNode body = mapper.createObjectNode();
        body.put("model", props.getModel());
        ArrayNode messages = body.putArray("messages");
        messages.addObject().put("role", "system").put("content", system);
        messages.addObject().put("role", "user").put("content", user);
        body.putObject("response_format").put("type", "json_object");
        if (props.getReasoningEffort() != null && !props.getReasoningEffort().isBlank()) {
            body.put("reasoning_effort", props.getReasoningEffort());
        }
        body.put("max_tokens", props.getMaxTokens());
        JsonNode completion;
        try {
            completion = post(body);
        } catch (VoiceModel.VoiceModelException e) {
            throw new ClaudeClient.AiException(e.getMessage(), e);
        }
        JsonNode choice = completion == null ? null : completion.path("choices").path(0);
        if (choice == null || choice.isMissingNode()) {
            throw new ClaudeClient.AiException("The AI service returned no answer", null);
        }
        JsonNode usage = completion.path("usage");
        return new Answer(object(choice.path("message").path("content").asText("")),
                "length".equals(choice.path("finish_reason").asText()),
                usage.path("prompt_tokens").asLong(0), usage.path("completion_tokens").asLong(0));
    }

    /** Some models refuse the JSON switch (HTTP 400): the prompt already asks for JSON, so ask again without it. */
    private JsonNode post(ObjectNode body) {
        try {
            return chat.post(body);
        } catch (VoiceModel.VoiceModelException e) {
            if (e.getMessage() == null || !e.getMessage().contains("answered 400")) throw e;
            body.remove("response_format");
            return chat.post(body);
        }
    }

    /** The JSON object in an answer that may wrap it in a code fence or a sentence. */
    static String object(String content) {
        int from = content.indexOf('{'), to = content.lastIndexOf('}');
        return from >= 0 && to > from ? content.substring(from, to + 1) : content.trim();
    }
}
