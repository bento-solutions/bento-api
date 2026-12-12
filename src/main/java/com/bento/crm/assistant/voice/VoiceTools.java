package com.bento.crm.assistant.voice;

import com.bento.crm.apitoken.security.ApiTokenPrincipal;
import com.bento.crm.mcp.BentoBankTools;
import com.bento.crm.mcp.BentoBusinessTools;
import com.bento.crm.mcp.BentoMcpTools;
import com.bento.crm.mcp.McpCaller;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.modelcontextprotocol.common.McpTransportContext;
import lombok.extern.slf4j.Slf4j;
import org.springaicommunity.mcp.annotation.McpTool;
import org.springaicommunity.mcp.annotation.McpToolParam;
import org.springframework.stereotype.Component;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The Bento tools the voice assistant may call: the same methods the MCP server exposes to AI
 * agents, described to the model from their {@link McpTool} annotations and run as the signed-in
 * user. Each call goes through the tool's own checks and {@code McpRunner}, so the user's role
 * limits what it can read and change exactly as it does for an API token.
 *
 * <p>Nothing here deletes, pays, emails or files taxes: the catalogue has no such tool.
 */
@Slf4j
@Component
public class VoiceTools {

    /** Tools that only read: available on every request. */
    public static final Set<String> READ = Set.of(
            "crm_search_partners", "crm_get_partner",
            "invoices_list", "invoices_get", "invoices_aging",
            "files_list", "tasks_list",
            "payroll_list_employees", "payroll_list_runs", "payroll_compute",
            "ledger_trial_balance", "ledger_vat_summary", "cash_plan",
            "whatsapp_account_status", "whatsapp_list_conversations", "whatsapp_get_conversation",
            "whatsapp_get_message_status",
            "bank_list_accounts", "bank_read_statement", "bank_unmatched_lines");

    /** Tools that change data: available only after the person confirmed a proposal naming them. */
    public static final Set<String> WRITE = Set.of(
            "crm_create_partner", "crm_update_partner",
            "invoices_create_customer_invoice", "invoices_create_vendor_bill",
            "files_attach", "tasks_create", "tasks_update", "payroll_save_run",
            "whatsapp_send_message", "whatsapp_cancel_message",
            "bank_import_statement", "bank_match_lines");

    /** Shown in the voice bar while a tool runs. */
    static final Map<String, String> LABELS = Map.ofEntries(
            Map.entry("crm_search_partners", "Looking up contacts"),
            Map.entry("crm_get_partner", "Opening the contact"),
            Map.entry("invoices_list", "Looking through invoices"),
            Map.entry("invoices_get", "Opening the invoice"),
            Map.entry("invoices_aging", "Checking what is owed"),
            Map.entry("files_list", "Checking attachments"),
            Map.entry("tasks_list", "Looking through tasks"),
            Map.entry("payroll_list_employees", "Reading the employees"),
            Map.entry("payroll_list_runs", "Reading payroll runs"),
            Map.entry("payroll_compute", "Computing payroll"),
            Map.entry("ledger_trial_balance", "Reading the ledger"),
            Map.entry("ledger_vat_summary", "Computing VAT"),
            Map.entry("cash_plan", "Reading the cash plan"),
            Map.entry("crm_create_partner", "Creating the contact"),
            Map.entry("crm_update_partner", "Updating the contact"),
            Map.entry("invoices_create_customer_invoice", "Creating the invoice"),
            Map.entry("invoices_create_vendor_bill", "Booking the vendor bill"),
            Map.entry("files_attach", "Attaching the file"),
            Map.entry("tasks_create", "Creating the task"),
            Map.entry("tasks_update", "Updating the task"),
            Map.entry("payroll_save_run", "Saving the payroll run"),
            Map.entry("bank_list_accounts", "Reading the bank accounts"),
            Map.entry("bank_read_statement", "Reading the statement"),
            Map.entry("bank_unmatched_lines", "Finding what each line pays"),
            Map.entry("bank_import_statement", "Importing the statement"),
            Map.entry("bank_match_lines", "Matching the lines"));

    /** A tool's answer longer than this is cut: the model needs the gist, not megabytes. */
    static final int MAX_RESULT_CHARS = 24_000;

    private record Param(String name, String description, boolean required, Type type) {
    }

    private record Tool(String name, String description, Object bean, Method method, List<Param> params,
                        ObjectNode definition) {
    }

    private final ObjectMapper objectMapper;
    private final Map<String, Tool> tools = new LinkedHashMap<>();

    public VoiceTools(BentoMcpTools whatsAppAndCrm, BentoBusinessTools business, BentoBankTools bank, ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
        for (Object bean : List.of(whatsAppAndCrm, business, bank)) {
            for (Method method : bean.getClass().getMethods()) {
                McpTool annotation = method.getAnnotation(McpTool.class);
                if (annotation == null || !(READ.contains(annotation.name()) || WRITE.contains(annotation.name()))) {
                    continue;
                }
                tools.put(annotation.name(), describe(annotation, bean, method));
            }
        }
        List<String> missing = new ArrayList<>();
        READ.forEach(n -> { if (!tools.containsKey(n)) missing.add(n); });
        WRITE.forEach(n -> { if (!tools.containsKey(n)) missing.add(n); });
        if (!missing.isEmpty()) {
            throw new IllegalStateException("Voice assistant tools not found: " + missing);
        }
    }

    public static String label(String tool) {
        return LABELS.getOrDefault(tool, "Working");
    }

