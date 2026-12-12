package com.bento.crm.mcp;

import com.bento.crm.apitoken.security.ApiTokenPrincipal;
import com.bento.crm.bank.dto.BankDtos;
import com.bento.crm.bank.model.BankTransaction;
import com.bento.crm.bank.service.BankCategories;
import com.bento.crm.bank.service.BankService;
import com.bento.crm.ledger.dto.LedgerClosingDtos;
import com.bento.crm.ledger.dto.LedgerDtos;
import com.bento.crm.ledger.dto.LedgerStatementDtos;
import com.bento.crm.ledger.service.CashRegisterService;
import com.bento.crm.ledger.service.FixedAssetService;
import com.bento.crm.ledger.service.LedgerAccountService;
import com.bento.crm.ledger.service.LedgerEntryService;
import com.bento.crm.ledger.service.LedgerStatementsService;
import com.bento.crm.tax.dto.TaxDtos;
import com.bento.crm.tax.model.TaxDeadline;
import com.bento.crm.tax.service.TaxCalendarService;
import io.modelcontextprotocol.common.McpTransportContext;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import org.springaicommunity.mcp.annotation.McpTool;
import org.springaicommunity.mcp.annotation.McpToolParam;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Accounting for an agent or the assistant: the financial statements, manual journal entries, the
 * cash register, fixed assets and their depreciation, tax deadlines, and tidying bank lines
 * (ignore, unmatch, categorize). The same services as the screens; nothing here deletes or pays.
 */
@Component
@RequiredArgsConstructor
public class BentoLedgerTools {

    private final McpRunner runner;
    private final LedgerStatementsService statements;
    private final LedgerEntryService entries;
    private final LedgerAccountService accounts;
    private final CashRegisterService cash;
    private final FixedAssetService assets;
    private final TaxCalendarService taxCalendar;
    private final BankService bank;
    private final EntityManager entityManager;

    // --- records -------------------------------------------------------------------------------

    public record StatementSection(String key, String label, BigDecimal total) {}

    public record IncomeStatement(int fiscalYear, LocalDate from, LocalDate to, List<StatementSection> sections,
                                  BigDecimal netResult) {}

    public record BalanceSheet(int fiscalYear, LocalDate asOf, boolean closed, List<StatementSection> assets,
                               List<StatementSection> liabilitiesAndEquity, BigDecimal totalAssets,
                               BigDecimal totalLiabilitiesAndEquity, BigDecimal netResult, boolean balanced,
                               List<String> warnings) {}

    /** One line of a journal entry: an account number of the chart and a debit or a credit. */
    public record JournalLine(String account, BigDecimal debit, BigDecimal credit, String label) {}

    public record PostedLine(String account, String accountName, BigDecimal debit, BigDecimal credit) {}

    public record PostedEntry(UUID id, String number, String journal, LocalDate date, String description,
                              BigDecimal totalDebit, BigDecimal totalCredit, List<PostedLine> lines) {}

    public record CashMovement(UUID id, LocalDate date, String kind, BigDecimal amount, String label, String category,
                               String partnerName) {
        static CashMovement of(LedgerClosingDtos.CashMovement m) {
            return new CashMovement(m.id(), m.date(), m.kind(), m.amount(), m.label(), m.category(), m.partnerName());
        }
    }

    public record CashOverview(BigDecimal balance, String accountCode, List<CashMovement> movements) {}

    public record AssetSummary(UUID id, String code, String name, String category, LocalDate acquisitionDate,
                               BigDecimal cost, String method, int usefulLifeMonths, BigDecimal accumulatedDepreciation,
                               BigDecimal netBookValue, String status) {
        static AssetSummary of(LedgerClosingDtos.Asset a) {
            return new AssetSummary(a.id(), a.code(), a.name(), a.category(), a.acquisitionDate(), a.acquisitionCost(),
                    a.method(), a.usefulLifeMonths(), a.accumulatedDepreciation(), a.netBookValue(), a.status());
        }
    }

    public record AssetCategory(String code, String name, int defaultLifeMonths) {}

    public record AssetsOverview(List<AssetSummary> assets, List<AssetCategory> categories) {}

    public record DepreciationPosted(LocalDate upTo, int assetMonths, int entries, BigDecimal total) {}

