package com.bento.crm.assistant.voice;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The model's final text, split into what the person sees and the three things the app acts on:
 * a proposal to confirm (only write tools count), a page to open (only one the app offered), and
 * a sentence of the app's own voice commands to run on screen (the app checks it again).
 */
public record VoiceReply(String text, Proposal proposal, String open, String run) {

    public record Proposal(String summary, List<String> tools) {
    }

    private static final Pattern PROPOSAL = Pattern.compile("<proposal>([\\s\\S]*?)</proposal>", Pattern.CASE_INSENSITIVE);
    private static final Pattern OPEN = Pattern.compile("<open>\\s*([A-Za-z0-9._-]{1,80})\\s*</open>", Pattern.CASE_INSENSITIVE);
    private static final Pattern OPEN_ALL = Pattern.compile("<open>[\\s\\S]*?</open>", Pattern.CASE_INSENSITIVE);
    private static final Pattern DO = Pattern.compile("<do>([\\s\\S]{1,600}?)</do>", Pattern.CASE_INSENSITIVE);
    private static final Pattern DO_ALL = Pattern.compile("<do>[\\s\\S]*?</do>", Pattern.CASE_INSENSITIVE);
    private static final Pattern MARKDOWN = Pattern.compile("\\*\\*|__|`");

    public static VoiceReply parse(String raw, Collection<String> pageIds, ObjectMapper json) {
        String text = raw == null ? "" : raw;
        Matcher open = OPEN.matcher(text);
        String page = open.find() && pageIds.contains(open.group(1)) ? open.group(1) : null;
        Matcher run = DO.matcher(text);
        String sentence = run.find() ? run.group(1).replaceAll("\\s+", " ").trim() : null;
        text = DO_ALL.matcher(OPEN_ALL.matcher(text).replaceAll("")).replaceAll("");

        Proposal proposal = null;
        Matcher p = PROPOSAL.matcher(text);
        if (p.find()) {
            proposal = proposal(p.group(1), json);
            text = PROPOSAL.matcher(text).replaceAll("");
        }
        text = MARKDOWN.matcher(text).replaceAll("").trim();
        if (proposal != null) {
            // A change to confirm comes alone: no page or screen action alongside it.
            return new VoiceReply(text.isEmpty() ? proposal.summary() : text, proposal, null, null);
        }
        return new VoiceReply(text, null, page, sentence == null || sentence.isEmpty() ? null : sentence);
    }

    /** A proposal naming no known write tool, or malformed, is dropped: nothing can be confirmed. */
    private static Proposal proposal(String body, ObjectMapper json) {
        JsonNode data;
        try {
            data = json.readTree(body.trim());
        } catch (Exception e) {
            return null;
        }
        String summary = data.path("summary").asText("").trim();
        Set<String> tools = new LinkedHashSet<>();
        for (JsonNode t : data.path("tools")) {
            String name = t.asText("").trim();
            if (name.contains("__")) {
                name = name.substring(name.lastIndexOf("__") + 2);
            }
            if (VoiceTools.WRITE.contains(name)) {
                tools.add(name);
            }
        }
        if (summary.isEmpty() || tools.isEmpty()) {
            return null;
        }
        return new Proposal(summary.length() > 2000 ? summary.substring(0, 2000) : summary, new ArrayList<>(tools));
    }
}
