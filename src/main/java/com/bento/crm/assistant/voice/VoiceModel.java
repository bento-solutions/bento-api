package com.bento.crm.assistant.voice;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;

/**
 * One call to the model behind the voice assistant, in the OpenAI chat-completions format:
 * the conversation so far and the tools it may call, in; the completion (with {@code choices}
 * and {@code usage}), out. An interface so tests can script the model.
 */
public interface VoiceModel {

    boolean configured();

    String modelName();

    /** @throws VoiceModelException when the provider cannot be reached or refuses the request */
    JsonNode complete(ArrayNode messages, ArrayNode tools);

    class VoiceModelException extends RuntimeException {
        public VoiceModelException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
