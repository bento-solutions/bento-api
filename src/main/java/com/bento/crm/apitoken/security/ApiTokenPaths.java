package com.bento.crm.apitoken.security;

import com.bento.crm.apitoken.model.ApiScope;

import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The part of the API a personal token may call, and which scope opens each part. Everything
 * else (token management, draft approval, users, settings, deletions, every other module)
 * answers 403 to a token even when the owner's role could reach it: a leaked agent token must not
 * be a full login. The endpoint's own authority check still applies on top, with the token's
 * authorities (its scopes intersected with its owner's role).
 */
public final class ApiTokenPaths {

    /** @param scopes the rule applies to a token holding at least one of these; empty means any token */
    private record Rule(String method, Pattern path, Set<String> scopes) {
    }

    private static final String UUID = "[0-9a-fA-F-]{36}";

    private static final Set<String> ANY = Set.of();
    private static final Set<String> WHATSAPP = Set.of("whatsapp:read", "whatsapp:draft", "whatsapp:send");
    private static final Set<String> PARTNERS_READ = Set.of("partners:read", "partners:write");
    private static final Set<String> PARTNERS_WRITE = Set.of("partners:write");
    private static final Set<String> INVOICES_READ = Set.of("invoices:read", "invoices:write");
    private static final Set<String> INVOICES_WRITE = Set.of("invoices:write");
    private static final Set<String> FILES_READ = Set.of("files:read");
    private static final Set<String> FILES_WRITE = Set.of("files:write");
    private static final Set<String> TASKS_READ = Set.of("tasks:read", "tasks:write");
    private static final Set<String> TASKS_WRITE = Set.of("tasks:write");
    private static final Set<String> PAYROLL_READ = Set.of("payroll:read", "payroll:write");
    private static final Set<String> PAYROLL_WRITE = Set.of("payroll:write");
    private static final Set<String> LEDGER_READ = ApiScope.LEDGER_READERS;
    private static final Set<String> CASHPLAN_READ = Set.of("cashplan:read");
    private static final Set<String> CALENDAR_READ = Set.of("calendar:read", "calendar:write");
    private static final Set<String> CALENDAR_WRITE = Set.of("calendar:write");

    private static Rule rule(String method, String regex, Set<String> scopes) {
        return new Rule(method, Pattern.compile(regex), scopes);
    }

    private static final List<Rule> ALLOWED = List.of(
            rule("GET", "^/whatsapp/conversations(/.*)?$", WHATSAPP),
            rule("POST", "^/whatsapp/conversations/" + UUID + "/(messages|read)$", WHATSAPP),
            rule("POST", "^/whatsapp/messages$", WHATSAPP),
            rule("GET", "^/whatsapp/messages/" + UUID + "$", WHATSAPP),
            rule("DELETE", "^/whatsapp/messages/" + UUID + "$", WHATSAPP),
            rule("GET", "^/whatsapp/unread-summary$", WHATSAPP),

            rule("GET", "^/partners$", PARTNERS_READ),
            rule("GET", "^/partners/" + UUID + "$", PARTNERS_READ),
            rule("POST", "^/partners$", PARTNERS_WRITE),
            rule("PATCH", "^/partners/" + UUID + "$", PARTNERS_WRITE),

            rule("GET", "^/invoices$", INVOICES_READ),
            rule("GET", "^/invoices/" + UUID + "$", INVOICES_READ),
            rule("GET", "^/invoices/aging$", INVOICES_READ),
            rule("POST", "^/invoices$", INVOICES_WRITE),
            rule("PATCH", "^/invoices/" + UUID + "$", INVOICES_WRITE),

            rule("GET", "^/files$", FILES_READ),
            rule("GET", "^/files/" + UUID + "$", FILES_READ),
            rule("POST", "^/files$", FILES_WRITE),

            rule("GET", "^/tasks$", TASKS_READ),
            rule("GET", "^/tasks/" + UUID + "$", TASKS_READ),
            rule("POST", "^/tasks$", TASKS_WRITE),
            rule("PATCH", "^/tasks/" + UUID + "$", TASKS_WRITE),

            rule("GET", "^/employees$", PAYROLL_READ),
            rule("GET", "^/employees/" + UUID + "$", PAYROLL_READ),
            rule("GET", "^/payroll-runs$", PAYROLL_READ),
            rule("GET", "^/payroll-runs/compute$", PAYROLL_READ),
            rule("POST", "^/employees$", PAYROLL_WRITE),
            rule("PUT", "^/employees/" + UUID + "$", PAYROLL_WRITE),
            rule("POST", "^/payroll-runs$", PAYROLL_WRITE),
            rule("PUT", "^/payroll-runs/" + UUID + "$", PAYROLL_WRITE),

            rule("GET", "^/ledger/(trial-balance|general-ledger|accounts|journals|entries|partners/balances"
                    + "|statements/bilan|statements/cpc)$", LEDGER_READ),
            rule("GET", "^/ledger/entries/" + UUID + "$", LEDGER_READ),
            rule("GET", "^/ledger/partners/" + UUID + "/statement$", LEDGER_READ),

            rule("GET", "^/bank/cash-plan$", CASHPLAN_READ),

            rule("GET", "^/calendar/(events|feed)$", CALENDAR_READ),
            rule("GET", "^/calendar/events/" + UUID + "$", CALENDAR_READ),
            rule("POST", "^/calendar/events$", CALENDAR_WRITE),
            rule("PUT", "^/calendar/events/" + UUID + "$", CALENDAR_WRITE),
            rule("DELETE", "^/calendar/events/" + UUID + "$", CALENDAR_WRITE),

            rule("GET", "^/api-tokens/me$", ANY),
            rule("*", "^/mcp$", ANY)
    );

    private ApiTokenPaths() {
    }

    /** Whether some token (with the right scopes) may call this; used to document the token API. */
    public static boolean allows(String method, String path) {
        return ALLOWED.stream().anyMatch(r -> (r.method().equals("*") || r.method().equalsIgnoreCase(method))
                && r.path().matcher(path).matches());
    }

    /**
     * @param path   the request path without the servlet context path
     * @param scopes the token's scopes
     */
    public static boolean allows(String method, String path, Collection<String> scopes) {
        return ALLOWED.stream().anyMatch(r -> (r.method().equals("*") || r.method().equalsIgnoreCase(method))
                && r.path().matcher(path).matches()
                && (r.scopes().isEmpty() || r.scopes().stream().anyMatch(scopes::contains)));
    }
}
