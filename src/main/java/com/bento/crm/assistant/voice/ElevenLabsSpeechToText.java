package com.bento.crm.assistant.voice;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.time.Duration;

/**
 * ElevenLabs Scribe ({@code POST /v1/speech-to-text}). The key never leaves the server, and
 * neither the recording nor what was said is written to the log.
 */
@Slf4j
@Component
public class ElevenLabsSpeechToText implements SpeechToText {

    private final ElevenLabsProperties props;
    private final RestClient client;

    public ElevenLabsSpeechToText(ElevenLabsProperties props) {
        this.props = props;
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build());
        factory.setReadTimeout(Duration.ofSeconds(props.getTimeoutSeconds()));
        this.client = RestClient.builder().requestFactory(factory).build();
    }

    @Override
    public boolean configured() {
        return props.isConfigured();
    }

    @Override
    public String transcribe(byte[] pcm, String language) {
        if (!configured()) {
            throw new SpeechException("Speech-to-text is not set up on this server", false, null);
        }
        JsonNode answer;
        try {
            answer = client.post()
                    .uri(props.getBaseUrl() + "/v1/speech-to-text")
                    .contentType(MediaType.MULTIPART_FORM_DATA)
                    .header("xi-api-key", props.getApiKey().trim())
                    .body(form(pcm, language))
                    .retrieve()
                    .body(JsonNode.class);
        } catch (RestClientResponseException e) {
            String detail = e.getResponseBodyAsString();
            log.warn("ElevenLabs speech-to-text answered {}: {}", e.getStatusCode().value(),
                    detail.substring(0, Math.min(300, detail.length())));
            throw new SpeechException("The speech-to-text service answered " + e.getStatusCode().value(), false, e);
        } catch (RestClientException e) {
            boolean timeout = timedOut(e);
            log.warn("ElevenLabs speech-to-text {}: {}", timeout ? "timed out" : "failed", e.getMessage());
            throw new SpeechException(timeout ? "The speech-to-text service took too long to answer"
                    : "The speech-to-text service could not be reached", timeout, e);
        }
        if (answer == null || !answer.path("text").isTextual()) {
            throw new SpeechException("The speech-to-text service returned no text", false, null);
        }
        return answer.path("text").asText().trim();
    }

    private MultiValueMap<String, Object> form(byte[] pcm, String language) {
        MultiValueMap<String, Object> form = new LinkedMultiValueMap<>();
        form.add("model_id", props.getModel());
        form.add("file_format", "pcm_s16le_16");
        // Background noise and "euh" would only keep a command from matching.
        form.add("tag_audio_events", "false");
        form.add("no_verbatim", "true");
        boolean v3 = props.getModel().startsWith("scribe_v3");
        if (v3) form.add("numbers_format", "digits");
        if (language != null) {
            form.add("language_code", language);
            // French and English are mixed in one sentence here: the other one may be heard too.
            if (v3) form.add("secondary_language_codes", "fr".equals(language) ? "en" : "fr");
        }
        form.add("file", new ByteArrayResource(pcm) {
            @Override
            public String getFilename() {
                return "speech.pcm";
            }
        });
        return form;
    }

    private static boolean timedOut(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof HttpTimeoutException || t instanceof java.net.SocketTimeoutException) return true;
        }
        return false;
    }
}
