package com.bento.crm.apitoken.model;

import com.bento.crm.common.model.Permission;

import java.util.Arrays;
import java.util.Optional;
import java.util.Set;

/**
 * What a token may do. Each scope maps to backend authorities; a token's effective authorities
 * are those of its scopes that its owner's role also has, so a token can never do more than the
 * person who created it.
 */
public enum ApiScope {
    /** Read conversations and messages (as far as the owner may see them). */
    WHATSAPP_READ("whatsapp:read", Set.of(Permission.WHATSAPP_READ, Permission.WHATSAPP_READ_ALL)),
    /** Propose messages that a person approves in the inbox before they are sent. */
    WHATSAPP_DRAFT("whatsapp:draft", Set.of(Permission.WHATSAPP_DRAFT)),
    /** Queue messages for sending directly (still paced and capped). */
    WHATSAPP_SEND("whatsapp:send", Set.of(Permission.WHATSAPP_SEND, Permission.WHATSAPP_DRAFT)),
    /** Look up partners (leads, customers, vendors). */
    PARTNERS_READ("partners:read", Set.of(Permission.PARTNERS_READ)),
    /** Create and edit partners, vendors included. Never delete. */
    PARTNERS_WRITE("partners:write", Set.of(Permission.PARTNERS_READ, Permission.PARTNERS_CREATE, Permission.PARTNERS_WRITE)),
    /** Read customer invoices and vendor bills, and what is still owed on them. */
    INVOICES_READ("invoices:read", Set.of(Permission.INVOICES_READ)),
    /** Create customer invoices and vendor bills. Never delete. */
    INVOICES_WRITE("invoices:write", Set.of(Permission.INVOICES_READ, Permission.INVOICES_CREATE, Permission.INVOICES_WRITE)),
    /** List and download files attached to records. */
    FILES_READ("files:read", Set.of(Permission.FILES_READ)),
    /** Upload files and attach them to records. */
    FILES_WRITE("files:write", Set.of(Permission.FILES_WRITE)),
    /** Read tasks. */
    TASKS_READ("tasks:read", Set.of(Permission.TASKS_READ)),
    /** Create and update tasks. Never delete. */
    TASKS_WRITE("tasks:write", Set.of(Permission.TASKS_READ, Permission.TASKS_CREATE, Permission.TASKS_WRITE)),
    /** Read the calendar: events, and the dated items of the modules the owner may read. */
    CALENDAR_READ("calendar:read", Set.of(Permission.CALENDAR_READ)),
    /** Create, change and delete calendar events; guests get Google's invitation when a mailbox is connected. */
    CALENDAR_WRITE("calendar:write", Set.of(Permission.CALENDAR_READ, Permission.CALENDAR_WRITE)),
    /** Read employees and payroll runs, compute a month's payroll without saving it, and read the ledger. */
    PAYROLL_READ("payroll:read", Set.of(Permission.PAYROLL_READ, Permission.HR_READ, Permission.LEDGER_READ),
            Set.of(Permission.PAYROLL_READ, Permission.HR_READ)),
    /** Save payroll runs (each posts its ledger entry) and edit employees, and read the ledger. Never delete, never write the ledger. */
    PAYROLL_WRITE("payroll:write", Set.of(Permission.PAYROLL_READ, Permission.PAYROLL_WRITE, Permission.HR_READ, Permission.HR_WRITE,
            Permission.LEDGER_READ), Set.of(Permission.PAYROLL_WRITE, Permission.HR_WRITE)),
    /** Read the ledger: trial balance, general ledger, partner balances, financial statements, VAT totals. */
    LEDGER_READ("ledger:read", Set.of(Permission.LEDGER_READ)),
    /** Read the cash plan: cash today and the weeks ahead. */
    CASHPLAN_READ("cashplan:read", Set.of(Permission.PAYMENTS_READ)),
    /** Read bank accounts, statements and their lines, and what each unmatched line could be. */
    BANK_READ("bank:read", Set.of(Permission.PAYMENTS_READ)),
    /** Import statements stored in Bento and match their lines to invoices, payments and expenses. Never delete. */
    BANK_WRITE("bank:write", Set.of(Permission.PAYMENTS_READ, Permission.PAYMENTS_WRITE)),
    SALES_READ("sales:read", Set.of(Permission.DEALS_READ, Permission.DEAL_ACTIVITIES_READ, Permission.PROPOSALS_READ)),
    SALES_WRITE("sales:write", Set.of(Permission.DEALS_READ, Permission.DEALS_CREATE, Permission.DEALS_WRITE,
            Permission.DEAL_ACTIVITIES_READ, Permission.DEAL_ACTIVITIES_CREATE, Permission.DEAL_ACTIVITIES_WRITE,
            Permission.PROPOSALS_READ, Permission.PROPOSALS_CREATE, Permission.PROPOSALS_WRITE)),
    PAYMENTS_READ("payments:read", Set.of(Permission.PAYMENTS_READ)),
    PAYMENTS_WRITE("payments:write", Set.of(Permission.PAYMENTS_READ, Permission.PAYMENTS_CREATE, Permission.PAYMENTS_WRITE)),
    PURCHASES_READ("purchases:read", Set.of(Permission.PURCHASE_ORDERS_READ)),
    PURCHASES_WRITE("purchases:write", Set.of(Permission.PURCHASE_ORDERS_READ, Permission.PURCHASE_ORDERS_CREATE,
            Permission.PURCHASE_ORDERS_WRITE)),
    LEDGER_WRITE("ledger:write", Set.of(Permission.LEDGER_READ, Permission.LEDGER_WRITE)),
    TICKETS_READ("tickets:read", Set.of(Permission.TICKETS_READ)),
    TICKETS_WRITE("tickets:write", Set.of(Permission.TICKETS_READ, Permission.TICKETS_CREATE, Permission.TICKETS_WRITE)),
    AUTOMATION_READ("automation:read", Set.of(Permission.AUTOMATION_RULES_READ)),
    AUTOMATION_WRITE("automation:write", Set.of(Permission.AUTOMATION_RULES_READ, Permission.AUTOMATION_RULES_CREATE,
            Permission.AUTOMATION_RULES_WRITE));

    private final String value;
    private final Set<Permission> permissions;
    /** Who may grant the scope: an owner with at least one of these (by default, of its permissions). */
    private final Set<Permission> grantedBy;

    ApiScope(String value, Set<Permission> permissions) {
        this(value, permissions, permissions);
    }

    /** A payroll scope also reads the ledger, but only payroll or HR rights may grant it, never the ledger right alone. */
    ApiScope(String value, Set<Permission> permissions, Set<Permission> grantedBy) {
        this.value = value;
        this.permissions = permissions;
        this.grantedBy = grantedBy;
    }

    public Set<Permission> grantedBy() {
        return grantedBy;
    }

    public String value() {
        return value;
    }

    public Set<Permission> permissions() {
        return permissions;
    }

    /** The scopes that may read the ledger: ledger:read, and the payroll scopes (payroll reads the ledger it posts to). */
    public static final Set<String> LEDGER_READERS = Set.of("ledger:read", "payroll:read", "payroll:write");

    public static Optional<ApiScope> of(String value) {
        return Arrays.stream(values()).filter(s -> s.value.equals(value)).findFirst();
    }
}
