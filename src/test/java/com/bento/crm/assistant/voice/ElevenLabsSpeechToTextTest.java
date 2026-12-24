package com.bento.crm.assistant.voice;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/** The request sent to ElevenLabs and how its answers are read, against a local stand-in. */
class ElevenLabsSpeechToTextTest {

    private HttpServer server;
    private final ElevenLabsProperties props = new ElevenLabsProperties();
    private volatile String path;
    private volatile String key;
    private volatile String body;
    private volatile int status = 200;
    private volatile String answer = "{\"language_code\":\"fr\",\"text\":\" Ouvre les clients. \",\"words\":[]}";
    private volatile long delayMs;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r);
            t.setDaemon(true);
            return t;
        }));
        server.createContext("/", exchange -> {
            path = exchange.getRequestMethod() + " " + exchange.getRequestURI();
            key = exchange.getRequestHeaders().getFirst("xi-api-key");
            body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.ISO_8859_1);
            try {
                Thread.sleep(delayMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            byte[] out = answer.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.start();
        props.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        props.setApiKey("stub");
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void sendsTheRecordingWithTheLanguageHint() {
        String said = new ElevenLabsSpeechToText(props).transcribe("RAWPCM".getBytes(StandardCharsets.US_ASCII), "fr");
        assertThat(said).isEqualTo("Ouvre les clients.");
        assertThat(path).isEqualTo("POST /v1/speech-to-text");
        assertThat(key).isEqualTo("stub");
        assertThat(field("model_id")).isEqualTo("scribe_v3");
        assertThat(field("file_format")).isEqualTo("pcm_s16le_16");
        assertThat(field("language_code")).isEqualTo("fr");
        assertThat(field("secondary_language_codes")).isEqualTo("en");
        assertThat(field("numbers_format")).isEqualTo("digits");
        assertThat(field("file")).isEqualTo("RAWPCM");
        assertThat(body).contains("filename=\"speech.pcm\"");
    }

    @Test
    void withoutAHintTheLanguageIsDetected_andOlderModelsGetOnlyWhatTheyAccept() {
        props.setModel("scribe_v2");
        new ElevenLabsSpeechToText(props).transcribe(new byte[10], null);
        assertThat(body).contains("scribe_v2").doesNotContain("language_code", "numbers_format");
    }

    @Test
    void aRefusalIsAnErrorThatDoesNotRepeatTheProvidersWords() {
        status = 401;
        answer = "{\"detail\":{\"status\":\"invalid_api_key\"}}";
        SpeechToText.SpeechException e = failure();
        assertThat(e.isTimeout()).isFalse();
        assertThat(e.getMessage()).isEqualTo("The speech-to-text service answered 401");
    }

    @Test
    void anAnswerWithoutTextIsAnError() {
        answer = "{}";
        assertThat(failure().getMessage()).contains("no text");
    }

    @Test
    void aSlowAnswerIsATimeout() {
        props.setTimeoutSeconds(1);
        delayMs = 3000;
        assertThat(failure().isTimeout()).isTrue();
    }

    @Test
    void anUnreachableServiceIsAnError() {
        server.stop(0);
        SpeechToText.SpeechException e = failure();
        assertThat(e.isTimeout()).isFalse();
        assertThat(e.getMessage()).contains("could not be reached");
    }

    private SpeechToText.SpeechException failure() {
        return catchThrowableOfType(SpeechToText.SpeechException.class,
                () -> new ElevenLabsSpeechToText(props).transcribe(new byte[10], "en"));
    }

    /** The value of one part of the multipart body. */
    private String field(String name) {
        for (String part : body.split("\r\n--|^--")) {
            int blank = part.indexOf("\r\n\r\n");
            if (blank > 0 && part.substring(0, blank).contains("name=\"" + name + "\"")) return part.substring(blank + 4);
        }
        return null;
    }
}
