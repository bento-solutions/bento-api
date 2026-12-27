package com.bento.crm.mcp;

import com.bento.crm.apitoken.security.ApiTokenPrincipal;
import com.bento.crm.delivery.dto.DeliveryNoteDtos;
import com.bento.crm.delivery.service.DeliveryNoteService;
import com.bento.crm.file.repository.StoredFileRepository;
import com.bento.crm.invoice.dto.AdvanceInvoiceRequest;
import com.bento.crm.invoice.dto.CreateInvoiceRequest;
import com.bento.crm.invoice.dto.CreditNoteRequest;
import com.bento.crm.invoice.dto.RecurringInvoiceRequest;
import com.bento.crm.invoice.dto.RecurringInvoiceResponse;
import com.bento.crm.invoice.model.Invoice;
import com.bento.crm.invoice.model.RecurringInvoice;
import com.bento.crm.invoice.service.InvoiceMailer;
import com.bento.crm.invoice.service.InvoiceReminderService;
import com.bento.crm.invoice.service.InvoiceService;
import com.bento.crm.invoice.service.RecurringInvoiceService;
import com.bento.crm.partner.model.Partner;
import com.bento.crm.partner.repository.PartnerRepository;
import com.bento.crm.proposal.dto.CreateProposalRequest;
import com.bento.crm.proposal.model.Proposal;
import com.bento.crm.proposal.service.ProposalService;
import io.modelcontextprotocol.common.McpTransportContext;
import lombok.RequiredArgsConstructor;
import org.springaicommunity.mcp.annotation.McpTool;
import org.springaicommunity.mcp.annotation.McpToolParam;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Sales documents for an agent or the assistant: quotes (devis), advance invoices (acomptes), the
 * final invoice of a signed quote with its advances deducted, issuing drafts, credit notes,
 * payment reminders, recurring invoices and delivery notes. The same services as the screens;
 * nothing here deletes, and only invoices_send_reminders (and a recurring invoice with
 * autoSend) emails customers.
 */
@Component
@RequiredArgsConstructor
public class BentoSalesTools {

    private static final int MAX_ROWS = 100;
    private static final EnumSet<Invoice.Status> REMINDABLE =
            EnumSet.of(Invoice.Status.SENT, Invoice.Status.PARTIALLY_PAID, Invoice.Status.OVERDUE);

    private final McpRunner runner;
    private final ProposalService proposalService;
    private final InvoiceService invoiceService;
    private final InvoiceReminderService reminderService;
    private final InvoiceMailer invoiceMailer;
    private final RecurringInvoiceService recurringService;
    private final DeliveryNoteService deliveryNoteService;
    private final PartnerRepository partnerRepository;
    private final StoredFileRepository fileRepository;

    // --- Records -------------------------------------------------------------------------------

    public record QuoteSummary(UUID id, String title, UUID partnerId, BigDecimal amountHt, String status,
                               LocalDate expectedClosingDate, Instant confirmedAt, String signedFileId, boolean withVat) {
        static QuoteSummary of(Proposal p) {
            return new QuoteSummary(p.getId(), p.getTitle(), p.getPartnerId(), p.getOpportunityValue(),
                    p.getStatus() == null ? null : p.getStatus().name(), p.getExpectedClosingDate(), p.getConfirmedAt(),
                    p.getConfirmationAttachmentFileId(), p.isWithVat());
        }
    }

    public record Deduction(UUID advanceInvoiceId, String number, BigDecimal base, BigDecimal vat) {}

    public record SalesInvoice(UUID id, String number, String kind, String status, UUID partnerId, UUID proposalId,
                               UUID dealId, LocalDate invoiceDate, LocalDate dueDate, BigDecimal subtotal, BigDecimal tax,
                               BigDecimal total, List<Deduction> advancesDeducted, UUID creditedInvoiceId) {
        static SalesInvoice of(Invoice i) {
            List<Deduction> deductions = new ArrayList<>();
            if (i.getAdvanceDeductions() != null) {
                for (Map<String, Object> d : i.getAdvanceDeductions()) {
                    Object id = d.get("advanceInvoiceId");
                    deductions.add(new Deduction(id == null ? null : UUID.fromString(id.toString()),
                            d.get("number") == null ? null : d.get("number").toString(), money(d.get("base")),
                            money(d.get("vat"))));
                }
            }
            return new SalesInvoice(i.getId(), i.getInvoiceNumber(), enumName(i.getKind()), enumName(i.getStatus()),
                    i.getPartnerId(), i.getSourceProposalId(), i.getDealId(), i.getInvoiceDate(), i.getDueDate(),
                    i.getSubtotal(), i.getTax(), i.getTotal(), deductions, i.getCreditedInvoiceId());
        }
    }