    public record Deadline(UUID id, String kind, String period, LocalDate dueDate, String status, boolean overdue,
                           String partnerName, BigDecimal amount) {
        static Deadline of(TaxDtos.Deadline d) {
            return new Deadline(d.id(), d.kind() == null ? null : d.kind().name(), d.periodLabel(), d.dueDate(),
                    d.status() == null ? null : d.status().name(), d.overdue(), d.partnerName(), d.amount());
        }
    }

    public record BankLine(UUID id, UUID bankAccountId, LocalDate date, String description, BigDecimal amount,
                           String category, String status, String matchLabel) {
        static BankLine of(BankDtos.Transaction t) {
            return new BankLine(t.id(), t.bankAccountId(), t.bookingDate(), t.description(), t.amount(), t.category(),
                    t.status() == null ? null : t.status().name(), t.matchLabel());
        }
    }

    // --- statements ----------------------------------------------------------------------------

    @McpTool(name = "ledger_income_statement",
            description = "Income statement (CPC) for a period, from the ledger: totals by section (operating, "
                    + "financial, non-recurring, tax) and the net result, in MAD.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = true, openWorldHint = false))
    public IncomeStatement incomeStatement(
            McpTransportContext context,
            @McpToolParam(required = false, description = "From, YYYY-MM-DD (default start of the fiscal year)") String from,
            @McpToolParam(required = false, description = "To, YYYY-MM-DD (default end of the fiscal year)") String to,
            @McpToolParam(required = false, description = "Fiscal year, e.g. 2026, instead of from/to") Integer year) {
        ApiTokenPrincipal caller = McpCaller.require(context, "ledger:read", "ledger:write");
        LocalDate f = date(from, "from");
        LocalDate t = date(to, "to");
        return runner.read(caller, () -> {
            LedgerStatementDtos.Cpc c = statements.cpc(year, f, t, false);
            List<StatementSection> sections = c.sections().stream()
                    .map(s -> new StatementSection(s.key(), s.label(), s.total())).toList();
            return new IncomeStatement(c.fiscalYear(), c.from(), c.to(), sections, c.resultatNet());
        }, "LEDGER_READ");
    }

    @McpTool(name = "ledger_balance_sheet",
            description = "Balance sheet (bilan) at a date: net totals by section on each side, the totals, the net "
                    + "result and whether it balances, in MAD.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = true, openWorldHint = false))
    public BalanceSheet balanceSheet(
            McpTransportContext context,
            @McpToolParam(required = false, description = "At this date, YYYY-MM-DD (default today)") String date,
            @McpToolParam(required = false, description = "Fiscal year, e.g. 2025, for its year-end instead of a date") Integer year) {
        ApiTokenPrincipal caller = McpCaller.require(context, "ledger:read", "ledger:write");
        LocalDate d = date(date, "date");
        return runner.read(caller, () -> {
            LedgerStatementDtos.Bilan b = statements.bilan(year, d, false);
            return new BalanceSheet(b.fiscalYear(), b.asOf(), b.closed(), sections(b.actif()), sections(b.passif()),
                    b.totalActif(), b.totalPassif(), b.resultatNet(), b.balanced(),
                    b.warnings() == null ? List.of() : b.warnings().stream().limit(10)
                            .map(w -> w.accountCode() + " " + w.message()).toList());
        }, "LEDGER_READ");
    }

    // --- journal entries -----------------------------------------------------------------------

    @McpTool(name = "ledger_post_entry",
            description = "Post a manual journal entry (OD journal by default): a date, a description and at least two "
                    + "lines, each an account number of the chart with a debit or a credit in MAD. Debits must equal "
                    + "credits; Bento refuses an entry that does not balance or falls in a closed period.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = false, openWorldHint = false))
    public PostedEntry postEntry(
            McpTransportContext context,
            @McpToolParam(description = "Entry date, YYYY-MM-DD") String date,
            @McpToolParam(description = "What the entry is for") String description,
            @McpToolParam(description = "The lines: account number (e.g. 6147), debit or credit, optional label") List<JournalLine> lines,
            @McpToolParam(required = false, description = "Journal code: OD (default) or AN (opening)") String journal) {
        ApiTokenPrincipal caller = McpCaller.require(context, "ledger:write");
        LocalDate d = date(date, "date");
        if (d == null) throw new McpCaller.McpToolException("date is required");
        if (lines == null || lines.size() < 2) throw new McpCaller.McpToolException("An entry needs at least 2 lines");
        if (lines.size() > 100) throw new McpCaller.McpToolException("At most 100 lines");
        return runner.write(caller, () -> {
            Map<String, LedgerDtos.Account> byCode = accounts.accounts(true).stream()
                    .collect(Collectors.toMap(LedgerDtos.Account::code, Function.identity(), (a, b) -> a));
            UUID journalId = null;
            if (journal != null && !journal.isBlank()) {
                String code = journal.strip().toUpperCase(Locale.ROOT);
                journalId = accounts.journals().stream().filter(j -> j.code().equalsIgnoreCase(code)).findFirst()
                        .map(LedgerDtos.Journal::id)
                        .orElseThrow(() -> new McpCaller.McpToolException("Unknown journal: " + journal));
            }
            List<LedgerDtos.EntryLineRequest> requests = new ArrayList<>();
            int n = 0;
            for (JournalLine l : lines) {
                n++;
                String code = l == null || l.account() == null ? "" : l.account().strip();
                LedgerDtos.Account a = byCode.get(code);
                if (a == null) throw new McpCaller.McpToolException("Line " + n + ": no account " + code + " in the chart");
                requests.add(new LedgerDtos.EntryLineRequest(a.id(), null, null, l.label(), l.debit(), l.credit()));
            }
            LedgerDtos.Entry e = entries.createManual(new LedgerDtos.EntryCreate(journalId, d,
                    description == null ? null : description.strip(), requests));
            List<PostedLine> posted = e.lines() == null ? List.of() : e.lines().stream()
                    .map(l -> new PostedLine(l.accountCode(), l.accountName(), l.debit(), l.credit())).toList();
            return new PostedEntry(e.id(), e.number(), e.journalCode(), e.entryDate(), e.description(), e.totalDebit(),
                    e.totalCredit(), posted);
        }, "LEDGER_WRITE");
    }

    // --- cash register -------------------------------------------------------------------------

    @McpTool(name = "cash_list",
            description = "The cash register (caisse): its balance in MAD and the latest cash in/out movements.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = true, openWorldHint = false))
    public CashOverview cashList(
            McpTransportContext context,
            @McpToolParam(required = false, description = "From, YYYY-MM-DD") String from,
            @McpToolParam(required = false, description = "To, YYYY-MM-DD") String to,
            @McpToolParam(required = false, description = "At most this many movements (default 20, max 100)") Integer limit) {
        ApiTokenPrincipal caller = McpCaller.require(context, "payments:read", "payments:write", "bank:read", "bank:write");
        LocalDate f = date(from, "from");
        LocalDate t = date(to, "to");
        int size = limit == null || limit < 1 ? 20 : Math.min(limit, 100);
        return runner.read(caller, () -> {
            LedgerClosingDtos.CashRegister r = cash.register();
            List<CashMovement> movements = cash.movements(f, t, 0, size).getContent().stream().map(CashMovement::of).toList();
            return new CashOverview(r.balance(), r.accountCode(), movements);
        }, "PAYMENTS_READ");
    }

    @McpTool(name = "cash_record_entry",
            description = "Record cash paid into (IN) or out of (OUT) the cash register, in MAD, and post it to the "
                    + "ledger. category is a bank category (e.g. OFFICE, FUEL, MEALS, SALES, SUPPLIERS, TRANSFER); "
                    + "without one it goes to the suspense account.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = false, openWorldHint = false))
    public CashMovement cashRecordEntry(
            McpTransportContext context,
            @McpToolParam(description = "Date, YYYY-MM-DD") String date,
            @McpToolParam(description = "IN or OUT") String kind,
            @McpToolParam(description = "Amount in MAD, positive") BigDecimal amount,
            @McpToolParam(description = "What it was for") String label,
            @McpToolParam(required = false, description = "Category, e.g. OFFICE, FUEL, SALES, SUPPLIERS, TRANSFER") String category,
            @McpToolParam(required = false, description = "Partner id, for SALES or SUPPLIERS") String partnerId) {
        ApiTokenPrincipal caller = McpCaller.require(context, "payments:write", "bank:write");
        LocalDate d = date(date, "date");
        if (d == null) throw new McpCaller.McpToolException("date is required");
        if (kind == null || kind.isBlank()) throw new McpCaller.McpToolException("kind is IN or OUT");
        if (amount == null || amount.signum() <= 0) throw new McpCaller.McpToolException("amount must be positive");
        if (label == null || label.isBlank()) throw new McpCaller.McpToolException("label is required");
        UUID pid = partnerId == null || partnerId.isBlank() ? null : uuid(partnerId, "partnerId");
        return runner.write(caller, () -> CashMovement.of(cash.create(new LedgerClosingDtos.CashMovementRequest(d, kind,
                amount, label.strip(), category, pid, null))), "PAYMENTS_WRITE");
    }

    // --- fixed assets --------------------------------------------------------------------------

    @McpTool(name = "assets_list",
            description = "Fixed assets (immobilisations): cost, depreciation so far and net book value in MAD, and "
                    + "the asset categories with their default useful life.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = true, openWorldHint = false))
    public AssetsOverview assetsList(McpTransportContext context) {
        ApiTokenPrincipal caller = McpCaller.require(context, "ledger:read", "ledger:write");
        return runner.read(caller, () -> new AssetsOverview(
                assets.list().stream().map(AssetSummary::of).toList(),
                assets.listCategories().stream().map(c -> new AssetCategory(c.code(), c.name(), c.defaultLifeMonths())).toList()),
                "LEDGER_READ");
    }

    @McpTool(name = "assets_create",
            description = "Add a fixed asset and post its acquisition (paid from the bank by default). category is a "
                    + "code from assets_list (e.g. IT_EQUIPMENT, VEHICLES, SOFTWARE); the useful life defaults to the "
                    + "category's.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = false, openWorldHint = false))
    public AssetSummary assetsCreate(
            McpTransportContext context,
            @McpToolParam(description = "Name of the asset") String name,
            @McpToolParam(description = "Category code from assets_list") String category,
            @McpToolParam(description = "Acquisition date, YYYY-MM-DD") String acquisitionDate,
            @McpToolParam(description = "Cost excluding VAT, in MAD") BigDecimal cost,
            @McpToolParam(required = false, description = "Useful life in months") Integer usefulLifeMonths,
            @McpToolParam(required = false, description = "LINEAR (default) or DECLINING") String method,
            @McpToolParam(required = false, description = "Depreciation start, YYYY-MM-DD (default the acquisition date)") String startDate,
            @McpToolParam(required = false, description = "Paid from BANK (default) or SUSPENSE") String paidFrom) {
        ApiTokenPrincipal caller = McpCaller.require(context, "ledger:write");
        LocalDate acquired = date(acquisitionDate, "acquisitionDate");
        LocalDate start = date(startDate, "startDate");
        if (name == null || name.isBlank()) throw new McpCaller.McpToolException("name is required");
        if (category == null || category.isBlank()) throw new McpCaller.McpToolException("category is required");
        if (acquired == null) throw new McpCaller.McpToolException("acquisitionDate is required");
        if (cost == null || cost.signum() <= 0) throw new McpCaller.McpToolException("cost must be positive");
        if (usefulLifeMonths != null && usefulLifeMonths <= 0) {
            throw new McpCaller.McpToolException("usefulLifeMonths must be positive");
        }
        return runner.write(caller, () -> AssetSummary.of(assets.create(new LedgerClosingDtos.AssetRequest(null,
                name.strip(), category, acquired, start, cost, null, method, usefulLifeMonths, null, null, paidFrom,
                null))), "LEDGER_WRITE");
    }

    @McpTool(name = "assets_post_depreciation",
            description = "Post the depreciation of every active fixed asset for each month up to a date that is not "
                    + "posted yet (one OD entry per month). Safe to run again: posted months are skipped.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = false, idempotentHint = true,
                    openWorldHint = false))
    public DepreciationPosted assetsPostDepreciation(
            McpTransportContext context,
            @McpToolParam(description = "Up to this date, YYYY-MM-DD (usually a month end)") String upTo) {
        ApiTokenPrincipal caller = McpCaller.require(context, "ledger:write");
        LocalDate u = date(upTo, "upTo");
        if (u == null) throw new McpCaller.McpToolException("upTo is required");
        return runner.write(caller, () -> {
            LedgerClosingDtos.DepreciationResult r = assets.depreciate(new LedgerClosingDtos.DepreciateRequest(u));
            return new DepreciationPosted(u, r.months(), r.entries(), r.total());
        }, "LEDGER_WRITE");
    }

    // --- tax calendar --------------------------------------------------------------------------

    @McpTool(name = "tax_deadlines",
            description = "Tax deadlines (TVA, IS installments and return, IR on salaries, CNSS) due in a range, for "
                    + "the company and, unless companyOnly, its clients: due date, status and whether overdue.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = true, openWorldHint = false))
    public List<Deadline> taxDeadlines(
            McpTransportContext context,
            @McpToolParam(required = false, description = "From, YYYY-MM-DD (default today)") String from,
            @McpToolParam(required = false, description = "To, YYYY-MM-DD (default 90 days ahead)") String to,
            @McpToolParam(required = false, description = "Only the company's own deadlines (default false)") Boolean companyOnly,
            @McpToolParam(required = false, description = "TODO (default), DONE, NOT_APPLICABLE or ALL") String status) {
        ApiTokenPrincipal caller = McpCaller.require(context, "payments:read", "payments:write", "bank:read",
                "bank:write", "invoices:read", "invoices:write", "cashplan:read");
        LocalDate f = date(from, "from");
        LocalDate t = date(to, "to");
        LocalDate ff = f == null ? LocalDate.now() : f;
        LocalDate tt = t == null ? ff.plusDays(90) : t;
        if (tt.isBefore(ff) || tt.isAfter(ff.plusYears(2))) {
            throw new McpCaller.McpToolException("Choose a range of up to two years");
        }
        TaxDeadline.Status st;
        String s = status == null || status.isBlank() ? "TODO" : status.strip().toUpperCase(Locale.ROOT);
        if (s.equals("ALL")) {
            st = null;
        } else {
            try {
                st = TaxDeadline.Status.valueOf(s);
            } catch (IllegalArgumentException e) {
                throw new McpCaller.McpToolException("status is TODO, DONE, NOT_APPLICABLE or ALL");
            }
        }
        return runner.read(caller, () -> taxCalendar.deadlines(ff, tt, null, Boolean.TRUE.equals(companyOnly), st)
                .stream().limit(100).map(Deadline::of).toList(), "PAYMENTS_READ", "INVOICES_READ");
    }

    // --- bank lines ----------------------------------------------------------------------------

    @McpTool(name = "bank_search_lines",
            description = "Find bank lines by account, status (UNMATCHED, MATCHED, IGNORED), text or dates: id, date, "
                    + "description, amount in MAD, category, status and what it is matched to.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = true, openWorldHint = false))
    public List<BankLine> bankSearchLines(
            McpTransportContext context,
            @McpToolParam(required = false, description = "Bank account id, from bank_list_accounts") String accountId,
            @McpToolParam(required = false, description = "UNMATCHED, MATCHED or IGNORED") String status,
            @McpToolParam(required = false, description = "Text in the description") String text,
            @McpToolParam(required = false, description = "From, YYYY-MM-DD") String from,
            @McpToolParam(required = false, description = "To, YYYY-MM-DD") String to,
            @McpToolParam(required = false, description = "At most this many lines (default 30, max 100)") Integer limit) {
        ApiTokenPrincipal caller = McpCaller.require(context, "bank:read", "bank:write");
        UUID aid = accountId == null || accountId.isBlank() ? null : uuid(accountId, "accountId");
        BankTransaction.Status st = null;
        if (status != null && !status.isBlank()) {
            try {
                st = BankTransaction.Status.valueOf(status.strip().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                throw new McpCaller.McpToolException("status is UNMATCHED, MATCHED or IGNORED");
            }
        }
        BankTransaction.Status fst = st;
        LocalDate f = date(from, "from");
        LocalDate t = date(to, "to");
        int size = limit == null || limit < 1 ? 30 : Math.min(limit, 100);
        String q = text == null || text.isBlank() ? null : text.strip();
        return runner.read(caller, () -> bank.transactions(aid, fst, null, q, f, t, null, 0, size).getContent()
                .stream().map(BankLine::of).toList(), "PAYMENTS_READ");
    }

    @McpTool(name = "bank_ignore_line",
            description = "Mark a bank line as ignored (it needs no matching, e.g. an internal transfer), or with "
                    + "restore=true bring an ignored line back to unmatched.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = false, idempotentHint = true,
                    openWorldHint = false))
    public BankLine bankIgnoreLine(
            McpTransportContext context,
            @McpToolParam(description = "Bank line id") String transactionId,
            @McpToolParam(required = false, description = "true to un-ignore the line (default false)") Boolean restore) {
        ApiTokenPrincipal caller = McpCaller.require(context, "bank:write");
        UUID id = uuid(transactionId, "transactionId");
        return runner.write(caller, () -> {
            bank.ignore(id, !Boolean.TRUE.equals(restore));
            return reread(id);
        }, "PAYMENTS_WRITE");
    }

    @McpTool(name = "bank_unmatch_line",
            description = "Undo the match of a bank line: it is unmatched again, and a payment the match created is "
                    + "removed so the invoice is open again.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = false, openWorldHint = false))
    public BankLine bankUnmatchLine(
            McpTransportContext context,
            @McpToolParam(description = "Bank line id") String transactionId) {
        ApiTokenPrincipal caller = McpCaller.require(context, "bank:write");
        UUID id = uuid(transactionId, "transactionId");
        return runner.write(caller, () -> {
            bank.unmatch(id);
            return reread(id);
        }, "PAYMENTS_WRITE");
    }

    @McpTool(name = "bank_set_category",
            description = "Set the category of a bank line. Categories: " + "SALES, SUPPLIERS, SALARIES, SOCIAL_CHARGES, "
                    + "TAXES, RENT, UTILITIES, TELECOM, FUEL, TRAVEL, MEALS, OFFICE, SOFTWARE, MARKETING, FEES, "
                    + "BANK_FEES, LOAN, TRANSFER, CASH, EXPENSE_REIMBURSEMENT, OTHER. With remember=true, later lines "
                    + "with the same text get it too.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = false, idempotentHint = true,
                    openWorldHint = false))
    public BankLine bankSetCategory(
            McpTransportContext context,
            @McpToolParam(description = "Bank line id") String transactionId,
            @McpToolParam(description = "The category, e.g. OFFICE") String category,
            @McpToolParam(required = false, description = "Make a rule for lines with this text (default false)") Boolean remember,
            @McpToolParam(required = false, description = "With remember: the text the rule looks for (default: from the description)") String containsText) {
        ApiTokenPrincipal caller = McpCaller.require(context, "bank:write");
        UUID id = uuid(transactionId, "transactionId");
        String c;
        try {
            c = BankCategories.validate(category);
        } catch (IllegalArgumentException e) {
            throw new McpCaller.McpToolException(e.getMessage() + ". Categories: " + String.join(", ", BankCategories.ALL));
        }
        if (c == null) throw new McpCaller.McpToolException("category is required");
        return runner.write(caller, () -> BankLine.of(bank.setCategory(id,
                new BankDtos.CategoryRequest(c, Boolean.TRUE.equals(remember), containsText))), "PAYMENTS_WRITE");
    }

    // --- helpers -------------------------------------------------------------------------------

    /**
     * The line as stored now. The bank services change it through JPA and read it back with SQL; the
     * runner holds one transaction around both, so the change is flushed before reading.
     */
    private BankLine reread(UUID id) {
        entityManager.flush();
        return BankLine.of(bank.transaction(id));
    }

    private static List<StatementSection> sections(List<LedgerStatementDtos.BilanSection> list) {
        return list == null ? List.of() : list.stream()
                .map(s -> new StatementSection(s.key(), s.label(), s.totalNet())).toList();
    }

    private static LocalDate date(String value, String field) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(value.strip());
        } catch (DateTimeParseException e) {
            throw new McpCaller.McpToolException(field + " must be a date like 2026-12-31");
        }
    }

    private static UUID uuid(String value, String field) {
        try {
            return UUID.fromString(value == null ? "" : value.strip());
        } catch (IllegalArgumentException e) {
            throw new McpCaller.McpToolException(field + " must be an id");
        }
    }
}
