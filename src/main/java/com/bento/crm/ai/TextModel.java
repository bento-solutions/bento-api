package com.bento.crm.ai;

/**
 * A model that reads text and answers with a JSON object: the server's chat model (DeepSeek by
 * default). It cannot look at a picture, so it reads documents through the text they carry
 * ({@link FileText}); pictures and scans need Claude.
 */
public interface TextModel {

    boolean configured();

    String modelName();

    /**
     * @param cut the answer stopped at the length limit, so the JSON is incomplete
     */
    record Answer(String json, boolean cut, long inputTokens, long outputTokens) {}

    /** @throws ClaudeClient.AiException when the provider cannot be reached or refuses the request */
    Answer json(String system, String user);
}