    /** One invoice line; amounts before VAT. */
    public record LineInput(String description, BigDecimal quantity, BigDecimal unitPrice, BigDecimal vatRatePercent) {}

    public record ReminderOutcome(String invoiceId, String number, boolean sent, String reason) {}

    public record RemindersResult(String mode, int remindersSent, int markedOverdue, int skippedNoEmail,
                                  List<ReminderOutcome> invoices) {}

    public record RecurringSummary(UUID id, String name, UUID partnerId, String frequency, Integer intervalCount,
                                   LocalDate startDate, LocalDate endDate, LocalDate nextRunDate, String status,
                                   Boolean autoSend, BigDecimal subtotal, BigDecimal tax, BigDecimal total) {
        static RecurringSummary of(RecurringInvoiceResponse r) {
            return new RecurringSummary(r.getId(), r.getName(), r.getPartnerId(), enumName(r.getFrequency()),
                    r.getIntervalCount(), r.getStartDate(), r.getEndDate(), r.getNextRunDate(), enumName(r.getStatus()),
                    r.getAutoSend(), r.getSubtotal(), r.getTax(), r.getTotal());
        }
    }

    /** One delivered item: quantity and unit, no price. */
    public record DeliveryLineInput(String description, BigDecimal quantity, String unit) {}

    public record DeliveryNoteSummary(UUID id, String number, String status, UUID partnerId, String partnerName,
                                      UUID dealId, LocalDate date, int lines, UUID invoiceId) {
        static DeliveryNoteSummary of(DeliveryNoteDtos.DeliveryNote n) {
            return new DeliveryNoteSummary(n.id(), n.number(), n.status(), n.partnerId(), n.partnerName(), n.dealId(),
                    n.date(), n.lines() == null ? 0 : n.lines().size(), n.invoiceId());
        }
    }

    // --- Quotes (devis) ------------------------------------------------------------------------

    @McpTool(name = "quotes_list",
            description = "List quotes (devis), newest first: title, customer, amount before VAT, status (DRAFT, SENT, "
                    + "CONFIRMED = signed, REJECTED, EXPIRED), the signed copy's file id and withVat (false: the quote "
                    + "is without VAT, its amount before VAT is the total to pay).",
            annotations = @McpTool.McpAnnotations(readOnlyHint = true, openWorldHint = false))
    public List<QuoteSummary> listQuotes(
            McpTransportContext context,
            @McpToolParam(required = false, description = "Only this customer's (partner id)") String partnerId,
            @McpToolParam(required = false, description = "DRAFT, SENT, CONFIRMED, REJECTED or EXPIRED") String status,
            @McpToolParam(required = false, description = "Results, 1-100 (default 25)") Integer limit) {
        ApiTokenPrincipal caller = McpCaller.require(context, "sales:read", "sales:write");
        UUID partner = optionalUuid(partnerId, "partnerId");
        Proposal.ProposalStatus st = status == null || status.isBlank() ? null
                : parse(Proposal.ProposalStatus.class, status, "status");
        int size = limit == null || limit < 1 ? 25 : Math.min(limit, MAX_ROWS);
        boolean filter = partner != null || st != null;
        return runner.read(caller, () -> proposalService.listProposals(
                        PageRequest.of(0, filter ? 500 : size, Sort.by(Sort.Direction.DESC, "createdAt")))
                .getContent().stream()
                .filter(p -> partner == null || partner.equals(p.getPartnerId()))
                .filter(p -> st == null || st == p.getStatus())
                .limit(size)
                .map(QuoteSummary::of)
                .toList(), "PROPOSALS_READ");
    }