    /** The tool definitions, in the chat-completions {@code tools} format, for these names. */
    public ArrayNode definitions(Collection<String> names) {
        ArrayNode out = objectMapper.createArrayNode();
        tools.values().stream().filter(t -> names.contains(t.name())).forEach(t -> out.add(t.definition().deepCopy()));
        return out;
    }

    public record Result(String content, boolean ok) {
    }

    /**
     * Runs one tool as {@code caller}. Failures come back as text the model can read and relay
     * (the tool's own message: "not found", "not allowed", "already booked"…), never as an exception.
     */
    public Result call(String name, String argumentsJson, ApiTokenPrincipal caller) {
        Tool tool = tools.get(name);
        if (tool == null) {
            return new Result("Error: there is no tool called " + name, false);
        }
        JsonNode args;
        try {
            args = argumentsJson == null || argumentsJson.isBlank() ? objectMapper.createObjectNode() : objectMapper.readTree(argumentsJson);
        } catch (Exception e) {
            return new Result("Error: the arguments were not valid JSON", false);
        }
        Object[] values = new Object[tool.method().getParameterCount()];
        Parameter[] parameters = tool.method().getParameters();
        int next = 0;
        for (int i = 0; i < parameters.length; i++) {
            if (parameters[i].getType() == McpTransportContext.class) {
                values[i] = McpTransportContext.create(Map.of(McpCaller.CONTEXT_KEY, caller));
                continue;
            }
            Param param = tool.params().get(next++);
            JsonNode value = args.get(param.name());
            if (value == null || value.isNull()) {
                if (param.required()) {
                    return new Result("Error: " + param.name() + " is required", false);
                }
                continue;
            }
            try {
                JavaType type = objectMapper.getTypeFactory().constructType(param.type());
                values[i] = objectMapper.convertValue(value, type);
            } catch (IllegalArgumentException e) {
                return new Result("Error: " + param.name() + " has the wrong type", false);
            }
        }
        try {
            Object out = tool.method().invoke(tool.bean(), values);
            String json = objectMapper.writeValueAsString(out);
            return new Result(json.length() > MAX_RESULT_CHARS ? json.substring(0, MAX_RESULT_CHARS) + "…(cut)" : json, true);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof McpCaller.McpToolException) {
                return new Result("Error: " + cause.getMessage(), false);
            }
            log.warn("Voice assistant tool {} failed", name, cause);
            return new Result("Error: Bento could not do this (" + (cause == null ? "unknown" : cause.getClass().getSimpleName()) + ")", false);
        } catch (Exception e) {
            log.warn("Voice assistant tool {} could not be called", name, e);
            return new Result("Error: Bento could not do this", false);
        }
    }

    private Tool describe(McpTool annotation, Object bean, Method method) {
        List<Param> params = new ArrayList<>();
        ObjectNode properties = objectMapper.createObjectNode();
        ArrayNode required = objectMapper.createArrayNode();
        for (Parameter p : method.getParameters()) {
            if (p.getType() == McpTransportContext.class) {
                continue;
            }
            McpToolParam meta = p.getAnnotation(McpToolParam.class);
            if (!p.isNamePresent()) {
                throw new IllegalStateException("Compile with -parameters: " + method);
            }
            boolean isRequired = meta == null || meta.required();
            String description = meta == null ? "" : meta.description();
            params.add(new Param(p.getName(), description, isRequired, p.getParameterizedType()));
            ObjectNode schema = schema(p.getParameterizedType());
            if (!description.isBlank()) {
                schema.put("description", description);
            }
            properties.set(p.getName(), schema);
            if (isRequired) {
                required.add(p.getName());
            }
        }
        ObjectNode parameters = objectMapper.createObjectNode();
        parameters.put("type", "object");
        parameters.set("properties", properties);
        parameters.set("required", required);
        ObjectNode function = objectMapper.createObjectNode();
        function.put("name", annotation.name());
        function.put("description", annotation.description());
        function.set("parameters", parameters);
        ObjectNode definition = objectMapper.createObjectNode();
        definition.put("type", "function");
        definition.set("function", function);
        return new Tool(annotation.name(), annotation.description(), bean, method, params, definition);
    }

    /** JSON schema of a tool parameter: the few types the tools use. */
    private ObjectNode schema(Type type) {
        ObjectNode s = objectMapper.createObjectNode();
        if (type instanceof ParameterizedType pt && pt.getRawType() instanceof Class<?> raw && Collection.class.isAssignableFrom(raw)) {
            s.put("type", "array");
            s.set("items", schema(pt.getActualTypeArguments()[0]));
            return s;
        }
        Class<?> c = type instanceof Class<?> k ? k : Object.class;
        if (c == String.class) {
            s.put("type", "string");
        } else if (c == Integer.class || c == int.class || c == Long.class || c == long.class) {
            s.put("type", "integer");
        } else if (c == Boolean.class || c == boolean.class) {
            s.put("type", "boolean");
        } else if (c == BigDecimal.class || c == Double.class || c == double.class) {
            s.put("type", "number");
        } else if (c.isRecord()) {
            s.put("type", "object");
            ObjectNode props = objectMapper.createObjectNode();
            for (RecordComponent rc : c.getRecordComponents()) {
                props.set(rc.getName(), schema(rc.getGenericType()));
            }
            s.set("properties", props);
        } else {
            s.put("type", "string");
        }
        return s;
    }
}
