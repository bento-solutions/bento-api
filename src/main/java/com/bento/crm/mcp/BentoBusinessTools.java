package com.bento.crm.mcp;

import com.bento.crm.apitoken.security.ApiTokenPrincipal;
import com.bento.crm.cashplan.CashPlanDtos;
import com.bento.crm.cashplan.CashPlanService;
import com.bento.crm.common.model.RelatedEntityType;
import com.bento.crm.drive.service.DriveService;
import com.bento.crm.file.model.StoredFile;
import com.bento.crm.file.repository.StoredFileRepository;
import com.bento.crm.inbound.service.VendorInvoiceBooker;
import com.bento.crm.invoice.dto.AgingReport;
import com.bento.crm.invoice.dto.CreateInvoiceRequest;
import com.bento.crm.invoice.model.Invoice;
import com.bento.crm.invoice.service.AgingService;
import com.bento.crm.invoice.service.InvoiceService;
import com.bento.crm.ledger.dto.LedgerClosingDtos;
import com.bento.crm.ledger.dto.LedgerDtos;
import com.bento.crm.ledger.service.LedgerReportService;
import com.bento.crm.ledger.service.LedgerVatService;
import com.bento.crm.partner.dto.CreatePartnerRequest;
import com.bento.crm.partner.model.Partner;
import com.bento.crm.partner.repository.PartnerRepository;
import com.bento.crm.partner.service.PartnerService;
import com.bento.crm.payroll.EmployeeService;
import com.bento.crm.payroll.PayrollCalculator;
import com.bento.crm.payroll.PayrollDtos;
import com.bento.crm.payroll.PayrollRunService;
import com.bento.crm.task.dto.CreateTaskRequest;
import com.bento.crm.task.dto.TaskResponse;
import com.bento.crm.task.model.Task;
import com.bento.crm.task.service.TaskService;
import io.modelcontextprotocol.common.McpTransportContext;
import lombok.RequiredArgsConstructor;
import org.springaicommunity.mcp.annotation.McpTool;
import org.springaicommunity.mcp.annotation.McpToolParam;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * The bookkeeping and back-office tools an agent (Claude Code, acting for a person) uses on
 * Bento: partners and vendors, customer invoices, vendor bills and their files, tasks, payroll,
 * and read-only ledger, VAT and cash figures.
 *
 * <p>Each tool checks the token's scope (what the person ticked on the token), then runs through
 * {@link McpRunner} with the token's organization and authorities, calling the same services as
 * the REST API. Nothing here deletes, sends an email, moves money or files a tax return.
 */
@Component
@RequiredArgsConstructor
public class BentoBusinessTools {

    private static final int MAX_ROWS = 100;

    private final McpRunner runner;
    private final PartnerService partnerService;
    private final PartnerRepository partnerRepository;
    private final InvoiceService invoiceService;
    private final AgingService agingService;
    private final VendorInvoiceBooker booker;
    private final com.bento.crm.ledger.service.ExpenseAccountService expenseAccounts;
    private final StoredFileRepository fileRepository;
    private final DriveService driveService;
    private final TaskService taskService;
    private final EmployeeService employeeService;
    private final PayrollRunService payrollRunService;
    private final PayrollCalculator payrollCalculator;
    private final LedgerReportService ledgerReports;
    private final LedgerVatService ledgerVat;
    private final CashPlanService cashPlanService;

    // --- Partners and vendors ------------------------------------------------------------------