    @McpTool(name = "quotes_create",
            description = "Create a quote (devis) for a customer: a title and its lines (description, quantity, unit "
                    + "price before VAT, VAT rate), or just an amount before VAT when there are no lines to keep. An "
                    + "introduction is printed under the title. With withVat=false the quote is sent without VAT: no VAT "
                    + "is added to any line, whatever its rate, and the total to pay is the amount before VAT; the "
                    + "default is with VAT. With signedFileId (the id of the signed copy the person "
                    + "already attached in Bento) it is recorded as signed (CONFIRMED); otherwise it is a DRAFT. Find "
                    + "the customer with crm_search_partners first.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = false, openWorldHint = false))
    public QuoteSummary createQuote(
            McpTransportContext context,
            @McpToolParam(description = "Customer partner id") String partnerId,
            @McpToolParam(description = "Title of the quote") String title,
            @McpToolParam(required = false, description = "Amount before VAT (HT); leave out when lines are given") BigDecimal amount,
            @McpToolParam(required = false, description = "Expected closing date, YYYY-MM-DD") String date,
            @McpToolParam(required = false, description = "Id of the signed copy already stored in Bento; marks the quote signed")
            String signedFileId,
            @McpToolParam(required = false, description = "Lines: description, quantity, unitPrice (before VAT), vatRatePercent") List<LineInput> lines,
            @McpToolParam(required = false, description = "Introduction printed under the title") String introduction,
            @McpToolParam(required = false, description = "false to send the quote without VAT (sans TVA); default true, with VAT")
            Boolean withVat) {
        ApiTokenPrincipal caller = McpCaller.require(context, "sales:write");
        UUID partner = uuid(partnerId, "partnerId");
        String t = required(title, "title");
        List<Map<String, Object>> quoteLines = new java.util.ArrayList<>();
        BigDecimal fromLines = BigDecimal.ZERO;
        if (lines != null) {
            for (LineInput l : lines) {
                if (l == null || l.description() == null || l.description().isBlank()) {
                    throw new McpCaller.McpToolException("every line needs a description");
                }
                BigDecimal qty = l.quantity() == null ? BigDecimal.ONE : l.quantity();
                BigDecimal price = l.unitPrice() == null ? BigDecimal.ZERO : l.unitPrice();
                if (qty.signum() <= 0 || price.signum() < 0) {
                    throw new McpCaller.McpToolException("line quantities must be above zero and prices zero or more");
                }
                BigDecimal total = qty.multiply(price).setScale(2, RoundingMode.HALF_UP);
                Map<String, Object> line = new java.util.LinkedHashMap<>();
                line.put("product", "");
                line.put("description", l.description().strip());
                line.put("qty", qty);
                line.put("unitPrice", price);
                line.put("total", total);
                // Stored as a fraction (0.2), as invoice lines are; the quote's PDF reads either.
                if (l.vatRatePercent() != null) {
                    line.put("vatRate", l.vatRatePercent().divide(new BigDecimal("100"), 4, RoundingMode.HALF_UP));
                }
                quoteLines.add(line);
                fromLines = fromLines.add(total);
            }
        }
        if (quoteLines.isEmpty() && amount == null) {
            throw new McpCaller.McpToolException("give the lines or an amount");
        }
        if (amount != null && amount.signum() < 0) {
            throw new McpCaller.McpToolException("amount must be zero or more");
        }
        BigDecimal value = quoteLines.isEmpty() ? amount : fromLines;
        LocalDate d = date(date, "date");
        UUID file = optionalUuid(signedFileId, "signedFileId");
        return runner.write(caller, () -> {
            requirePartner(caller, partner);
            if (file != null && fileRepository.findByOrganizationIdAndId(caller.organizationId(), file).isEmpty()) {
                throw new McpCaller.McpToolException("No stored file with that signedFileId");
            }
            CreateProposalRequest r = new CreateProposalRequest();
            r.setPartnerId(partner);
            r.setTitle(t);
            r.setOpportunityValue(value.setScale(2, RoundingMode.HALF_UP));
            r.setExpectedClosingDate(d);
            if (!quoteLines.isEmpty()) r.setLines(quoteLines);
            r.setIntroduction(blankToNull(introduction));
            r.setWithVat(!Boolean.FALSE.equals(withVat));
            if (file != null) {
                r.setStatus(Proposal.ProposalStatus.CONFIRMED);
                r.setConfirmationMethod("SIGNED_COPY");
                r.setConfirmationAttachmentFileId(file.toString());
                r.setConfirmedAt(Instant.now());
                r.setClosingProbability(100);
            } else {
                r.setStatus(Proposal.ProposalStatus.DRAFT);
            }
            return QuoteSummary.of(proposalService.createProposal(r));
        }, "PROPOSALS_CREATE");
    }

    // --- Invoices from sales -------------------------------------------------------------------

    @McpTool(name = "invoices_create_advance",
            description = "Create an advance invoice (facture d'acompte) on a quote or a deal: either an amount (before "
                    + "VAT unless amountIncludesVat) or a percent of the quote's or deal's amount. It is a DRAFT: issue "
                    + "it with invoices_issue before it can be deducted from the final invoice.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = false, openWorldHint = false))
    public SalesInvoice createAdvance(
            McpTransportContext context,
            @McpToolParam(required = false, description = "Quote id, from quotes_list") String proposalId,
            @McpToolParam(required = false, description = "Deal id, when the advance is on a deal") String dealId,
            @McpToolParam(required = false, description = "Customer partner id (default: the quote's customer)") String partnerId,
            @McpToolParam(required = false, description = "Amount, before VAT unless amountIncludesVat") BigDecimal amount,
            @McpToolParam(required = false, description = "Percent of the quote's or deal's amount, instead of amount") BigDecimal percent,
            @McpToolParam(required = false, description = "true when amount includes VAT (TTC)") Boolean amountIncludesVat,
            @McpToolParam(required = false, description = "Invoice date, YYYY-MM-DD (default today)") String date,
            @McpToolParam(required = false, description = "Due date, YYYY-MM-DD") String dueDate,
            @McpToolParam(required = false, description = "Line label (default: Acompte sur devis ...)") String label) {
        ApiTokenPrincipal caller = McpCaller.require(context, "invoices:write");
        UUID proposal = optionalUuid(proposalId, "proposalId");
        UUID deal = optionalUuid(dealId, "dealId");
        UUID partner = optionalUuid(partnerId, "partnerId");
        if (proposal == null && deal == null) {
            throw new McpCaller.McpToolException("Give the quote (proposalId) or the deal (dealId)");
        }
        LocalDate d = date(date, "date");
        LocalDate due = date(dueDate, "dueDate");
        return runner.write(caller, () -> {
            UUID p = partner;
            if (p == null && proposal != null) p = proposalService.getProposal(proposal).getPartnerId();
            if (p == null) throw new McpCaller.McpToolException("Give the customer (partnerId)");
            Invoice created = invoiceService.createAdvance(new AdvanceInvoiceRequest(p, deal, proposal, amount, percent,
                    amountIncludesVat, null, d, due, blankToNull(label), Invoice.InvoiceType.CUSTOMER));
            return SalesInvoice.of(created);
        }, "INVOICES_CREATE");
    }

    @McpTool(name = "invoices_from_quote",
            description = "Create the customer invoice for a signed quote, deducting every issued advance of that quote "
                    + "that is not yet deducted. Without lines it bills the quote's amount on one line. It is a DRAFT "
                    + "unless issue=true. Show the person the amounts and get their yes before calling.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = false, openWorldHint = false))
    public SalesInvoice invoiceFromQuote(
            McpTransportContext context,
            @McpToolParam(description = "Quote id, from quotes_list") String proposalId,
            @McpToolParam(required = false, description = "Lines instead of the quote's amount: description, quantity, "
                    + "unitPrice (before VAT), vatRatePercent") List<LineInput> lines,
            @McpToolParam(required = false, description = "VAT rate in percent for the single line (default: the "
                    + "customer's usual rate)") BigDecimal vatRatePercent,
            @McpToolParam(required = false, description = "Invoice date, YYYY-MM-DD (default today)") String invoiceDate,
            @McpToolParam(required = false, description = "Due date, YYYY-MM-DD (default 30 days later)") String dueDate,
            @McpToolParam(required = false, description = "false to not deduct the advances (default true)") Boolean deductAdvances,
            @McpToolParam(required = false, description = "true to issue it now; default false (draft)") Boolean issue) {
        ApiTokenPrincipal caller = McpCaller.require(context, "invoices:write");
        UUID proposal = uuid(proposalId, "proposalId");
        LocalDate d = date(invoiceDate, "invoiceDate");
        LocalDate due = date(dueDate, "dueDate");
        return runner.write(caller, () -> {
            Proposal q = proposalService.getProposal(proposal);
            if (q.getStatus() == Proposal.ProposalStatus.REJECTED || q.getStatus() == Proposal.ProposalStatus.EXPIRED) {
                throw new McpCaller.McpToolException("This quote is " + q.getStatus().name().toLowerCase(Locale.ROOT));
            }
            Partner partner = requirePartner(caller, q.getPartnerId());
            List<Map<String, Object>> maps;
            if (lines != null && !lines.isEmpty()) {
                maps = lineMaps(lines);
            } else {
                if (q.getOpportunityValue() == null || q.getOpportunityValue().signum() <= 0) {
                    throw new McpCaller.McpToolException("The quote has no amount: give the lines");
                }
                maps = lineMaps(List.of(new LineInput(q.getTitle(), BigDecimal.ONE, q.getOpportunityValue(), vatRatePercent)));
            }
            CreateInvoiceRequest r = new CreateInvoiceRequest();
            r.setType(Invoice.InvoiceType.CUSTOMER);
            r.setKind(Invoice.Kind.INVOICE);
            r.setPartnerId(partner.getId());
            r.setSourceProposalId(q.getId());
            r.setStatus(Boolean.TRUE.equals(issue) ? Invoice.Status.SENT : Invoice.Status.DRAFT);
            LocalDate day = d == null ? LocalDate.now() : d;
            r.setInvoiceDate(day);
            r.setDueDate(due == null ? day.plusDays(30) : due);
            r.setCustomerName(displayName(partner));
            r.setLines(maps);
            r.setDeductAdvances(!Boolean.FALSE.equals(deductAdvances));
            return SalesInvoice.of(invoiceService.createInvoice(caller.organizationId(), r));
        }, "INVOICES_CREATE");
    }

    @McpTool(name = "invoices_issue",
            description = "Issue a DRAFT customer invoice or advance invoice: it becomes SENT and is posted to the "
                    + "ledger, after which it can only be corrected with a credit note. Nothing is emailed. Get the "
                    + "person's yes before calling.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = false, openWorldHint = false))
    public SalesInvoice issue(McpTransportContext context,
                              @McpToolParam(description = "Id of the draft invoice") String invoiceId) {
        ApiTokenPrincipal caller = McpCaller.require(context, "invoices:write");
        UUID id = uuid(invoiceId, "invoiceId");
        return runner.write(caller, () -> {
            Invoice i = invoiceService.getInvoice(id);
            if (i.getStatus() != Invoice.Status.DRAFT) {
                throw new McpCaller.McpToolException("Invoice " + i.getInvoiceNumber() + " is already issued ("
                        + i.getStatus() + ")");
            }
            // The same save as the invoice screen's "issue": the invoice as it is, with status SENT.
            CreateInvoiceRequest r = new CreateInvoiceRequest();
            r.setType(i.getType());
            r.setPartnerId(i.getPartnerId());
            r.setDealId(i.getDealId());
            r.setPurchaseOrderId(i.getPurchaseOrderId());
            r.setStatus(Invoice.Status.SENT);
            r.setInvoiceNumber(i.getInvoiceNumber());
            r.setInvoiceDate(i.getInvoiceDate());
            r.setDueDate(i.getDueDate());
            r.setCustomerAccount(i.getCustomerAccount());
            r.setCustomerName(i.getCustomerName());
            r.setDeliveryAddress(i.getDeliveryAddress());
            r.setVatNumber(i.getVatNumber());
            r.setSubtotal(i.getSubtotal());
            r.setTax(i.getTax());
            r.setTotal(i.getTotal());
            r.setLines(i.getLines() == null ? null : new ArrayList<>(i.getLines()));
            r.setKind(i.getKind());
            r.setSourceProposalId(i.getSourceProposalId());
            return SalesInvoice.of(invoiceService.updateInvoice(id, r));
        }, "INVOICES_WRITE");
    }

    @McpTool(name = "invoices_create_credit_note",
            description = "Issue a credit note (avoir) against an issued invoice: the whole invoice by default, or only "
                    + "the lines given. It is issued and posted at once. A reason is required. Get the person's yes "
                    + "before calling.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = false, openWorldHint = false))
    public SalesInvoice creditNote(
            McpTransportContext context,
            @McpToolParam(description = "Id of the issued invoice to credit") String invoiceId,
            @McpToolParam(description = "Why it is credited (shown on the credit note)") String reason,
            @McpToolParam(required = false, description = "Only these lines (partial credit): description, quantity, "
                    + "unitPrice (before VAT), vatRatePercent. Leave out to credit the whole invoice") List<LineInput> lines,
            @McpToolParam(required = false, description = "Credit note date, YYYY-MM-DD (default today)") String date) {
        ApiTokenPrincipal caller = McpCaller.require(context, "invoices:write");
        UUID id = uuid(invoiceId, "invoiceId");
        String why = required(reason, "reason");
        LocalDate d = date(date, "date");
        return runner.write(caller, () -> SalesInvoice.of(invoiceService.issueCreditNote(id,
                new CreditNoteRequest(lines == null || lines.isEmpty() ? null : lineMaps(lines), why, d))), "INVOICES_CREATE");
    }

    @McpTool(name = "invoices_send_reminders",
            description = "Send payment reminders (relances): this EMAILS CUSTOMERS. With invoiceIds, one reminder for "
                    + "each of those unpaid issued invoices (find them with invoices_list overdueOnly=true). Without, it "
                    + "runs today's automatic reminders (only if they are switched on in Bento). Name the invoices and "
                    + "get the person's yes before calling.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = false, openWorldHint = true))
    public RemindersResult sendReminders(
            McpTransportContext context,
            @McpToolParam(required = false, description = "Ids of the invoices to remind") List<String> invoiceIds,
            @McpToolParam(required = false, description = "Wording instead of the default reminder text") String message) {
        ApiTokenPrincipal caller = McpCaller.require(context, "invoices:write");
        if (invoiceIds == null || invoiceIds.isEmpty()) {
            return runner.write(caller, () -> {
                InvoiceReminderService.RunResult r = reminderService.runNow();
                return new RemindersResult("AUTOMATIC", r.remindersSent(), r.markedOverdue(), r.skippedNoEmail(), List.of());
            }, "INVOICES_WRITE");
        }
        if (invoiceIds.size() > MAX_ROWS) throw new McpCaller.McpToolException("At most 100 invoices at a time");
        List<UUID> ids = invoiceIds.stream().map(s -> uuid(s, "invoiceIds")).toList();
        return runner.write(caller, () -> {
            List<ReminderOutcome> outcomes = new ArrayList<>();
            List<UUID> toSend = new ArrayList<>();
            int noEmail = 0;
            for (UUID id : ids) {
                Invoice i;
                try {
                    i = invoiceService.getInvoice(id);
                } catch (RuntimeException e) {
                    outcomes.add(new ReminderOutcome(id.toString(), null, false, "Invoice not found"));
                    continue;
                }
                if (i.getType() != Invoice.InvoiceType.CUSTOMER || i.getKind() == Invoice.Kind.CREDIT_NOTE
                        || !REMINDABLE.contains(i.getStatus())) {
                    outcomes.add(new ReminderOutcome(id.toString(), i.getInvoiceNumber(), false,
                            "Not an unpaid issued customer invoice (" + i.getStatus() + ")"));
                    continue;
                }
                if (invoiceMailer.recipientFor(i).isEmpty()) {
                    noEmail++;
                    outcomes.add(new ReminderOutcome(id.toString(), i.getInvoiceNumber(), false, "The customer has no email"));
                    continue;
                }
                toSend.add(id);
                outcomes.add(new ReminderOutcome(id.toString(), i.getInvoiceNumber(), true, null));
            }
            int sent = toSend.isEmpty() ? 0 : invoiceService.sendReminders(toSend, "email", blankToNull(message));
            return new RemindersResult("SELECTED", sent, 0, noEmail, outcomes);
        }, "INVOICES_WRITE");
    }

    @McpTool(name = "invoices_create_recurring",
            description = "Set up a recurring customer invoice: the same lines billed every period from the start date. "
                    + "Each invoice is a draft unless autoSend=true, which issues and EMAILS it to the customer.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = false, openWorldHint = false))
    public RecurringSummary createRecurring(
            McpTransportContext context,
            @McpToolParam(description = "Customer partner id") String partnerId,
            @McpToolParam(description = "Name, e.g. 'Maintenance mensuelle'") String name,
            @McpToolParam(description = "WEEKLY, MONTHLY, QUARTERLY or YEARLY") String frequency,
            @McpToolParam(description = "First invoice date, YYYY-MM-DD (today or later)") String startDate,
            @McpToolParam(description = "Lines: description, quantity, unitPrice (before VAT), vatRatePercent") List<LineInput> lines,
            @McpToolParam(required = false, description = "Last date to bill, YYYY-MM-DD (default: no end)") String endDate,
            @McpToolParam(required = false, description = "Every N periods, 1-24 (default 1)") Integer intervalCount,
            @McpToolParam(required = false, description = "Days to pay, 0-365 (default 30)") Integer paymentTermsDays,
            @McpToolParam(required = false, description = "true to issue and email each invoice; default false") Boolean autoSend) {
        ApiTokenPrincipal caller = McpCaller.require(context, "invoices:write");
        UUID partner = uuid(partnerId, "partnerId");
        String n = required(name, "name");
        RecurringInvoice.Frequency f = parse(RecurringInvoice.Frequency.class, frequency, "frequency");
        LocalDate start = date(startDate, "startDate");
        if (start == null) throw new McpCaller.McpToolException("startDate is required");
        LocalDate end = date(endDate, "endDate");
        if (lines == null || lines.isEmpty()) throw new McpCaller.McpToolException("Give at least one line");
        if (intervalCount != null && (intervalCount < 1 || intervalCount > 24)) {
            throw new McpCaller.McpToolException("intervalCount is between 1 and 24");
        }
        if (paymentTermsDays != null && (paymentTermsDays < 0 || paymentTermsDays > 365)) {
            throw new McpCaller.McpToolException("paymentTermsDays is between 0 and 365");
        }
        return runner.write(caller, () -> {
            Partner p = requirePartner(caller, partner);
            RecurringInvoiceRequest r = new RecurringInvoiceRequest();
            r.setPartnerId(partner);
            r.setType(Invoice.InvoiceType.CUSTOMER);
            r.setName(n);
            r.setFrequency(f);
            r.setIntervalCount(intervalCount);
            r.setStartDate(start);
            r.setEndDate(end);
            r.setPaymentTermsDays(paymentTermsDays);
            r.setAutoSend(Boolean.TRUE.equals(autoSend));
            r.setCustomerName(displayName(p));
            r.setLines(lineMaps(lines));
            return RecurringSummary.of(recurringService.toResponse(recurringService.create(r)));
        }, "INVOICES_CREATE");
    }

    // --- Delivery notes (bons de livraison) ----------------------------------------------------

    @McpTool(name = "delivery_notes_list",
            description = "List delivery notes (bons de livraison), newest first: number, status (DRAFT, DELIVERED, "
                    + "INVOICED, CANCELLED), customer, deal and date.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = true, openWorldHint = false))
    public List<DeliveryNoteSummary> listDeliveryNotes(
            McpTransportContext context,
            @McpToolParam(required = false, description = "Only this customer's (partner id)") String partnerId,
            @McpToolParam(required = false, description = "Only this deal's (deal id)") String dealId,
            @McpToolParam(required = false, description = "DRAFT, DELIVERED, INVOICED or CANCELLED") String status,
            @McpToolParam(required = false, description = "Results, 1-100 (default 25)") Integer limit) {
        ApiTokenPrincipal caller = McpCaller.require(context, "invoices:read", "invoices:write");
        UUID partner = optionalUuid(partnerId, "partnerId");
        UUID deal = optionalUuid(dealId, "dealId");
        String st = status == null || status.isBlank() ? null : status.strip().toUpperCase(Locale.ROOT);
        int size = limit == null || limit < 1 ? 25 : Math.min(limit, MAX_ROWS);
        return runner.read(caller, () -> deliveryNoteService.list(partner, deal, null, st, 0, size).getContent().stream()
                .map(DeliveryNoteSummary::of).toList(), "INVOICES_READ");
    }

    @McpTool(name = "delivery_notes_create",
            description = "Create a DRAFT delivery note (bon de livraison) for a customer: the items and quantities "
                    + "delivered, no prices. With only a dealId (no lines), it takes the deal's customer and order "
                    + "lines, dated today. Its number "
                    + "is given when it is marked delivered in Bento.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = false, openWorldHint = false))
    public DeliveryNoteSummary createDeliveryNote(
            McpTransportContext context,
            @McpToolParam(required = false, description = "Customer partner id (default: the deal's customer)") String partnerId,
            @McpToolParam(required = false, description = "Deal id, if it delivers a deal") String dealId,
            @McpToolParam(required = false, description = "Items: description, quantity, unit (e.g. 'pcs', 'kg')")
            List<DeliveryLineInput> lines,
            @McpToolParam(required = false, description = "Delivery date, YYYY-MM-DD (default today)") String date,
            @McpToolParam(required = false, description = "Notes printed on the note") String notes) {
        ApiTokenPrincipal caller = McpCaller.require(context, "invoices:write");
        UUID partner = optionalUuid(partnerId, "partnerId");
        UUID deal = optionalUuid(dealId, "dealId");
        LocalDate d = date(date, "date");
        boolean noLines = lines == null || lines.isEmpty();
        if (noLines && deal == null) throw new McpCaller.McpToolException("Give the items delivered (lines) or a dealId");
        if (partner == null && deal == null) throw new McpCaller.McpToolException("Give the customer (partnerId) or a dealId");
        return runner.write(caller, () -> {
            if (noLines) {
                // The deal's order lines, its customer and today's date, as the deal screen does.
                return DeliveryNoteSummary.of(deliveryNoteService.createFromDeal(deal));
            }
            List<DeliveryNoteDtos.Line> items = new ArrayList<>();
            for (DeliveryLineInput l : lines) {
                if (l == null || l.description() == null || l.description().isBlank()) {
                    throw new McpCaller.McpToolException("Each line needs a description");
                }
                items.add(new DeliveryNoteDtos.Line(l.description().strip(),
                        l.quantity() == null || l.quantity().signum() <= 0 ? BigDecimal.ONE : l.quantity(),
                        blankToNull(l.unit()), null));
            }
            return DeliveryNoteSummary.of(deliveryNoteService.create(
                    new DeliveryNoteDtos.DeliveryNoteRequest(partner, deal, null, d, items, blankToNull(notes))));
        }, "INVOICES_CREATE");
    }

    // --- Helpers -------------------------------------------------------------------------------

    private Partner requirePartner(ApiTokenPrincipal caller, UUID id) {
        return partnerRepository.findByOrganizationIdAndId(caller.organizationId(), id)
                .orElseThrow(() -> new McpCaller.McpToolException("Partner not found"));
    }

    private static List<Map<String, Object>> lineMaps(List<LineInput> lines) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (LineInput l : lines) {
            if (l == null || l.unitPrice() == null) {
                throw new McpCaller.McpToolException("Each line needs a unitPrice");
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("description", l.description() == null ? "" : l.description());
            m.put("qty", l.quantity() == null || l.quantity().signum() <= 0 ? BigDecimal.ONE : l.quantity());
            m.put("unitPrice", l.unitPrice());
            if (l.vatRatePercent() != null) {
                m.put("vatRate", l.vatRatePercent().divide(new BigDecimal("100"), 4, RoundingMode.HALF_UP));
            }
            out.add(m);
        }
        return out;
    }

    private static String displayName(Partner p) {
        return p.getCompanyName() != null && !p.getCompanyName().isBlank() ? p.getCompanyName() : p.getName();
    }

    private static BigDecimal money(Object v) {
        if (v == null) return null;
        if (v instanceof BigDecimal b) return b;
        try {
            return new BigDecimal(v.toString());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String enumName(Enum<?> e) {
        return e == null ? null : e.name();
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }

    private static String required(String s, String field) {
        if (s == null || s.isBlank()) throw new McpCaller.McpToolException(field + " is required");
        return s.strip();
    }

    private static <E extends Enum<E>> E parse(Class<E> type, String value, String field) {
        try {
            return Enum.valueOf(type, value == null ? "" : value.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new McpCaller.McpToolException(field + " must be one of " + java.util.Arrays.toString(type.getEnumConstants()));
        }
    }

    private static LocalDate date(String value, String field) {
        if (value == null || value.isBlank()) return null;
        try {
            return LocalDate.parse(value.strip());
        } catch (DateTimeParseException e) {
            throw new McpCaller.McpToolException(field + " must be a date, YYYY-MM-DD");
        }
    }

    private static UUID optionalUuid(String value, String field) {
        return value == null || value.isBlank() ? null : uuid(value, field);
    }

    private static UUID uuid(String value, String field) {
        try {
            return UUID.fromString(value == null ? "" : value.strip());
        } catch (IllegalArgumentException e) {
            throw new McpCaller.McpToolException(field + " must be an id");
        }
    }
}
