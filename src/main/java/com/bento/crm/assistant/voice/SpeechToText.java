package com.bento.crm.assistant.voice;

/**
 * Turns a push-to-talk recording into text. Optional: when it is not configured, or fails, the
 * browser transcribes the recording itself.
 */
public interface SpeechToText {

    /** Recordings are 16-bit little-endian mono PCM at this rate. */
    int SAMPLE_RATE = 16_000;
    int BYTES_PER_SECOND = SAMPLE_RATE * 2;

    boolean configured();

    /**
     * @param language "en" or "fr", the language most likely spoken; null lets the provider detect it
     * @return what was said; empty when nothing was
     * @throws SpeechException when the provider cannot be reached, is too slow or refuses the request
     */
    String transcribe(byte[] pcm, String language);

    class SpeechException extends RuntimeException {
        private final boolean timeout;

        public SpeechException(String message, boolean timeout, Throwable cause) {
            super(message, cause);
            this.timeout = timeout;
        }

        public boolean isTimeout() {
            return timeout;
        }
    }
}
