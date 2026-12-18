package com.bento.crm.assistant.voice;

import com.bento.crm.apitoken.security.ApiTokenPrincipal;
import com.bento.crm.mcp.BentoBankTools;
import com.bento.crm.mcp.BentoLedgerTools;
import com.bento.crm.mcp.BentoPurchaseTools;
import com.bento.crm.mcp.BentoSalesTools;
import com.bento.crm.mcp.BentoWorkTools;
import com.bento.crm.mcp.BentoBusinessTools;
import com.bento.crm.mcp.BentoContextTools;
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
            "bank_list_accounts", "bank_read_statement", "bank_unmatched_lines",
            "quotes_list", "delivery_notes_list", "expenses_list", "purchase_orders_list", "products_list", "ledger_income_statement", "ledger_balance_sheet", "cash_list", "assets_list", "tax_deadlines", "bank_search_lines", "deals_list", "missions_list", "tickets_list", "checklists_list", "drive_search", "automation_list",
            "crm_partner_overview", "crm_partner_statement", "files_read", "inbound_documents_list", "payments_list",
            "stock_levels", "campaigns_list");

    /** Tools that change data: available only after the person confirmed a proposal naming them. */
    public static final Set<String> WRITE = Set.of(
            "crm_create_partner", "crm_update_partner",
            "invoices_create_customer_invoice", "invoices_create_vendor_bill", "invoices_set_expense_account",
            "files_attach", "tasks_create", "tasks_update", "payroll_save_run",
            "whatsapp_send_message", "whatsapp_cancel_message",
            "bank_import_statement", "bank_match_lines",
            "quotes_create", "invoices_create_advance", "invoices_from_quote", "invoices_issue", "invoices_create_credit_note", "invoices_send_reminders", "invoices_create_recurring", "delivery_notes_create", "payments_record_received", "payments_record_to_supplier", "expenses_create", "expense_reports_create", "purchase_orders_create", "products_create", "products_update", "ledger_post_entry", "cash_record_entry", "assets_create", "assets_post_depreciation", "bank_ignore_line", "bank_unmatch_line", "bank_set_category", "deals_create", "deals_update", "deals_log_activity", "missions_create", "missions_update", "tickets_create", "tickets_reply", "tickets_close", "checklists_create", "checklists_check_item", "drive_create_folder", "drive_move_file", "automation_create", "automation_set_enabled",
            "crm_save_customer_card", "crm_add_contact", "crm_log_activity");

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
            Map.entry("invoices_set_expense_account", "Changing the expense account"),
            Map.entry("files_attach", "Attaching the file"),
            Map.entry("tasks_create", "Creating the task"),
            Map.entry("tasks_update", "Updating the task"),
            Map.entry("payroll_save_run", "Saving the payroll run"),
            Map.entry("bank_list_accounts", "Reading the bank accounts"),
            Map.entry("bank_read_statement", "Reading the statement"),
            Map.entry("bank_unmatched_lines", "Finding what each line pays"),
            Map.entry("bank_import_statement", "Importing the statement"),
            Map.entry("bank_match_lines", "Matching the lines"),
            Map.entry("quotes_list", "Looking up quotes"),
            Map.entry("delivery_notes_list", "Looking up delivery notes"),
            Map.entry("expenses_list", "Looking up expenses"),
            Map.entry("purchase_orders_list", "Looking up purchase orders"),
            Map.entry("products_list", "Looking up products"),
            Map.entry("ledger_income_statement", "Reading the income statement"),
            Map.entry("ledger_balance_sheet", "Reading the balance sheet"),
            Map.entry("cash_list", "Checking the cash register"),
            Map.entry("assets_list", "Listing fixed assets"),
            Map.entry("tax_deadlines", "Checking tax deadlines"),
            Map.entry("bank_search_lines", "Searching bank lines"),
            Map.entry("deals_list", "Looking up deals"),
            Map.entry("missions_list", "Looking up missions"),
            Map.entry("tickets_list", "Looking up tickets"),
            Map.entry("checklists_list", "Looking up checklists"),
            Map.entry("drive_search", "Searching the drive"),
            Map.entry("automation_list", "Looking up automations"),
            Map.entry("quotes_create", "Creating the quote"),
            Map.entry("invoices_create_advance", "Creating the advance invoice"),
            Map.entry("invoices_from_quote", "Invoicing the quote"),
            Map.entry("invoices_issue", "Issuing the invoice"),
            Map.entry("invoices_create_credit_note", "Issuing the credit note"),
            Map.entry("invoices_send_reminders", "Sending payment reminders"),
            Map.entry("invoices_create_recurring", "Setting up the recurring invoice"),
            Map.entry("delivery_notes_create", "Creating the delivery note"),
            Map.entry("payments_record_received", "Recording the payment received"),
            Map.entry("payments_record_to_supplier", "Recording the payment to the supplier"),
            Map.entry("expenses_create", "Recording the expense"),
            Map.entry("expense_reports_create", "Creating the expense report"),
            Map.entry("purchase_orders_create", "Creating the purchase order"),
            Map.entry("products_create", "Adding the product"),
            Map.entry("products_update", "Updating the product"),
            Map.entry("ledger_post_entry", "Posting the journal entry"),
            Map.entry("cash_record_entry", "Recording the cash movement"),
            Map.entry("assets_create", "Adding the fixed asset"),
            Map.entry("assets_post_depreciation", "Posting depreciation"),
            Map.entry("bank_ignore_line", "Ignoring the bank line"),
            Map.entry("bank_unmatch_line", "Unmatching the bank line"),
            Map.entry("bank_set_category", "Setting the bank line's category"),
            Map.entry("deals_create", "Creating the deal"),
            Map.entry("deals_update", "Moving the deal"),
            Map.entry("deals_log_activity", "Logging the activity"),
            Map.entry("missions_create", "Creating the mission"),
            Map.entry("missions_update", "Updating the mission"),
            Map.entry("tickets_create", "Opening the ticket"),
            Map.entry("tickets_reply", "Replying to the ticket"),
            Map.entry("tickets_close", "Closing the ticket"),
            Map.entry("checklists_create", "Creating the checklist"),
            Map.entry("checklists_check_item", "Ticking off the document"),
            Map.entry("drive_create_folder", "Creating the folder"),
            Map.entry("drive_move_file", "Moving the file"),
            Map.entry("automation_create", "Creating the automation"),
            Map.entry("automation_set_enabled", "Switching the automation on/off"),
            Map.entry("crm_partner_overview", "Reading the contact's file"),
            Map.entry("crm_partner_statement", "Reading the contact's account"),
            Map.entry("files_read", "Reading the document"),
            Map.entry("inbound_documents_list", "Looking through received documents"),
            Map.entry("payments_list", "Looking through payments"),
            Map.entry("stock_levels", "Checking the stock"),
            Map.entry("campaigns_list", "Looking up campaigns"),
            Map.entry("crm_save_customer_card", "Writing the legal identity card"),
            Map.entry("crm_add_contact", "Adding the contact person"),
            Map.entry("crm_log_activity", "Logging the activity"));

    /** A tool's answer longer than this is cut: the model needs the gist, not megabytes. */
    static final int MAX_RESULT_CHARS = 24_000;

    private record Param(String name, String description, boolean required, Type type) {
    }

    private record Tool(String name, String description, Object bean, Method method, List<Param> params,
                        ObjectNode definition) {
    }

    private final ObjectMapper objectMapper;
    private final Map<String, Tool> tools = new LinkedHashMap<>();

    public VoiceTools(BentoMcpTools whatsAppAndCrm, BentoBusinessTools business, BentoBankTools bank,
                      BentoSalesTools sales, BentoPurchaseTools purchases, BentoLedgerTools ledger, BentoWorkTools work,
                      BentoContextTools context, ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
        for (Object bean : List.of(whatsAppAndCrm, business, bank, sales, purchases, ledger, work, context)) {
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

    /**
     * @param value the tool's answer as JSON, whole (the text given to the model may be cut); null on failure
     */
    public record Result(String content, boolean ok, JsonNode value) {
        static Result error(String message) {
            return new Result(message, false, null);
        }
    }

    /** A value standing for the id (or another field) of what an earlier queued call will create: "$2.id". */
    static final java.util.regex.Pattern REFERENCE = java.util.regex.Pattern.compile("^\\$(\\d+)(?:\\.([A-Za-z0-9_.]+))?$");

    /**
     * Whether these arguments could be passed to the tool: every required one present, each of the
     * right kind. A reference to an earlier call's result ("$1.id") stands for any value. Returns what
     * is wrong, in words the model can act on, or null.
     */
    public String check(String name, JsonNode args) {
        Tool tool = tools.get(name);
        if (tool == null) return "there is no tool called " + name;
        if (args == null || !args.isObject()) return "the arguments must be a JSON object";
        java.util.Iterator<String> names = args.fieldNames();
        while (names.hasNext()) {
            String given = names.next();
            if (tool.params().stream().noneMatch(p -> p.name().equals(given))) {
                return given + " is not an argument of " + name + " (it takes: "
                        + String.join(", ", tool.params().stream().map(Param::name).toList()) + ")";
            }
        }
        for (Param param : tool.params()) {
            JsonNode value = args.get(param.name());
            if (value == null || value.isNull()) {
                if (param.required()) return param.name() + " is required";
                continue;
            }
            if (value.isTextual() && REFERENCE.matcher(value.asText()).matches()) continue;
            try {
                objectMapper.convertValue(withoutReferences(value), objectMapper.getTypeFactory().constructType(param.type()));
            } catch (IllegalArgumentException e) {
                return param.name() + " has the wrong type";
            }
        }
        return null;
    }

    /** The same value with references inside lists and objects swapped for a plain id, so its shape can be checked. */
    private JsonNode withoutReferences(JsonNode value) {
        if (value.isTextual() && REFERENCE.matcher(value.asText()).matches()) {
            return objectMapper.getNodeFactory().textNode("00000000-0000-0000-0000-000000000000");
        }
        if (value.isArray()) {
            ArrayNode copy = objectMapper.createArrayNode();
            value.forEach(v -> copy.add(withoutReferences(v)));
            return copy;
        }
        if (value.isObject()) {
            ObjectNode copy = objectMapper.createObjectNode();
            value.fields().forEachRemaining(e -> copy.set(e.getKey(), withoutReferences(e.getValue())));
            return copy;
        }
        return value;
    }

    /**
     * Runs one tool as {@code caller}. Failures come back as text the model can read and relay
     * (the tool's own message: "not found", "not allowed", "already booked"…), never as an exception.
     */
    public Result call(String name, String argumentsJson, ApiTokenPrincipal caller) {
        JsonNode args;
        try {
            args = argumentsJson == null || argumentsJson.isBlank() ? objectMapper.createObjectNode() : objectMapper.readTree(argumentsJson);
        } catch (Exception e) {
            return Result.error("Error: the arguments were not valid JSON");
        }
        return call(name, args, caller);
    }

    public Result call(String name, JsonNode args, ApiTokenPrincipal caller) {
        Tool tool = tools.get(name);
        if (tool == null) {
            return Result.error("Error: there is no tool called " + name);
        }
        if (args == null || !args.isObject()) {
            return Result.error("Error: the arguments must be a JSON object");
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
                    return Result.error("Error: " + param.name() + " is required");
                }
                continue;
            }
            try {
                JavaType type = objectMapper.getTypeFactory().constructType(param.type());
                values[i] = objectMapper.convertValue(value, type);
            } catch (IllegalArgumentException e) {
                return Result.error("Error: " + param.name() + " has the wrong type");
            }
        }
        try {
            Object out = tool.method().invoke(tool.bean(), values);
            JsonNode value = objectMapper.valueToTree(out);
            String json = objectMapper.writeValueAsString(value);
            return new Result(json.length() > MAX_RESULT_CHARS
                    ? json.substring(0, MAX_RESULT_CHARS) + "…(cut: narrow the request to see the rest)" : json, true, value);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof McpCaller.McpToolException) {
                return Result.error("Error: " + cause.getMessage());
            }
            log.warn("Voice assistant tool {} failed", name, cause);
            return Result.error("Error: Bento could not do this (" + (cause == null ? "unknown" : cause.getClass().getSimpleName()) + ")");
        } catch (Exception e) {
            log.warn("Voice assistant tool {} could not be called", name, e);
            return Result.error("Error: Bento could not do this");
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
        if (type instanceof ParameterizedType pt && pt.getRawType() instanceof Class<?> raw && Map.class.isAssignableFrom(raw)) {
            s.put("type", "object");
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
