package com.bento.crm.access;

import com.bento.crm.common.model.Permission;

import java.util.Arrays;
import java.util.Collection;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.bento.crm.common.model.Permission.*;

/**
 * Bento's access roles (one per area of work, each a fixed set of permissions) and its built-in job roles (each a
 * default set of access roles). Access roles are defined here, in code, so a permission can never be granted by data
 * alone; job roles are copied into each organization, where an admin can change their defaults or add new ones.
 */
public final class AccessCatalog {

    private AccessCatalog() {
    }

    /** An access role: a code, the area it belongs to (for grouping on screen) and the permissions it grants. */
    public record AccessRole(String code, String area, Set<Permission> permissions) {
    }

    /** A built-in job role: a code and its default access roles. */
    public record JobRoleDefault(String code, List<String> accessRoles) {
    }

    private static final Map<String, AccessRole> ROLES = new LinkedHashMap<>();

    private static void role(String code, String area, Permission... permissions) {
        ROLES.put(code, new AccessRole(code, area, Set.copyOf(Arrays.asList(permissions))));
    }

    static {
        // Everyone
        role("SELF_SERVICE", "GENERAL", SELF_SERVICE);
        role("COLLABORATION", "GENERAL", GROUPS_READ, GROUPS_CREATE, GROUPS_WRITE, TASKS_READ, TASKS_CREATE, TASKS_WRITE,
                FILES_READ, FILES_WRITE, CALENDAR_READ, CALENDAR_WRITE);
        role("REPORTS", "GENERAL", ANALYTICS_READ);

        // Sales and customers
        role("SALES", "SALES", PARTNERS_READ, PARTNERS_CREATE, PARTNERS_WRITE, DEALS_READ, DEALS_CREATE, DEALS_WRITE,
                DEAL_ACTIVITIES_READ, DEAL_ACTIVITIES_CREATE, DEAL_ACTIVITIES_WRITE, PROPOSALS_READ, PROPOSALS_CREATE,
                PROPOSALS_WRITE);
        role("SUPPORT", "SALES", PARTNERS_READ, PARTNERS_WRITE, TICKETS_READ, TICKETS_CREATE, TICKETS_WRITE);
        role("MARKETING", "SALES", PARTNERS_READ, CAMPAIGNS_READ, CAMPAIGNS_CREATE, CAMPAIGNS_WRITE, AUTOMATION_RULES_READ,
                AUTOMATION_RULES_CREATE, AUTOMATION_RULES_WRITE);
        role("WHATSAPP", "SALES", WHATSAPP_READ, WHATSAPP_SEND, WHATSAPP_DRAFT);
        role("WHATSAPP_ADMIN", "SALES", WHATSAPP_READ, WHATSAPP_READ_ALL, WHATSAPP_SEND, WHATSAPP_DRAFT, WHATSAPP_ADMIN);

        // Finance
        role("ACCOUNTS_RECEIVABLE", "FINANCE", PARTNERS_READ, INVOICES_READ, INVOICES_CREATE, INVOICES_WRITE,
                PAYMENTS_READ, PAYMENTS_CREATE, PAYMENTS_WRITE);
        role("ACCOUNTS_PAYABLE", "FINANCE", PARTNERS_READ, PURCHASE_ORDERS_READ, INVOICES_READ, PAYMENTS_READ,
                PAYMENTS_CREATE, PAYMENTS_WRITE);
        role("PURCHASING", "FINANCE", PARTNERS_READ, PURCHASE_ORDERS_READ, PURCHASE_ORDERS_CREATE, PURCHASE_ORDERS_WRITE);
        role("BANK", "FINANCE", PAYMENTS_READ, PAYMENTS_WRITE, LEDGER_READ);
        role("GENERAL_LEDGER", "FINANCE", LEDGER_READ, LEDGER_WRITE);
        role("LEDGER_CLOSING", "FINANCE", LEDGER_READ, LEDGER_CLOSE);

        // People
        // HR and payroll read the ledger (payroll posts to it), never write it; a payroll month's entry is posted by
        // validating the month, which needs payroll rights only.
        role("HR", "PEOPLE", HR_READ, HR_WRITE, FILES_READ, LEDGER_READ);
        role("PAYROLL", "PEOPLE", HR_READ, PAYROLL_READ, PAYROLL_WRITE, LEDGER_READ);
        role("PAYROLL_SETTINGS", "PEOPLE", PAYROLL_READ, PAYROLL_SETTINGS_WRITE, LEDGER_READ);
        // Read-only payroll (payslips included), for finance: checking the payroll's tax and social deadlines.
        role("PAYROLL_VIEW", "PEOPLE", HR_READ, PAYROLL_READ);

        // Administration
        role("DELETE_RECORDS", "ADMIN", PARTNERS_DELETE, DEALS_DELETE, DEAL_ACTIVITIES_DELETE, PROPOSALS_DELETE,
                PURCHASE_ORDERS_DELETE, INVOICES_DELETE, PAYMENTS_DELETE, TICKETS_DELETE, TASKS_DELETE, CAMPAIGNS_DELETE,
                AUTOMATION_RULES_DELETE, GROUPS_DELETE);
        role("USERS_AND_ACCESS", "ADMIN", USERS_READ, USERS_WRITE, TEAMS_READ, TEAMS_WRITE, TEAMS_CREATE, TEAMS_DELETE,
                ACCESS_MANAGE);
        // Importing files; what may be imported still follows the person's other access roles.
        role("DATA_IMPORT", "ADMIN", DATA_IMPORT);
        role("API_TOKENS", "ADMIN", API_TOKENS_MANAGE);
        role("ADMINISTRATION", "ADMIN", ADMIN_ACCESS);
    }