    @McpTool(name = "crm_create_partner",
            description = "Create a contact: a customer, lead or vendor (supplier), with everything known about it. "
                    + "Search first with crm_search_partners so you do not create a duplicate. Its legal identifiers "
                    + "(ICE, IF, RC) and address go in crm_save_customer_card, its people in crm_add_contact. "
                    + "Returns the new partner.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = false, openWorldHint = false))
    public BentoMcpTools.PartnerSummary createPartner(
            McpTransportContext context,
            @McpToolParam(description = "VENDOR, CUSTOMER, LEAD or PROSPECT") String type,
            @McpToolParam(description = "Person or company name") String name,
            @McpToolParam(required = false, description = "Company name, if different from name") String companyName,
            @McpToolParam(required = false, description = "Email") String email,
            @McpToolParam(required = false, description = "Phone, international format if known") String phone,
            @McpToolParam(required = false, description = "City") String city,
            @McpToolParam(required = false, description = "Country (default Morocco)") String country,
            @McpToolParam(required = false, description = "Notes") String notes,
            @McpToolParam(required = false, description = "Pipeline stage: NEW, CONTACTED, ATTEMPTED_CONTACT, MEETING_SCHEDULED, QUALIFIED, PROPOSAL_SENT, CONFIRMED, CUSTOMER, LOST or DISQUALIFIED") String stage,
            @McpToolParam(required = false, description = "Where the contact came from: WEBSITE, TRADE_SHOW, LINKEDIN, CAMPAIGN, REFERRAL, COLD_CALL, INBOUND or OTHER") String source,
            @McpToolParam(required = false, description = "COLD, WARM or HOT") String temperature,
            @McpToolParam(required = false, description = "LOW, MEDIUM or HIGH") String priority,
            @McpToolParam(required = false, description = "Score, 0-100") Integer score,
            @McpToolParam(required = false, description = "User id of the person in charge") String assignedToUserId,
            @McpToolParam(required = false, description = "Expected deal value in MAD") BigDecimal estimatedDealValue,
            @McpToolParam(required = false, description = "Chance of closing, 0-100") Integer probability,
            @McpToolParam(required = false, description = "Expected closing date, YYYY-MM-DD") String expectedCloseDate,
            @McpToolParam(required = false, description = "Comments (what the team says about the contact)") String comments) {
        ApiTokenPrincipal caller = McpCaller.require(context, "partners:write");
        LocalDate closing = date(expectedCloseDate, "expectedCloseDate");
        UUID assignee = assignedToUserId == null || assignedToUserId.isBlank() ? null : uuid(assignedToUserId, "assignedToUserId");
        return runner.write(caller, () -> {
            CreatePartnerRequest r = new CreatePartnerRequest();
            r.setType(upper(type, "type"));
            r.setName(required(name, "name"));
            r.setCompanyName(blankToNull(companyName));
            r.setEmail(blankToNull(email));
            r.setPhone(blankToNull(phone));
            r.setCity(blankToNull(city));
            r.setCountry(country == null || country.isBlank() ? "Morocco" : country.strip());
            r.setNotes(blankToNull(notes));
            r.setSource(source == null || source.isBlank() ? "OTHER" : upper(source, "source"));
            if (stage != null && !stage.isBlank()) r.setStage(upper(stage, "stage"));
            if (temperature != null && !temperature.isBlank()) r.setTemperature(upper(temperature, "temperature"));
            if (priority != null && !priority.isBlank()) r.setPriority(upper(priority, "priority"));
            r.setScore(score);
            if (assignee != null) r.setAssignedToUserId(assignee.toString());
            r.setEstimatedDealValue(estimatedDealValue);
            r.setProbability(probability);
            r.setExpectedCloseDate(closing);
            r.setComments(blankToNull(comments));
            return BentoMcpTools.PartnerSummary.of(partnerService.createPartner(r));
        }, "PARTNERS_CREATE");
    }

    @McpTool(name = "crm_update_partner",
            description = "Change a contact's name, company, email, phone, city, country, notes, pipeline stage, source, "
                    + "temperature, priority, score, person in charge, expected deal or comments. Only the fields you "
                    + "pass change; the others keep their value.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = false, idempotentHint = true,
                    openWorldHint = false))
    public BentoMcpTools.PartnerSummary updatePartner(
            McpTransportContext context,
            @McpToolParam(description = "Partner id") String partnerId,
            @McpToolParam(required = false, description = "New name") String name,
            @McpToolParam(required = false, description = "New company name") String companyName,
            @McpToolParam(required = false, description = "New email") String email,
            @McpToolParam(required = false, description = "New phone") String phone,
            @McpToolParam(required = false, description = "New city") String city,
            @McpToolParam(required = false, description = "New country") String country,
            @McpToolParam(required = false, description = "New notes (replaces the old notes)") String notes,
            @McpToolParam(required = false, description = "Pipeline stage: NEW, CONTACTED, ATTEMPTED_CONTACT, MEETING_SCHEDULED, QUALIFIED, PROPOSAL_SENT, CONFIRMED, CUSTOMER, LOST or DISQUALIFIED") String stage,
            @McpToolParam(required = false, description = "Where the contact came from: WEBSITE, TRADE_SHOW, LINKEDIN, CAMPAIGN, REFERRAL, COLD_CALL, INBOUND or OTHER") String source,
            @McpToolParam(required = false, description = "COLD, WARM or HOT") String temperature,
            @McpToolParam(required = false, description = "LOW, MEDIUM or HIGH") String priority,
            @McpToolParam(required = false, description = "Score, 0-100") Integer score,
            @McpToolParam(required = false, description = "User id of the person in charge") String assignedToUserId,
            @McpToolParam(required = false, description = "Expected deal value in MAD") BigDecimal estimatedDealValue,
            @McpToolParam(required = false, description = "Chance of closing, 0-100") Integer probability,
            @McpToolParam(required = false, description = "Expected closing date, YYYY-MM-DD") String expectedCloseDate,
            @McpToolParam(required = false, description = "Comments (what the team says about the contact)") String comments) {
        ApiTokenPrincipal caller = McpCaller.require(context, "partners:write");
        UUID id = uuid(partnerId, "partnerId");
        LocalDate closing = date(expectedCloseDate, "expectedCloseDate");
        UUID assignee = assignedToUserId == null || assignedToUserId.isBlank() ? null : uuid(assignedToUserId, "assignedToUserId");
        return runner.write(caller, () -> {
            Partner p = partnerService.getPartner(id);
            CreatePartnerRequest r = requestFrom(p);
            if (name != null && !name.isBlank()) r.setName(name.strip());
            if (companyName != null) r.setCompanyName(blankToNull(companyName));
            if (email != null) r.setEmail(blankToNull(email));
            if (phone != null) r.setPhone(blankToNull(phone));
            if (city != null) r.setCity(blankToNull(city));
            if (country != null) r.setCountry(blankToNull(country));
            if (notes != null) r.setNotes(blankToNull(notes));
            if (stage != null && !stage.isBlank()) r.setStage(upper(stage, "stage"));
            if (source != null && !source.isBlank()) r.setSource(upper(source, "source"));
            if (temperature != null && !temperature.isBlank()) r.setTemperature(upper(temperature, "temperature"));
            if (priority != null && !priority.isBlank()) r.setPriority(upper(priority, "priority"));
            if (score != null) r.setScore(score);
            if (assignee != null) r.setAssignedToUserId(assignee.toString());
            if (estimatedDealValue != null) r.setEstimatedDealValue(estimatedDealValue);
            if (probability != null) r.setProbability(probability);
            if (closing != null) r.setExpectedCloseDate(closing);
            if (comments != null) r.setComments(blankToNull(comments));
            return BentoMcpTools.PartnerSummary.of(partnerService.updatePartner(id, r));
        }, "PARTNERS_WRITE");
    }

    // --- Invoices and bills --------------------------------------------------------------------

    public record InvoiceSummary(UUID id, String number, String type, String kind, String status, UUID partnerId,
                                 String partnerName, LocalDate invoiceDate, LocalDate dueDate, BigDecimal subtotal,
                                 BigDecimal tax, BigDecimal total, BigDecimal balanceDue, boolean overdue,
                                 String expenseAccount) {
    }

    public record InvoiceDetail(InvoiceSummary invoice, List<Map<String, Object>> lines, List<FileSummary> files) {
    }

