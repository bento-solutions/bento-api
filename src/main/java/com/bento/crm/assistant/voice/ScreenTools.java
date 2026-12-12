package com.bento.crm.assistant.voice;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Map;
import java.util.Set;

/**
 * Tools that act on the screen the person has open, carried out by their browser: fill fields,
 * choose options, tick boxes and press buttons; run one of the app's voice commands; open a page.
 * They change no data by themselves: the browser refuses buttons that save, send, delete or pay,
 * which stay with the person. Each returns the new screen.
 */
final class ScreenTools {

    private ScreenTools() {
    }

    static final String ACT = "screen_act";
    static final String COMMAND = "app_command";
    static final String OPEN = "open_page";
    static final Set<String> NAMES = Set.of(ACT, COMMAND, OPEN);

    static final Map<String, String> LABELS = Map.of(
            ACT, "Working on the screen",
            COMMAND, "Running a command",
            OPEN, "Opening the page");

    static ArrayNode definitions(ObjectMapper json) {
        ArrayNode out = json.createArrayNode();

        ObjectNode action = json.createObjectNode().put("type", "object");
        ObjectNode actionProps = action.putObject("properties");
        actionProps.putObject("do").put("type", "string")
                .put("description", "fill (type into a field), choose (pick an option of a choice), check (true/false for a tick box or switch), press (a button, tab or link)")
                .putArray("enum").add("fill").add("choose").add("check").add("press");
        actionProps.putObject("id").put("type", "string").put("description", "The item's id on the latest screen: f3, b2…");
        actionProps.putObject("value").put("type", "string")
                .put("description", "For fill: the text (dates YYYY-MM-DD, numbers like 1250.50). For choose: the option's text. For check: true or false.");
        action.putArray("required").add("do").add("id");

        ObjectNode act = tool(json, ACT, "Work the screen the person has open, by the ids of the latest screen: fill fields, choose options, "
                + "tick boxes and press buttons, in order. Buttons marked [locked] save, send, delete or pay: they are refused, the person "
                + "presses them. Returns what was done, what was refused and the new screen; ids change after every call.");
        ObjectNode actParams = params(act);
        ObjectNode actions = actParams.with("properties").putObject("actions").put("type", "array");
        actions.set("items", action);
        actParams.withArray("required").add("actions");
        out.add(act);

        ObjectNode command = tool(json, COMMAND, "Run one of the app's own voice commands, from the list given with the first request "
                + "(\"…\" marks a value to fill in), e.g. \"create invoice for ABCD\", which opens and starts that form. Commands that save "
                + "ask the person to confirm on screen. Returns the new screen.");
        ObjectNode commandParams = params(command);
        commandParams.with("properties").putObject("sentence").put("type", "string").put("description", "The command, worded as listed, values filled in");
        commandParams.withArray("required").add("sentence");
        out.add(command);

        ObjectNode open = tool(json, OPEN, "Open a page of the app by its id from the page list. Returns the new screen.");
        ObjectNode openParams = params(open);
        openParams.with("properties").putObject("id").put("type", "string").put("description", "The page id, e.g. nav.crm.leads");
        openParams.withArray("required").add("id");
        out.add(open);
        return out;
    }

    private static ObjectNode tool(ObjectMapper json, String name, String description) {
        ObjectNode t = json.createObjectNode().put("type", "function");
        ObjectNode f = t.putObject("function");
        f.put("name", name);
        f.put("description", description);
        f.putObject("parameters").put("type", "object").putObject("properties");
        return t;
    }

    private static ObjectNode params(ObjectNode tool) {
        return (ObjectNode) tool.get("function").get("parameters");
    }
}
