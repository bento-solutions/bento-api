package com.bento.crm.mcp;

import com.bento.crm.apitoken.security.ApiTokenPrincipal;
import com.bento.crm.bank.dto.BankDtos;
import com.bento.crm.bank.model.BankAccount;
import com.bento.crm.bank.service.BankService;
import com.bento.crm.bank.statement.ParsedStatement;
import io.modelcontextprotocol.common.McpTransportContext;
import lombok.RequiredArgsConstructor;
import org.springaicommunity.mcp.annotation.McpTool;
import org.springaicommunity.mcp.annotation.McpToolParam;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Bank statements for an agent or the assistant: read a statement already stored in Bento (one the
 * person uploaded), import it into an account, and match its lines to invoices, payments and
 * expenses. The same services as the bank screens; nothing here deletes, pays or moves money.
 */
@Component
@RequiredArgsConstructor
public class BentoBankTools {

    private static final int PREVIEW_LINES = 8;

    private final McpRunner runner;
    private final BankService bank;

    public record AccountSummary(UUID id, String name, String bank, String accountNumber, BigDecimal balance,
                                 LocalDate lastTransactionDate, long unmatched) {
        static AccountSummary of(BankDtos.Account a) {
            return new AccountSummary(a.id(), a.name(), a.bank() == null ? null : a.bank().name(), a.accountNumber(),
                    a.balance(), a.lastTransactionDate(), a.unmatched());
        }
    }

    public record StatementLine(LocalDate date, String description, BigDecimal amount) {}

    public record StatementPreview(String bank, String accountNumber, UUID accountId, String accountName,
                                   LocalDate periodStart, LocalDate periodEnd, BigDecimal openingBalance,
                                   BigDecimal closingBalance, int lines, BigDecimal totalIn, BigDecimal totalOut,
                                   List<StatementLine> firstLines) {}

    public record ImportSummary(UUID importId, UUID accountId, LocalDate periodStart, LocalDate periodEnd, int linesImported,
                                int linesSkippedAsDuplicates, int matchedAutomatically, boolean balancesDoNotAddUp) {}

    public record Candidate(String kind, UUID id, String label, String partnerName, BigDecimal outstanding, int score,
                            String reason) {}

    public record LineToMatch(UUID transactionId, LocalDate date, String description, BigDecimal amount, Candidate best) {}

    /** One match to record: a bank line and the invoice, payment or expense it settles. */
    public record LineMatch(String transactionId, String kind, String id) {}

    public record MatchOutcome(String transactionId, boolean matched, String label, String error) {}