    public record FileSummary(UUID id, String fileName, String contentType, Long size) {
    }

    @McpTool(name = "invoices_list",
            description = "List customer invoices (type CUSTOMER) or vendor bills (type VENDOR), newest first, with the "
                    + "balance still due. Use unpaidOnly or overdueOnly for what is still owed.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = true, openWorldHint = false))
    public List<InvoiceSummary> listInvoices(
            McpTransportContext context,
            @McpToolParam(description = "CUSTOMER for invoices, VENDOR for vendor bills") String type,
            @McpToolParam(required = false, description = "Search text: number or name") String query,
            @McpToolParam(required = false, description = "Only this partner's (partner id)") String partnerId,
            @McpToolParam(required = false, description = "DRAFT, SENT, PARTIALLY_PAID, PAID, OVERDUE or CREDITED") String status,
            @McpToolParam(required = false, description = "Invoice date from, YYYY-MM-DD") String fromDate,
            @McpToolParam(required = false, description = "Invoice date to, YYYY-MM-DD") String toDate,
            @McpToolParam(required = false, description = "Only those with a balance still due") Boolean unpaidOnly,
            @McpToolParam(required = false, description = "Only those past their due date with a balance due") Boolean overdueOnly,
            @McpToolParam(required = false, description = "Results, 1-100 (default 25)") Integer limit) {
        ApiTokenPrincipal caller = McpCaller.require(context, "invoices:read", "invoices:write");
        Invoice.InvoiceType invoiceType = parse(Invoice.InvoiceType.class, type, "type");
        Invoice.Status st = status == null || status.isBlank() ? null : parse(Invoice.Status.class, status, "status");
        UUID partner = partnerId == null || partnerId.isBlank() ? null : uuid(partnerId, "partnerId");
        LocalDate from = date(fromDate, "fromDate");
        LocalDate to = date(toDate, "toDate");
        int size = limit == null || limit < 1 ? 25 : Math.min(limit, MAX_ROWS);
        boolean filterDue = Boolean.TRUE.equals(unpaidOnly) || Boolean.TRUE.equals(overdueOnly);
        return runner.read(caller, () -> {
            var page = invoiceService.listInvoices(blankToNull(query), invoiceType, st, partner, from, to, null, null, null,
                    PageRequest.of(0, filterDue ? 500 : size, Sort.by(Sort.Direction.DESC, "invoiceDate", "createdAt")));
            Map<UUID, BigDecimal> paid = agingService.paidByInvoice(caller.organizationId());
            Map<UUID, BigDecimal> credited = agingService.creditedByInvoice(caller.organizationId());
            return page.getContent().stream()
                    .map(i -> summary(i, paid, credited))
                    .filter(s -> !Boolean.TRUE.equals(unpaidOnly) || s.balanceDue().signum() > 0)
                    .filter(s -> !Boolean.TRUE.equals(overdueOnly) || s.overdue())
                    .limit(size)
                    .toList();
        }, "INVOICES_READ");
    }

    @McpTool(name = "invoices_get",
            description = "One invoice or vendor bill by id: amounts, balance due, lines and attached files.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = true, openWorldHint = false))
    public InvoiceDetail getInvoice(McpTransportContext context,
                                    @McpToolParam(description = "Invoice id") String invoiceId) {
        ApiTokenPrincipal caller = McpCaller.require(context, "invoices:read", "invoices:write");
        UUID id = uuid(invoiceId, "invoiceId");
        return runner.read(caller, () -> {
            Invoice i = invoiceService.getInvoice(id);
            List<FileSummary> files = caller.authorities().contains("FILES_READ")
                    ? fileRepository.findByOrganizationIdAndOwnerEntityTypeAndOwnerEntityId(caller.organizationId(), "INVOICE", id)
                    .stream().map(BentoBusinessTools::file).toList()
                    : List.of();
            return new InvoiceDetail(summary(i, agingService.paidByInvoice(caller.organizationId()),
                    agingService.creditedByInvoice(caller.organizationId())), i.getLines(), files);
        }, "INVOICES_READ");
    }

    @McpTool(name = "invoices_aging",
            description = "What is owed: for CUSTOMER, what customers owe the business; for VENDOR, what it owes "
                    + "suppliers. Totals, overdue buckets and a row per partner.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = true, openWorldHint = false))
    public AgingReport aging(McpTransportContext context,
                             @McpToolParam(description = "CUSTOMER or VENDOR") String type) {
        ApiTokenPrincipal caller = McpCaller.require(context, "invoices:read", "invoices:write");
        Invoice.InvoiceType t = parse(Invoice.InvoiceType.class, type, "type");
        return runner.read(caller, () -> agingService.report(t), "INVOICES_READ");
    }

    public record LineInput(String description, BigDecimal quantity, BigDecimal unitPrice, BigDecimal vatRatePercent) {
    }

    @McpTool(name = "invoices_create_customer_invoice",
            description = "Create a customer invoice from lines (amounts before VAT). It is a DRAFT unless issue=true; "
                    + "an issued invoice gets its number and is posted to the ledger. Nothing is emailed: the person "
                    + "sends it from Bento. Show the person the lines and totals and get their yes before calling.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = false, openWorldHint = false))
    public InvoiceSummary createCustomerInvoice(
            McpTransportContext context,
            @McpToolParam(description = "Customer partner id") String partnerId,
            @McpToolParam(description = "Lines: description, quantity, unitPrice (before VAT), vatRatePercent (e.g. 20)")
            List<LineInput> lines,
            @McpToolParam(required = false, description = "Invoice date, YYYY-MM-DD (default today)") String invoiceDate,
            @McpToolParam(required = false, description = "Due date, YYYY-MM-DD (default 30 days later)") String dueDate,
            @McpToolParam(required = false, description = "true to issue it now; default false (draft)") Boolean issue) {
        ApiTokenPrincipal caller = McpCaller.require(context, "invoices:write");
        UUID partner = uuid(partnerId, "partnerId");
        if (lines == null || lines.isEmpty()) {
            throw new McpCaller.McpToolException("Give at least one line");
        }
        LocalDate date = date(invoiceDate, "invoiceDate");
        LocalDate due = date(dueDate, "dueDate");
        return runner.write(caller, () -> {
            Partner p = partnerRepository.findByOrganizationIdAndId(caller.organizationId(), partner)
                    .orElseThrow(() -> new McpCaller.McpToolException("Partner not found"));
            CreateInvoiceRequest r = new CreateInvoiceRequest();
            r.setType(Invoice.InvoiceType.CUSTOMER);
            r.setPartnerId(partner);
            r.setStatus(Boolean.TRUE.equals(issue) ? Invoice.Status.SENT : Invoice.Status.DRAFT);
            LocalDate d = date == null ? LocalDate.now() : date;
            r.setInvoiceDate(d);
            r.setDueDate(due == null ? d.plusDays(30) : due);
            r.setCustomerName(displayName(p));
            r.setLines(lineMaps(lines));
            Invoice created = invoiceService.createInvoice(caller.organizationId(), r);
            return summary(created, Map.of(), Map.of());
        }, "INVOICES_CREATE");
    }

    @McpTool(name = "invoices_create_vendor_bill",
            description = "Book a vendor (supplier) bill, posted to the ledger. The supplier is the given partnerId, or "
                    + "found by ICE then name, or created. A bill number already booked for that supplier is refused. "
                    + "Read the bill only from a document the person attached in the conversation, never from files on "
                    + "their computer, and never upload files yourself: after booking, tell the person the bill's number "
                    + "and supplier so they attach the original in Bento. Pass fileId only for a file the person already "
                    + "uploaded to Bento. Give expenseAccount, the class 6 account that fits what was bought; leave it out "
                    + "only to use the supplier's usual account. Show the person the supplier, number, date, "
                    + "HT/TVA/TTC and the expense account and get their yes "
                    + "before calling.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = false, openWorldHint = false))
    public InvoiceSummary createVendorBill(
            McpTransportContext context,
            @McpToolParam(required = false, description = "Supplier partner id, if known") String partnerId,
            @McpToolParam(required = false, description = "Supplier name, as on the bill") String supplierName,
            @McpToolParam(required = false, description = "Supplier ICE (15 digits), as on the bill") String supplierIce,
            @McpToolParam(required = false, description = "Supplier IF (identifiant fiscal)") String supplierIf,
            @McpToolParam(required = false, description = "Supplier email") String supplierEmail,
            @McpToolParam(description = "The supplier's bill number") String invoiceNumber,
            @McpToolParam(required = false, description = "Bill date, YYYY-MM-DD (default today)") String invoiceDate,
            @McpToolParam(required = false, description = "Due date, YYYY-MM-DD (default 30 days after the bill date)") String dueDate,
            @McpToolParam(required = false, description = "Total before VAT (HT)") BigDecimal subtotal,
            @McpToolParam(required = false, description = "VAT amount (TVA)") BigDecimal tax,
            @McpToolParam(description = "Total including VAT (TTC)") BigDecimal total,
            @McpToolParam(required = false, description = "Lines, if you read them: description, quantity, unitPrice, vatRatePercent")
            List<LineInput> lines,
            @McpToolParam(required = false, description = "Id of an original the person already uploaded to Bento") String fileId,
            @McpToolParam(required = false, description = EXPENSE_ACCOUNTS) String expenseAccount) {
        ApiTokenPrincipal caller = McpCaller.require(context, "invoices:write");
        if (invoiceNumber == null || invoiceNumber.isBlank()) {
            throw new McpCaller.McpToolException("The supplier's bill number is required");
        }
        if ((partnerId == null || partnerId.isBlank()) && (supplierName == null || supplierName.isBlank())
                && (supplierIce == null || supplierIce.isBlank())) {
            throw new McpCaller.McpToolException("Give partnerId, or the supplier's name or ICE");
        }
        UUID partner = partnerId == null || partnerId.isBlank() ? null : uuid(partnerId, "partnerId");
        UUID file = fileId == null || fileId.isBlank() ? null : uuid(fileId, "fileId");
        LocalDate date = date(invoiceDate, "invoiceDate");
        LocalDate due = date(dueDate, "dueDate");
        if (file != null && !caller.hasScope("files:write")) {
            throw new McpCaller.McpToolException("Attaching the original needs the files:write scope");
        }
        return runner.write(caller, () -> {
            if (partner == null && !caller.authorities().contains("PARTNERS_CREATE")
                    && booker.matchSupplier(caller.organizationId(), supplierIce, supplierName).isEmpty()) {
                throw new McpCaller.McpToolException("This supplier is not in Bento and the token cannot create partners "
                        + "(partners:write): create it first or give its partnerId");
            }
            if (file != null) {
                fileRepository.findByOrganizationIdAndId(caller.organizationId(), file)
                        .orElseThrow(() -> new McpCaller.McpToolException("File not found"));
            }
            VendorInvoiceBooker.Fields f = new VendorInvoiceBooker.Fields(partner, blankToNull(supplierName),
                    blankToNull(supplierIce), blankToNull(supplierIf), blankToNull(supplierEmail), null,
                    invoiceNumber.strip(), date, due, subtotal, tax, total, extractionLines(lines),
                    billAccount(caller.organizationId(), partner, supplierIce, supplierName, lines, expenseAccount), null);
            Invoice bill = booker.book(caller.organizationId(), file, f);
            if (file != null) {
                fileRepository.findByOrganizationIdAndId(caller.organizationId(), file).ifPresent(sf -> {
                    sf.setFolderId(driveService.systemFolder(caller.organizationId(), DriveService.VENDOR_INVOICES,
                            YearMonth.from(bill.getInvoiceDate())).getId());
                    fileRepository.save(sf);
                });
            }
            return summary(bill, Map.of(), Map.of());
        }, "INVOICES_CREATE");
    }

    private static final String EXPENSE_ACCOUNTS = "Expense account number (class 6): 6125 supplies, energy, software; "
            + "6126 subcontracted work and studies; 6131 rent; 6136 fees (lawyer, accountant, consultant, designer, "
            + "freelancer); 6142 transport; 6143 travel and meals; 6144 advertising; 6145 phone, internet, post; "
            + "6147 bank fees; or another class 6 account of the chart";

    /** The account given, else the supplier's usual one; without either the bill is refused, never guessed. */
    private UUID billAccount(UUID orgId, UUID partnerId, String ice, String name, List<LineInput> lines, String code) {
        if (code != null && !code.isBlank()) {
            return expenseAccounts.requireCode(orgId, code).id();
        }
        UUID supplier = partnerId != null ? partnerId : booker.matchSupplier(orgId, ice, name).orElse(null);
        var suggestion = expenseAccounts.suggest(orgId, supplier, VendorInvoiceBooker.text(extractionLines(lines)));
        if (suggestion.isPresent() && suggestion.get().source().equals("SUPPLIER")) {
            return suggestion.get().id();
        }
        throw new McpCaller.McpToolException("This supplier has no usual expense account yet: give expenseAccount"
                + suggestion.map(s -> " (Bento suggests " + s.code() + " " + s.name() + ")").orElse("")
                + " and show it to the person with the rest of the bill");
    }

    @McpTool(name = "invoices_set_expense_account",
            description = "Move a vendor bill already booked to another expense account (class 6). Its journal entry is "
                    + "reversed and posted again; amounts, VAT and payments do not change. Do not also post a correcting "
                    + "entry for it. Show the person the bill, its current account and the new one and get their yes "
                    + "before calling.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = false, idempotentHint = true,
                    openWorldHint = false))
    public InvoiceSummary setExpenseAccount(
            McpTransportContext context,
            @McpToolParam(description = "Vendor bill id") String invoiceId,
            @McpToolParam(description = EXPENSE_ACCOUNTS) String expenseAccount,
            @McpToolParam(required = false, description = "true: use it for this supplier's next bills too "
                    + "(left out: only if the supplier has no usual account yet)") Boolean remember) {
        ApiTokenPrincipal caller = McpCaller.require(context, "invoices:write");
        UUID id = uuid(invoiceId, "invoiceId");
        if (expenseAccount == null || expenseAccount.isBlank()) {
            throw new McpCaller.McpToolException("expenseAccount is required");
        }
        return runner.write(caller, () -> summary(invoiceService.setExpenseAccount(id,
                        expenseAccounts.requireCode(caller.organizationId(), expenseAccount).id(), remember),
                agingService.paidByInvoice(caller.organizationId()), agingService.creditedByInvoice(caller.organizationId())),
                "INVOICES_WRITE");
    }

    @McpTool(name = "files_attach",
            description = "Attach a file already in Bento (uploaded by the person) to an invoice, a vendor bill or a "
                    + "partner. On an invoice or bill it is also linked to that partner.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = false, idempotentHint = true,
                    openWorldHint = false))
    public FileSummary attachFile(McpTransportContext context,
                                  @McpToolParam(description = "Id of a file already in Bento") String fileId,
                                  @McpToolParam(description = "INVOICE (invoices and bills) or PARTNER") String recordType,
                                  @McpToolParam(description = "The invoice, bill or partner id") String recordId) {
        ApiTokenPrincipal caller = McpCaller.require(context, "files:write");
        UUID fid = uuid(fileId, "fileId");
        UUID rid = uuid(recordId, "recordId");
        String type = upper(recordType, "recordType");
        if (!type.equals("INVOICE") && !type.equals("PARTNER")) {
            throw new McpCaller.McpToolException("recordType must be INVOICE or PARTNER");
        }
        return runner.write(caller, () -> {
            StoredFile f = fileRepository.findByOrganizationIdAndId(caller.organizationId(), fid)
                    .orElseThrow(() -> new McpCaller.McpToolException("File not found"));
            UUID partnerId;
            if (type.equals("INVOICE")) {
                partnerId = invoiceService.getInvoice(rid).getPartnerId();
            } else {
                partnerId = partnerRepository.findByOrganizationIdAndId(caller.organizationId(), rid)
                        .orElseThrow(() -> new McpCaller.McpToolException("Partner not found")).getId();
            }
            f.setOwnerEntityType(type);
            f.setOwnerEntityId(rid);
            f.setPartnerId(partnerId);
            return file(fileRepository.save(f));
        }, "FILES_WRITE");
    }

    @McpTool(name = "files_list",
            description = "Files attached to an invoice, a vendor bill or a partner (names and ids, not the content).",
            annotations = @McpTool.McpAnnotations(readOnlyHint = true, openWorldHint = false))
    public List<FileSummary> listFiles(McpTransportContext context,
                                       @McpToolParam(description = "INVOICE or PARTNER") String recordType,
                                       @McpToolParam(description = "The record's id") String recordId) {
        ApiTokenPrincipal caller = McpCaller.require(context, "files:read");
        UUID rid = uuid(recordId, "recordId");
        String type = upper(recordType, "recordType");
        return runner.read(caller, () -> fileRepository
                .findByOrganizationIdAndOwnerEntityTypeAndOwnerEntityId(caller.organizationId(), type, rid)
                .stream().filter(driveService::readable).map(BentoBusinessTools::file).toList(), "FILES_READ");
    }

    // --- Tasks ---------------------------------------------------------------------------------

    @McpTool(name = "tasks_list",
            description = "Tasks, newest first: all, those linked to a record, or those assigned to a user ('none' for unassigned).",
            annotations = @McpTool.McpAnnotations(readOnlyHint = true, openWorldHint = false))
    public List<TaskResponse> listTasks(
            McpTransportContext context,
            @McpToolParam(required = false, description = "PARTNER, DEAL, PROPOSAL, INVOICE, TICKET...") String relatedEntityType,
            @McpToolParam(required = false, description = "The linked record's id") String relatedEntityId,
            @McpToolParam(required = false, description = "Assignee user id, or 'none'") String assignedToUserId,
            @McpToolParam(required = false, description = "Only this status: TODO, IN_PROGRESS, DONE, BLOCKED") String status,
            @McpToolParam(required = false, description = "Results, 1-100 (default 25)") Integer limit) {
        ApiTokenPrincipal caller = McpCaller.require(context, "tasks:read", "tasks:write");
        RelatedEntityType rt = relatedEntityType == null || relatedEntityType.isBlank() ? null
                : parse(RelatedEntityType.class, relatedEntityType, "relatedEntityType");
        UUID rid = relatedEntityId == null || relatedEntityId.isBlank() ? null : uuid(relatedEntityId, "relatedEntityId");
        Task.TaskStatus st = status == null || status.isBlank() ? null : parse(Task.TaskStatus.class, status, "status");
        int size = limit == null || limit < 1 ? 25 : Math.min(limit, MAX_ROWS);
        return runner.read(caller, () -> taskService.listTasks(rt, rid, blankToNull(assignedToUserId),
                        PageRequest.of(0, st == null ? size : 500, Sort.by(Sort.Direction.DESC, "createdAt")))
                .getContent().stream()
                .filter(t -> st == null || t.getStatus() == st)
                .limit(size)
                .map(TaskResponse::fromEntity).toList(), "TASKS_READ");
    }

    @McpTool(name = "tasks_create",
            description = "Create a task, optionally linked to a record and assigned to a user.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = false, openWorldHint = false))
    public TaskResponse createTask(
            McpTransportContext context,
            @McpToolParam(description = "Title") String title,
            @McpToolParam(required = false, description = "Description") String description,
            @McpToolParam(required = false, description = "Due date, YYYY-MM-DD") String dueDate,
            @McpToolParam(required = false, description = "URGENT, MEDIUM or LOW") String priority,
            @McpToolParam(required = false, description = "Assignee user id (default: nobody)") String assignedToUserId,
            @McpToolParam(required = false, description = "Linked record type: PARTNER, DEAL, INVOICE...") String relatedEntityType,
            @McpToolParam(required = false, description = "Linked record id") String relatedEntityId) {
        ApiTokenPrincipal caller = McpCaller.require(context, "tasks:write");
        CreateTaskRequest r = new CreateTaskRequest();
        r.setTitle(required(title, "title"));
        r.setDescription(blankToNull(description));
        r.setDueDate(date(dueDate, "dueDate"));
        r.setPriority(priority == null || priority.isBlank() ? null : parse(Task.Priority.class, priority, "priority"));
        r.setAssignedToUserId(assignedToUserId == null || assignedToUserId.isBlank() ? null : uuid(assignedToUserId, "assignedToUserId"));
        r.setAssignedByUserId(caller.userId());
        r.setStatus(Task.TaskStatus.TODO);
        if (relatedEntityType != null && !relatedEntityType.isBlank()) {
            r.setRelatedEntityType(parse(RelatedEntityType.class, relatedEntityType, "relatedEntityType"));
            r.setRelatedEntityId(uuid(relatedEntityId, "relatedEntityId"));
        }
        return runner.write(caller, () -> TaskResponse.fromEntity(taskService.createTask(r)), "TASKS_CREATE");
    }

    @McpTool(name = "tasks_update",
            description = "Change a task: title, description, status, priority, due date or assignee. Only the fields "
                    + "you pass change.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = false, idempotentHint = true,
                    openWorldHint = false))
    public TaskResponse updateTask(
            McpTransportContext context,
            @McpToolParam(description = "Task id") String taskId,
            @McpToolParam(required = false, description = "New title") String title,
            @McpToolParam(required = false, description = "New description") String description,
            @McpToolParam(required = false, description = "TODO, IN_PROGRESS, DONE or BLOCKED") String status,
            @McpToolParam(required = false, description = "URGENT, MEDIUM or LOW") String priority,
            @McpToolParam(required = false, description = "New due date, YYYY-MM-DD") String dueDate,
            @McpToolParam(required = false, description = "New assignee user id") String assignedToUserId) {
        ApiTokenPrincipal caller = McpCaller.require(context, "tasks:write");
        UUID id = uuid(taskId, "taskId");
        Task.TaskStatus st = status == null || status.isBlank() ? null : parse(Task.TaskStatus.class, status, "status");
        Task.Priority pr = priority == null || priority.isBlank() ? null : parse(Task.Priority.class, priority, "priority");
        LocalDate due = date(dueDate, "dueDate");
        UUID assignee = assignedToUserId == null || assignedToUserId.isBlank() ? null : uuid(assignedToUserId, "assignedToUserId");
        return runner.write(caller, () -> {
            Task t = taskService.getTask(id);
            CreateTaskRequest r = new CreateTaskRequest();
            r.setTitle(title != null && !title.isBlank() ? title.strip() : t.getTitle());
            r.setDescription(description != null ? blankToNull(description) : t.getDescription());
            r.setCategoryId(t.getCategoryId());
            r.setAssignedTeamId(t.getAssignedTeamId());
            r.setAssignedToUserId(assignee != null ? assignee : t.getAssignedToUserId());
            r.setAssignedByUserId(t.getAssignedByUserId() != null ? t.getAssignedByUserId() : caller.userId());
            r.setStatus(st != null ? st : t.getStatus());
            r.setPriority(pr != null ? pr : t.getPriority());
            r.setDueDate(due != null ? due : t.getDueDate());
            if (t.getRelatedEntity() != null) {
                r.setRelatedEntityType(t.getRelatedEntity().getRelatedEntityType());
                r.setRelatedEntityId(t.getRelatedEntity().getRelatedEntityId());
            }
            return TaskResponse.fromEntity(taskService.updateTask(id, r));
        }, "TASKS_WRITE");
    }

    // --- Payroll -------------------------------------------------------------------------------

    @McpTool(name = "payroll_list_employees",
            description = "The employees on the payroll, with contract, gross monthly salary and cost center.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = true, openWorldHint = false))
    public List<PayrollDtos.Employee> listEmployees(McpTransportContext context) {
        ApiTokenPrincipal caller = McpCaller.require(context, "payroll:read", "payroll:write");
        return runner.read(caller, employeeService::list, "HR_READ", "PAYROLL_READ");
    }

    @McpTool(name = "payroll_list_runs",
            description = "Saved payroll runs (one per month), with totals and the ledger entry each posted.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = true, openWorldHint = false))
    public List<PayrollDtos.Run> listRuns(McpTransportContext context,
                                          @McpToolParam(required = false, description = "Only this year") Integer year) {
        ApiTokenPrincipal caller = McpCaller.require(context, "payroll:read", "payroll:write");
        return runner.read(caller, () -> payrollRunService.list(year), "PAYROLL_READ");
    }

    @McpTool(name = "payroll_compute",
            description = "Compute a month's payroll from the employees (CNSS, AMO, IR, net per payslip and the totals). "
                    + "Saves nothing: show it to the person, then payroll_save_run.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = true, openWorldHint = false))
    public PayrollDtos.Computation computePayroll(McpTransportContext context,
                                                  @McpToolParam(description = "Month, YYYY-MM") String period) {
        ApiTokenPrincipal caller = McpCaller.require(context, "payroll:read", "payroll:write");
        String month = period(period);
        return runner.read(caller, () -> payrollCalculator.compute(month), "PAYROLL_READ");
    }

    @McpTool(name = "payroll_save_run",
            description = "Compute a month's payroll and save it as the month's run, which posts the payroll entry to "
                    + "the ledger. Refused if that month already has a run. Get the person's yes on the figures from "
                    + "payroll_compute first.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = false, openWorldHint = false))
    public PayrollDtos.Run savePayrollRun(McpTransportContext context,
                                          @McpToolParam(description = "Month, YYYY-MM") String period,
                                          @McpToolParam(required = false, description = "Entry date, YYYY-MM-DD (default the month's last day)") String date,
                                          @McpToolParam(required = false, description = "Notes") String notes) {
        ApiTokenPrincipal caller = McpCaller.require(context, "payroll:write");
        String month = period(period);
        LocalDate d = date(date, "date");
        return runner.write(caller, () -> {
            boolean exists = payrollRunService.list(Integer.parseInt(month.substring(0, 4))).stream()
                    .anyMatch(r -> month.equals(r.period()));
            if (exists) {
                throw new McpCaller.McpToolException("A payroll run for " + month + " is already saved");
            }
            PayrollDtos.Computation c = payrollCalculator.compute(month);
            if (c.payslips() == null || c.payslips().isEmpty()) {
                throw new McpCaller.McpToolException("No employee is paid in " + month);
            }
            BigDecimal other = BigDecimal.ZERO;
            return payrollRunService.save(null, new PayrollDtos.RunRequest(month,
                    d != null ? d : YearMonth.parse(month).atEndOfMonth(), c.grossSalaries(), c.employeeSocial(),
                    c.incomeTax(), other, c.employerSocial(), c.costCenterAllocations(), blankToNull(notes)));
        }, "PAYROLL_WRITE");
    }

    // --- Ledger, VAT and cash ------------------------------------------------------------------

    @McpTool(name = "ledger_trial_balance",
            description = "Trial balance for a period: per account, opening, period and closing debit/credit. "
                    + "accountClass narrows to one class of the Moroccan chart (1-7).",
            annotations = @McpTool.McpAnnotations(readOnlyHint = true, openWorldHint = false))
    public LedgerDtos.TrialBalance trialBalance(
            McpTransportContext context,
            @McpToolParam(required = false, description = "From, YYYY-MM-DD (default 1 January)") String from,
            @McpToolParam(required = false, description = "To, YYYY-MM-DD (default today)") String to,
            @McpToolParam(required = false, description = "Account class 1-7") Integer accountClass) {
        ApiTokenPrincipal caller = McpCaller.require(context, "ledger:read");
        LocalDate f = date(from, "from");
        LocalDate t = date(to, "to");
        return runner.read(caller, () -> ledgerReports.trialBalance(f, t, accountClass,
                new LedgerDtos.LineFilter(null, null, null, null, null)), "LEDGER_READ");
    }

    @McpTool(name = "ledger_vat_summary",
            description = "VAT for a period, from the ledger: VAT collected, VAT recoverable, credit carried in, and "
                    + "what is due or carried forward. Read only: it files and settles nothing.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = true, openWorldHint = false))
    public LedgerClosingDtos.VatSummary vatSummary(
            McpTransportContext context,
            @McpToolParam(description = "From, YYYY-MM-DD") String from,
            @McpToolParam(description = "To, YYYY-MM-DD") String to) {
        ApiTokenPrincipal caller = McpCaller.require(context, "ledger:read");
        LocalDate f = date(from, "from");
        LocalDate t = date(to, "to");
        if (f == null || t == null) {
            throw new McpCaller.McpToolException("from and to are required");
        }
        return runner.read(caller, () -> ledgerVat.summary(f, t), "LEDGER_READ");
    }

    @McpTool(name = "cash_plan",
            description = "Cash today and, week by week, what is expected in and out (open invoices and bills, "
                    + "recurring charges, VAT, payroll...), with the weeks that fall below the safety band.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = true, openWorldHint = false))
    public CashPlanDtos.Plan cashPlan(
            McpTransportContext context,
            @McpToolParam(required = false, description = "Months ahead, 1-12 (default 3)") Integer months,
            @McpToolParam(required = false, description = "Include open deals (default false)") Boolean pipeline) {
        ApiTokenPrincipal caller = McpCaller.require(context, "cashplan:read");
        int m = months == null || months < 1 ? 3 : Math.min(months, 12);
        return runner.read(caller, () -> cashPlanService.plan(m, null, Boolean.TRUE.equals(pipeline)), "PAYMENTS_READ");
    }

    // --- helpers -------------------------------------------------------------------------------

    private InvoiceSummary summary(Invoice i, Map<UUID, BigDecimal> paid, Map<UUID, BigDecimal> credited) {
        BigDecimal total = i.getTotal() == null ? BigDecimal.ZERO : i.getTotal();
        BigDecimal p = paid.getOrDefault(i.getId(), BigDecimal.ZERO);
        BigDecimal c = credited.getOrDefault(i.getId(), BigDecimal.ZERO);
        BigDecimal due = i.getKind() == Invoice.Kind.CREDIT_NOTE || i.getStatus() == Invoice.Status.PAID
                || i.getStatus() == Invoice.Status.DRAFT
                ? BigDecimal.ZERO : total.subtract(p).subtract(c).max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
        boolean overdue = due.signum() > 0 && i.getDueDate() != null && i.getDueDate().isBefore(LocalDate.now());
        return new InvoiceSummary(i.getId(), i.getInvoiceNumber(), name(i.getType()), name(i.getKind()), name(i.getStatus()),
                i.getPartnerId(), i.getCustomerName(), i.getInvoiceDate(), i.getDueDate(), i.getSubtotal(), i.getTax(),
                i.getTotal(), due, overdue, expenseAccount(i));
    }

    /** "6136 Rémunérations d'intermédiaires et honoraires"; null when the bill has no account of its own. */
    private String expenseAccount(Invoice i) {
        if (i.getExpenseAccountId() == null) return null;
        var account = expenseAccounts.byId(i.getOrganizationId()).get(i.getExpenseAccountId());
        return account == null ? null : account.label();
    }

    private static FileSummary file(StoredFile f) {
        return new FileSummary(f.getId(), f.getFileName(), f.getContentType(), f.getSizeBytes());
    }

    private static List<Map<String, Object>> lineMaps(List<LineInput> lines) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (LineInput l : lines) {
            if (l == null || l.unitPrice() == null) {
                throw new McpCaller.McpToolException("Each line needs a unitPrice");
            }
            Map<String, Object> m = new HashMap<>();
            m.put("description", l.description() == null ? "" : l.description());
            m.put("qty", l.quantity() == null || l.quantity().signum() <= 0 ? BigDecimal.ONE : l.quantity());
            m.put("unitPrice", l.unitPrice());
            if (l.vatRatePercent() != null) {
                m.put("taxRate", l.vatRatePercent().divide(new BigDecimal("100"), 4, RoundingMode.HALF_UP));
            }
            out.add(m);
        }
        return out;
    }

    private static List<com.bento.crm.ai.DocumentExtraction.Line> extractionLines(List<LineInput> lines) {
        if (lines == null) {
            return List.of();
        }
        return lines.stream().filter(java.util.Objects::nonNull)
                .map(l -> new com.bento.crm.ai.DocumentExtraction.Line(l.description(), l.quantity(), l.unitPrice(),
                        l.vatRatePercent(), null))
                .toList();
    }

    private static CreatePartnerRequest requestFrom(Partner p) {
        CreatePartnerRequest r = new CreatePartnerRequest();
        r.setType(name(p.getType()));
        r.setName(p.getName());
        r.setCompanyName(p.getCompanyName());
        r.setEmail(p.getEmail());
        r.setPhone(p.getPhone());
        r.setCity(p.getCity());
        r.setCountry(p.getCountry());
        r.setSource(name(p.getSource()));
        r.setScore(p.getScore());
        r.setTemperature(name(p.getTemperature()));
        r.setPriority(name(p.getPriority()));
        r.setQualification(name(p.getQualification()));
        r.setStage(name(p.getStage()));
        r.setAssignedToUserId(p.getAssignedToUserId() == null ? null : p.getAssignedToUserId().toString());
        r.setOwnerId(p.getOwnerId() == null ? null : p.getOwnerId().toString());
        r.setEstimatedDealValue(p.getEstimatedDealValue());
        r.setProbability(p.getProbability());
        r.setExpectedCloseDate(p.getExpectedCloseDate());
        r.setComments(p.getComments());
        r.setCompany(p.getCompany());
        r.setProductInterests(p.getProductInterests());
        r.setCampaigns(p.getCampaigns());
        r.setNotes(p.getNotes());
        return r;
    }

    private static String displayName(Partner p) {
        return p.getCompanyName() != null && !p.getCompanyName().isBlank() ? p.getCompanyName() : p.getName();
    }

    private static String name(Enum<?> e) {
        return e == null ? null : e.name();
    }

    private static <E extends Enum<E>> E parse(Class<E> type, String value, String field) {
        try {
            return Enum.valueOf(type, value.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new McpCaller.McpToolException(field + " must be one of " + java.util.Arrays.toString(type.getEnumConstants()));
        }
    }

    private static String upper(String value, String field) {
        return required(value, field).toUpperCase(Locale.ROOT);
    }

    private static String required(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new McpCaller.McpToolException(field + " is required");
        }
        return value.strip();
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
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

    private static String period(String value) {
        try {
            return YearMonth.parse(required(value, "period")).toString();
        } catch (DateTimeParseException e) {
            throw new McpCaller.McpToolException("period must be a month like 2026-11");
        }
    }

    static UUID uuid(String value, String field) {
        try {
            return UUID.fromString(value.strip());
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new McpCaller.McpToolException(field + " must be an id returned by another tool");
        }
    }
}
