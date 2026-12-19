package com.bento.crm.assistant.voice;

import com.bento.crm.common.model.UserRole;
import com.bento.crm.support.IntegrationTestBase;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.ResultActions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** POST /assistant/voice/transcribe: who may use it, what it accepts, and what it answers when the provider fails. */
class VoiceTranscriptionTest extends IntegrationTestBase {

    private static final int SECOND = SpeechToText.BYTES_PER_SECOND;

    @MockitoBean
    private ElevenLabsSpeechToText speech;
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void notConfigured_theStatusSaysSoAndTheEndpointIsOff() throws Exception {
        String admin = readyUser();
        assertThat(myStatus(admin).path("transcription").asBoolean(true)).isFalse();
        send(admin, 2 * SECOND, "en").andExpect(status().isServiceUnavailable());
        verify(speech, never()).transcribe(any(), any());
    }

    @Test
    void configured_theRecordingComesBackAsText() throws Exception {
        when(speech.configured()).thenReturn(true);
        when(speech.transcribe(any(), eq("fr"))).thenReturn("Ouvre les clients.");
        when(speech.transcribe(any(), isNull())).thenReturn("");
        String admin = readyUser();
        // The chat model has no key in this test: transcription does not need it.
        assertThat(myStatus(admin).path("access").asText()).isEqualTo("NOT_SET_UP");
        assertThat(myStatus(admin).path("transcription").asBoolean()).isTrue();
        send(admin, 2 * SECOND, "fr").andExpect(status().isOk()).andExpect(jsonPath("$.text").value("Ouvre les clients."));
        // Any other hint is dropped, and silence is an empty text rather than an error.
        send(admin, 2 * SECOND, "ar").andExpect(status().isOk()).andExpect(jsonPath("$.text").value(""));
    }

    @Test
    void onlyForThePeopleWhoMayUseTheVoiceAssistant() throws Exception {
        when(speech.configured()).thenReturn(true);
        String admin = signUpAndLogin();
        assertThat(myStatus(admin).path("transcription").asBoolean(true)).isFalse();
        send(admin, SECOND, "en").andExpect(status().isForbidden());

        allow(admin, 30);
        String sales = tokenForNewUser(orgIdOf(admin), UserRole.SALESPERSON);
        assertThat(myStatus(sales).path("transcription").asBoolean(true)).isFalse();
        send(sales, SECOND, "en").andExpect(status().isForbidden());

        allow(admin, 0);
        send(admin, SECOND, "en").andExpect(status().isPaymentRequired());
        mockMvc.perform(multipart("/assistant/voice/transcribe").file(recording(SECOND))).andExpect(status().isUnauthorized());
        verify(speech, never()).transcribe(any(), any());
    }

    @Test
    void aRecordingOverAMinuteOrNotAudioIsRefusedWithoutCallingTheProvider() throws Exception {
        when(speech.configured()).thenReturn(true);
        String admin = readyUser();
        send(admin, 60 * SECOND + 2, "en").andExpect(status().isPayloadTooLarge());
        send(admin, 0, "en").andExpect(status().isBadRequest());
        send(admin, SECOND + 1, "en").andExpect(status().isBadRequest());
        verify(speech, never()).transcribe(any(), any());
        when(speech.transcribe(any(), any())).thenReturn("ok");
        send(admin, 60 * SECOND, "en").andExpect(status().isOk());
    }

    @Test
    void aProviderFailureIsABadGateway_andATimeoutAGatewayTimeout() throws Exception {
        when(speech.configured()).thenReturn(true);
        String admin = readyUser();
        when(speech.transcribe(any(), any()))
                .thenThrow(new SpeechToText.SpeechException("The speech-to-text service answered 401", false, null));
        send(admin, SECOND, "en").andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.detail").value("The speech-to-text service answered 401"));
        org.mockito.Mockito.doThrow(new SpeechToText.SpeechException("too slow", true, null)).when(speech).transcribe(any(), any());
        send(admin, SECOND, "en").andExpect(status().isGatewayTimeout());
    }

    private static MockMultipartFile recording(int bytes) {
        return new MockMultipartFile("file", "speech.pcm", "application/octet-stream", new byte[bytes]);
    }

    private ResultActions send(String token, int bytes, String language) throws Exception {
        return mockMvc.perform(multipart("/assistant/voice/transcribe").file(recording(bytes))
                .param("language", language).header("Authorization", "Bearer " + token));
    }

    private JsonNode myStatus(String token) throws Exception {
        return json.readTree(mockMvc.perform(get("/assistant/voice/status").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    private String readyUser() throws Exception {
        String admin = signUpAndLogin();
        allow(admin, 30);
        return admin;
    }

    private void allow(String admin, int budget) throws Exception {
        mockMvc.perform(put("/assistant/voice/settings").header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"enabled\": true, \"monthlyBudgetUsd\": " + budget + ", \"userIds\": [\"" + userIdOf(admin) + "\"]}"))
                .andExpect(status().isOk());
    }
}
