package com.bento.crm.assistant.voice;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.time.Duration;

/**
 * The voice assistant's model, over the OpenAI chat-completions format ({@code POST /chat/completions}),
 * which DeepSeek, OpenAI, Mistral and others accept. The key never leaves the server.
 */
@Component
public class ChatCompletionsModel implements VoiceModel {

    private final VoiceAssistantProperties props;
    private final ObjectMapper objectMapper;
    private volatile RestClient client;

    public ChatCompletionsModel(VoiceAssistantProperties props, ObjectMapper objectMapper) {
        this.props = props;
        this.objectMapper = objectMapper;
    }

    @Override
    public boolean configured() {
        return props.isConfigured();
    }

    @Override
    public String modelName() {
        return props.getModel();
    }

    @Override
    public JsonNode complete(ArrayNode messages, ArrayNode tools) {
        if (!configured()) {
            throw new VoiceModelException("The voice assistant is not set up on this server", null);
        }
        ObjectNode body = objectMapper.createObjectNode();
        body.put("model", props.getModel());
        body.set("messages", messages);
        if (tools != null && !tools.isEmpty()) {
            body.set("tools", tools);
        }
        if (props.getReasoningEffort() != null && !props.getReasoningEffort().isBlank()) {
            body.put("reasoning_effort", props.getReasoningEffort());
        }
        body.put("max_tokens", props.getMaxTokens());
        return post(body);
    }

    /** One request with a ready body: for callers that ask for something other than a conversation turn. */
    JsonNode post(ObjectNode body) {
        if (!configured()) {
            throw new VoiceModelException("The voice assistant is not set up on this server", null);
        }
        try {
            return client().post()
                    .uri("/chat/completions")
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("Authorization", "Bearer " + props.getApiKey())
                    .body(body)
                    .retrieve()
                    .body(JsonNode.class);
        } catch (RestClientResponseException e) {
            String detail = e.getResponseBodyAsString();
            throw new VoiceModelException("The AI service answered " + e.getStatusCode().value()
                    + (detail.isBlank() ? "" : ": " + detail.substring(0, Math.min(300, detail.length()))), e);
        } catch (RestClientException e) {
            throw new VoiceModelException("The AI service could not be reached: " + e.getMessage(), e);
        }
    }

    private RestClient client() {
        RestClient c = client;
        if (c == null) {
            synchronized (this) {
                if (client == null) {
                    SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
                    factory.setConnectTimeout(Duration.ofSeconds(15));
                    factory.setReadTimeout(Duration.ofSeconds(props.getTimeoutSeconds()));
                    client = RestClient.builder().baseUrl(props.getBaseUrl()).requestFactory(factory).build();
                }
                c = client;
            }
        }
        return c;
    }
}
