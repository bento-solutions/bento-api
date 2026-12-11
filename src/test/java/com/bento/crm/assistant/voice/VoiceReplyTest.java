package com.bento.crm.assistant.voice;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** What the app acts on in the model's reply: only real write tools, offered pages, one screen sentence. */
class VoiceReplyTest {

    private final ObjectMapper json = new ObjectMapper();

    @Test
    void aProposalNamesOnlyWriteTools_andItsTagIsNotShown() {
        VoiceReply r = VoiceReply.parse("Create the task **Call Atlas** due 2026-12-12.\n"
                + "<proposal>{\"summary\": \"Create task Call Atlas\", \"tools\": [\"tasks_create\", \"invoices_list\", \"mcp__bento__crm_update_partner\"]}</proposal>",
                Set.of(), json);
        assertThat(r.text()).isEqualTo("Create the task Call Atlas due 2026-12-12.");
        assertThat(r.proposal().tools()).containsExactly("tasks_create", "crm_update_partner");
        assertThat(r.open()).isNull();
    }

    @Test
    void aProposalWithNoWriteToolOrNoSummaryCannotBeConfirmed() {
        assertThat(VoiceReply.parse("x <proposal>{\"summary\": \"s\", \"tools\": [\"invoices_list\"]}</proposal>", Set.of(), json).proposal()).isNull();
        assertThat(VoiceReply.parse("x <proposal>{\"summary\": \"s\", \"tools\": [\"delete_everything\"]}</proposal>", Set.of(), json).proposal()).isNull();
        assertThat(VoiceReply.parse("x <proposal>{\"tools\": [\"tasks_create\"]}</proposal>", Set.of(), json).proposal()).isNull();
        assertThat(VoiceReply.parse("x <proposal>not json</proposal>", Set.of(), json).proposal()).isNull();
    }

    @Test
    void opensOnlyAnOfferedPage_andHandsOverTheScreenSentence() {
        VoiceReply r = VoiceReply.parse("Opening the CRM. <open>nav.crm.leads</open>", Set.of("nav.crm.leads"), json);
        assertThat(r.open()).isEqualTo("nav.crm.leads");
        assertThat(r.text()).isEqualTo("Opening the CRM.");
        assertThat(VoiceReply.parse("x <open>nav.settings.users</open>", Set.of("nav.crm.leads"), json).open()).isNull();

        VoiceReply run = VoiceReply.parse("New invoice for ABCD. <do>create invoice for ABCD then add line consulting quantity 2 at 1000</do>", Set.of(), json);
        assertThat(run.run()).isEqualTo("create invoice for ABCD then add line consulting quantity 2 at 1000");
        assertThat(run.text()).isEqualTo("New invoice for ABCD.");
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
