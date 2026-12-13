package com.bento.crm.assistant.voice;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Collection;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The model's final text, split into what the person sees and the two things the app acts on:
 * a page to open (only one the app offered) and a sentence of the app's own voice commands to run
 * on screen (the app checks it again). A change to confirm is not written in the text: it is the
 * list of write calls the model queued while answering ({@link Proposal}).
 */
public record VoiceReply(String text, String open, String run) {

    /** One change waiting for the person's confirmation: the tool and the exact arguments it will get. */
    public record Call(String tool, JsonNode arguments) {
    }

    /**
     * What the person confirms: a description and the calls behind it, in order. Bento runs exactly
     * these calls, so what is written is what was shown.
     */
    public record Proposal(String summary, List<Call> calls) {
        public List<String> tools() {
            return calls.stream().map(Call::tool).distinct().toList();
        }
    }

    private static final Pattern PROPOSAL = Pattern.compile("<proposal>([\\s\\S]*?)</proposal>", Pattern.CASE_INSENSITIVE);
    private static final Pattern OPEN = Pattern.compile("<open>\\s*([A-Za-z0-9._-]{1,80})\\s*</open>", Pattern.CASE_INSENSITIVE);
    private static final Pattern OPEN_ALL = Pattern.compile("<open>[\\s\\S]*?</open>", Pattern.CASE_INSENSITIVE);
    private static final Pattern DO = Pattern.compile("<do>([\\s\\S]{1,600}?)</do>", Pattern.CASE_INSENSITIVE);
    private static final Pattern DO_ALL = Pattern.compile("<do>[\\s\\S]*?</do>", Pattern.CASE_INSENSITIVE);
    private static final Pattern MARKDOWN = Pattern.compile("\\*\\*|__|`|^#{1,6}\\s+", Pattern.MULTILINE);

    public static VoiceReply parse(String raw, Collection<String> pageIds) {
        String text = raw == null ? "" : raw;
        Matcher open = OPEN.matcher(text);
        String page = open.find() && pageIds.contains(open.group(1)) ? open.group(1) : null;
        Matcher run = DO.matcher(text);
        String sentence = run.find() ? run.group(1).replaceAll("\\s+", " ").trim() : null;
        text = DO_ALL.matcher(OPEN_ALL.matcher(text).replaceAll("")).replaceAll("");
        // A model taught the older format may still write the tag: it is never shown.
        text = PROPOSAL.matcher(text).replaceAll("");
        text = MARKDOWN.matcher(text).replaceAll("").replaceAll("\n{3,}", "\n\n").trim();
        return new VoiceReply(text, page, sentence == null || sentence.isEmpty() ? null : sentence);
    }

    /** The reply of a request that queued changes: they come alone, with no page or screen action alongside. */
    VoiceReply withoutScreenActions() {
        return new VoiceReply(text, null, null);
    }
}