    /** Bento's job roles. Each one starts with self-service; Administrator has every access role. */
    public static final List<JobRoleDefault> JOB_ROLES = List.of(
            new JobRoleDefault("ADMINISTRATOR", List.copyOf(ROLES.keySet())),
            new JobRoleDefault("FINANCE_MANAGER", List.of("SELF_SERVICE", "COLLABORATION", "REPORTS", "ACCOUNTS_RECEIVABLE",
                    "ACCOUNTS_PAYABLE", "PURCHASING", "BANK", "GENERAL_LEDGER", "LEDGER_CLOSING", "PAYROLL_VIEW")),
            new JobRoleDefault("FINANCIAL_ANALYST", List.of("SELF_SERVICE", "COLLABORATION", "REPORTS", "ACCOUNTS_RECEIVABLE",
                    "ACCOUNTS_PAYABLE", "BANK", "GENERAL_LEDGER")),
            new JobRoleDefault("ACCOUNTANT", List.of("SELF_SERVICE", "COLLABORATION", "ACCOUNTS_RECEIVABLE",
                    "ACCOUNTS_PAYABLE", "BANK", "GENERAL_LEDGER", "LEDGER_CLOSING")),
            new JobRoleDefault("AP_CLERK", List.of("SELF_SERVICE", "COLLABORATION", "ACCOUNTS_PAYABLE", "PURCHASING")),
            new JobRoleDefault("AR_CLERK", List.of("SELF_SERVICE", "COLLABORATION", "ACCOUNTS_RECEIVABLE")),
            new JobRoleDefault("HR_MANAGER", List.of("SELF_SERVICE", "COLLABORATION", "REPORTS", "HR", "PAYROLL",
                    "PAYROLL_SETTINGS")),
            new JobRoleDefault("HR_OFFICER", List.of("SELF_SERVICE", "COLLABORATION", "HR")),
            new JobRoleDefault("PAYROLL_OFFICER", List.of("SELF_SERVICE", "COLLABORATION", "PAYROLL")),
            new JobRoleDefault("SALES_MANAGER", List.of("SELF_SERVICE", "COLLABORATION", "REPORTS", "SALES", "MARKETING",
                    "WHATSAPP_ADMIN")),
            new JobRoleDefault("SALES_REP", List.of("SELF_SERVICE", "COLLABORATION", "SALES", "WHATSAPP")),
            new JobRoleDefault("SUPPORT_AGENT", List.of("SELF_SERVICE", "COLLABORATION", "SUPPORT", "WHATSAPP")),
            new JobRoleDefault("MARKETING_OFFICER", List.of("SELF_SERVICE", "COLLABORATION", "REPORTS", "MARKETING",
                    "WHATSAPP")),
            new JobRoleDefault("OPERATIONS_CLERK", List.of("SELF_SERVICE", "COLLABORATION", "PURCHASING")),
            new JobRoleDefault("EMPLOYEE", List.of("SELF_SERVICE")));

    public static Collection<AccessRole> roles() {
        return ROLES.values();
    }

    public static AccessRole role(String code) {
        return ROLES.get(code);
    }

    public static boolean exists(String code) {
        return ROLES.containsKey(code);
    }

    public static JobRoleDefault jobRole(String code) {
        return JOB_ROLES.stream().filter(j -> j.code().equals(code)).findFirst().orElse(null);
    }

    /** The permissions the given access roles grant together. Unknown codes grant nothing. */
    public static Set<Permission> permissions(Collection<String> accessRoles) {
        Set<Permission> out = EnumSet.noneOf(Permission.class);
        for (String code : accessRoles) {
            AccessRole r = ROLES.get(code);
            if (r != null) out.addAll(r.permissions());
        }
        return out;
    }

    /** Job role defaults plus a user's additions, less their removals, in catalogue order. */
    public static Set<String> effective(Collection<String> defaults, Collection<String> added, Collection<String> removed) {
        Set<String> wanted = new LinkedHashSet<>(defaults);
        wanted.addAll(added);
        wanted.removeAll(removed);
        Set<String> ordered = new LinkedHashSet<>();
        for (String code : ROLES.keySet()) if (wanted.contains(code)) ordered.add(code);
        return ordered;
    }
}
