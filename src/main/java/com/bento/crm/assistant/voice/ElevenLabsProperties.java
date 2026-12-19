package com.bento.crm.assistant.voice;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * {@code app.ai.elevenlabs}: speech-to-text for the voice bar. With no API key it stays off and
 * the browser transcribes recordings itself.
 */
@Data
@Component
@ConfigurationProperties(prefix = "app.ai.elevenlabs")
public class ElevenLabsProperties {

    @lombok.ToString.Exclude
    private String apiKey;
    private String baseUrl = "https://api.elevenlabs.io";
    private String model = "scribe_v3";
    /** Someone is waiting in front of the voice bar, and the browser can take over: give up early. */
    private int timeoutSeconds = 15;
    /** The longest recording accepted. */
    private int maxSeconds = 60;

    public boolean isConfigured() {
        return apiKey != null && !apiKey.isBlank();
    }
}