    @McpTool(name = "bank_list_accounts",
            description = "List the organization's bank accounts: id, name, bank, account number, balance and how many "
                    + "lines are still unmatched.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = true, openWorldHint = false))
    public List<AccountSummary> listAccounts(McpTransportContext context) {
        ApiTokenPrincipal caller = McpCaller.require(context, "bank:read", "bank:write");
        return runner.read(caller, () -> bank.accounts().stream().filter(BankDtos.Account::active).map(AccountSummary::of).toList(),
                "PAYMENTS_READ");
    }

    @McpTool(name = "bank_read_statement",
            description = "Read a bank statement file already in Bento (one the person attached) without importing it: "
                    + "the bank, account number, period, balances, totals, first lines, and the Bento account it belongs "
                    + "to when its number is known.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = true, openWorldHint = false))
    public StatementPreview readStatement(McpTransportContext context,
                                          @McpToolParam(description = "Id of the statement file in Bento") String fileId) {
        ApiTokenPrincipal caller = McpCaller.require(context, "bank:read", "bank:write");
        UUID fid = uuid(fileId, "fileId");
        return runner.read(caller, () -> {
            ParsedStatement s;
            try {
                s = bank.readStoredFile(fid);
            } catch (IllegalArgumentException | IllegalStateException e) {
                throw new McpCaller.McpToolException(e.getMessage());
            }
            BankAccount account = bank.accountForNumber(s.accountNumber()).orElse(null);
            BigDecimal in = BigDecimal.ZERO, out = BigDecimal.ZERO;
            List<StatementLine> first = new ArrayList<>();
            for (ParsedStatement.Row r : s.rows()) {
                if (r.amount() == null) continue;
                if (r.amount().signum() > 0) in = in.add(r.amount()); else out = out.add(r.amount().negate());
                if (first.size() < PREVIEW_LINES) first.add(new StatementLine(r.bookingDate(), r.description(), r.amount()));
            }
            return new StatementPreview(s.bank() == null ? null : s.bank().name(), s.accountNumber(),
                    account == null ? null : account.getId(), account == null ? null : account.getName(),
                    s.periodStart(), s.periodEnd(), s.openingBalance(), s.closingBalance(), s.rows().size(), in, out, first);
        }, "PAYMENTS_READ");
    }

    @McpTool(name = "bank_import_statement",
            description = "Import a statement file already in Bento into a bank account. Lines already imported are "
                    + "skipped, and lines Bento can match with certainty are matched at once. Returns the import id: use "
                    + "it with bank_unmatched_lines.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = false, openWorldHint = false))
    public ImportSummary importStatement(McpTransportContext context,
                                         @McpToolParam(description = "Id of the statement file in Bento") String fileId,
                                         @McpToolParam(description = "Id of the bank account, from bank_list_accounts") String accountId) {
        ApiTokenPrincipal caller = McpCaller.require(context, "bank:write");
        UUID fid = uuid(fileId, "fileId");
        UUID aid = uuid(accountId, "accountId");
        return runner.write(caller, () -> {
            BankDtos.ImportResult r;
            try {
                r = bank.importStoredFile(fid, aid);
            } catch (IllegalArgumentException | IllegalStateException e) {
                throw new McpCaller.McpToolException(e.getMessage());
            }
            BankDtos.Import i = r.importSummary();
            return new ImportSummary(i.id(), i.bankAccountId(), i.periodStart(), i.periodEnd(), i.rowsImported(),
                    i.rowsSkipped(), r.autoMatched(), i.balanceMismatch());
        }, "PAYMENTS_WRITE");
    }

    @McpTool(name = "bank_unmatched_lines",
            description = "The lines of an import that are still unmatched, each with the invoice, payment or expense it "
                    + "most likely settles (score 0-100, with the reason) or none.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = true, openWorldHint = false))
    public List<LineToMatch> unmatchedLines(McpTransportContext context,
                                            @McpToolParam(description = "The import id from bank_import_statement") String importId,
                                            @McpToolParam(required = false, description = "At most this many lines (default 40)") Integer limit) {
        ApiTokenPrincipal caller = McpCaller.require(context, "bank:read", "bank:write");
        UUID iid = uuid(importId, "importId");
        return runner.read(caller, () -> bank.unmatchedOfImport(iid, limit == null ? 40 : limit).stream().map(l -> {
            BankDtos.Candidate c = l.best();
            return new LineToMatch(l.line().id(), l.line().bookingDate(), l.line().description(), l.line().amount(),
                    c == null ? null : new Candidate(c.kind(), c.id(), c.label(), c.partnerName(), c.outstanding(), c.score(), c.reason()));
        }).toList(), "PAYMENTS_READ");
    }

    @McpTool(name = "bank_match_lines",
            description = "Match bank lines to what they settle: each with the kind and id of a candidate from "
                    + "bank_unmatched_lines. Each line is matched on its own; the result says which succeeded.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = false, idempotentHint = true,
                    openWorldHint = false))
    public List<MatchOutcome> matchLines(McpTransportContext context,
                                         @McpToolParam(description = "The matches: transactionId, kind and id of each") List<LineMatch> matches) {
        ApiTokenPrincipal caller = McpCaller.require(context, "bank:write");
        if (matches == null || matches.isEmpty()) throw new McpCaller.McpToolException("matches is required");
        if (matches.size() > 100) throw new McpCaller.McpToolException("At most 100 matches at a time");
        List<MatchOutcome> out = new ArrayList<>();
        for (LineMatch m : matches) {
            try {
                UUID tid = uuid(m.transactionId(), "transactionId");
                UUID target = uuid(m.id(), "id");
                String kind = m.kind() == null ? "" : m.kind().strip();
                BankDtos.Transaction t = runner.write(caller, () -> bank.match(tid, new BankDtos.MatchRequest(kind, target)),
                        "PAYMENTS_WRITE");
                out.add(new MatchOutcome(m.transactionId(), true, t.matchLabel(), null));
            } catch (RuntimeException e) {
                out.add(new MatchOutcome(m.transactionId(), false, null, e.getMessage()));
            }
        }
        return out;
    }

    private static UUID uuid(String value, String field) {
        try {
            return UUID.fromString(value == null ? "" : value.strip());
        } catch (IllegalArgumentException e) {
            throw new McpCaller.McpToolException(field + " must be an id");
        }
    }
}
