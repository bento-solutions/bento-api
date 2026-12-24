package com.bento.crm.assistant.voice;

import com.bento.crm.assistant.voice.VoiceAssistantService.Access;
import com.bento.crm.assistant.voice.VoiceAssistantService.Caller;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;

/** Push-to-talk recordings turned into text, for the people who may use the voice assistant. Nothing is stored. */
@Service
@RequiredArgsConstructor
public class VoiceTranscription {

    /** The provider takes nothing shorter than a tenth of a second. */
    private static final int MIN_BYTES = SpeechToText.BYTES_PER_SECOND / 10;

    private final SpeechToText speech;
    private final ElevenLabsProperties props;
    private final VoiceAssistantService assistant;

    /** Whether this person's recordings can be sent here. Does not depend on the assistant's chat model. */
    public boolean available(Caller caller) {
        return speech.configured() && assistant.permission(caller) == Access.READY;
    }

    public String transcribe(Caller caller, MultipartFile recording, String language) throws IOException {
        if (!speech.configured()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Speech-to-text is not set up on this server");
        }
        VoiceAssistantService.require(assistant.permission(caller));
        if (recording.getSize() > (long) props.getMaxSeconds() * SpeechToText.BYTES_PER_SECOND) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE,
                    "The recording is too long (at most " + props.getMaxSeconds() + " seconds)");
        }
        if (recording.getSize() < MIN_BYTES || recording.getSize() % 2 != 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "The recording is empty or not 16-bit PCM audio");
        }
        try {
            return speech.transcribe(recording.getBytes(), "fr".equals(language) || "en".equals(language) ? language : null);
        } catch (SpeechToText.SpeechException e) {
            throw new ResponseStatusException(e.isTimeout() ? HttpStatus.GATEWAY_TIMEOUT : HttpStatus.BAD_GATEWAY, e.getMessage(), e);
        }
    }
}
