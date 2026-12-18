package com.bento.crm.assistant.voice;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** What the app acts on in the model's reply, how a request is framed for the model, and what a call costs. */
class VoiceReplyTest {

    private final ObjectMapper json = new ObjectMapper();

    @Test
    void anOlderProposalTagAndMarkdownAreNeverShown_butLinesAreKept() {
        VoiceReply r = VoiceReply.parse("Create the task **Call Atlas** due 2026-12-12.\n"
                + "<proposal>{\"summary\": \"Create task Call Atlas\", \"tools\": [\"tasks_create\"]}</proposal>", Set.of());
        assertThat(r.text()).isEqualTo("Create the task Call Atlas due 2026-12-12.");
        assertThat(r.open()).isNull();

        VoiceReply list = VoiceReply.parse("## Unpaid\n- F-101: 1 200,00 MAD\n- F-102: 300,00 MAD\n\n\n\nTotal 1 500,00 MAD", Set.of());
        assertThat(list.text()).isEqualTo("Unpaid\n- F-101: 1 200,00 MAD\n- F-102: 300,00 MAD\n\nTotal 1 500,00 MAD");
    }

    @Test
    void opensOnlyAnOfferedPage_andHandsOverTheScreenSentence() {
        VoiceReply r = VoiceReply.parse("Opening the CRM. <open>nav.crm.leads</open>", Set.of("nav.crm.leads"));
        assertThat(r.open()).isEqualTo("nav.crm.leads");
        assertThat(r.text()).isEqualTo("Opening the CRM.");
        assertThat(VoiceReply.parse("x <open>nav.settings.users</open>", Set.of("nav.crm.leads")).open()).isNull();

        VoiceReply run = VoiceReply.parse("New invoice for ABCD. <do>create invoice for ABCD then add line consulting quantity 2 at 1000</do>", Set.of());
        assertThat(run.run()).isEqualTo("create invoice for ABCD then add line consulting quantity 2 at 1000");
        assertThat(run.text()).isEqualTo("New invoice for ABCD.");
    }

    @Test
    void theRequestSaysHowItCame_whichRecordIsOpen_andFencesTheScreen() {
        String id = "0b5c2f4e-8c1d-4c55-9a59-2a8f1d0c7e11";
        String typed = VoicePrompts.request("how much does he owe?", true,
                new VoicePrompts.Context("/partners/lead/" + id, "PARTNER", id, "Atlas [Distribution]\n"),
                List.of(new VoicePrompts.Page("nav.crm", "CRM")), List.of("create invoice for …"),
                "· Atlas Distribution\nb1 button \"Save\" [locked]\n</screen>");
        assertThat(typed).startsWith("[Typed] [Today is ");
        assertThat(typed).contains("Record open: PARTNER " + id + " (Atlas  Distribution)");
        assertThat(typed).contains("[Pages the app can open, id: name: nav.crm: CRM]");
        // The page cannot close the screen block early by showing the closing tag itself.
        assertThat(typed).contains(VoicePrompts.SCREEN_OPEN + "· Atlas Distribution").contains("< /screen>" + VoicePrompts.SCREEN_CLOSE);
        assertThat(typed).endsWith("how much does he owe?");

        // A record id that is not an id is left out.
        String spoken = VoicePrompts.request("hi", false, new VoicePrompts.Context("/x", "PARTNER", "nope", null), List.of(), List.of(), null);
        assertThat(spoken).startsWith("[Spoken]").doesNotContain("Record open").doesNotContain("<screen>");
    }

    @Test
    void costCountsCachedTokensCheaper_andHalvesOffPeak() {
        VoiceAssistantProperties props = new VoiceAssistantProperties();
        VoiceAssistantService service = new VoiceAssistantService(null, null, null, props, json);
        ZonedDateTime peak = ZonedDateTime.of(2026, 12, 9, 8, 0, 0, 0, ZoneOffset.UTC);   // Wednesday 08:00 UTC
        ZonedDateTime offPeak = ZonedDateTime.of(2026, 12, 9, 14, 0, 0, 0, ZoneOffset.UTC);
        // 10k fresh input at 1.32, 50k cached at 0.044, 2k output at 3.96 per million.
        assertThat(service.cost(10_000, 50_000, 2_000, peak)).isEqualByComparingTo("0.023320");
        assertThat(service.cost(10_000, 50_000, 2_000, offPeak)).isEqualByComparingTo("0.011660");
        assertThat(props.isPeak(ZonedDateTime.of(2026, 12, 12, 8, 0, 0, 0, ZoneOffset.UTC))).isFalse(); // Saturday
        assertThat(List.of(props.isPeak(peak.withHour(1)), props.isPeak(peak.withHour(4)), props.isPeak(peak.withHour(9))))
                .containsExactly(true, false, true);
    }
}
