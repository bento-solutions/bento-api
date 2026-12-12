package com.bento.crm.mcp;

import com.bento.crm.apitoken.security.ApiTokenPrincipal;
import com.bento.crm.deal.repository.DealRepository;
import com.bento.crm.expense.dto.ExpenseDtos;
import com.bento.crm.expense.dto.ExpenseReportDtos;
import com.bento.crm.expense.model.Expense;
import com.bento.crm.expense.service.ExpenseReportService;
import com.bento.crm.expense.service.ExpenseService;
import com.bento.crm.file.model.StoredFile;
import com.bento.crm.file.repository.StoredFileRepository;
import com.bento.crm.invoice.model.Invoice;
import com.bento.crm.invoice.repository.InvoiceRepository;
import com.bento.crm.ledger.model.LedgerCostCenter;
import com.bento.crm.ledger.repository.LedgerCostCenterRepository;
import com.bento.crm.ledger.service.LedgerSetupService;
import com.bento.crm.partner.repository.PartnerRepository;
import com.bento.crm.payment.dto.CreatePaymentRequest;
import com.bento.crm.payment.model.Payment;
import com.bento.crm.payment.service.PaymentService;
import com.bento.crm.product.dto.CreateProductRequest;
import com.bento.crm.product.model.Product;
import com.bento.crm.product.service.ProductService;
import com.bento.crm.purchaseorder.dto.CreatePurchaseOrderRequest;
import com.bento.crm.purchaseorder.model.PurchaseOrder;
import com.bento.crm.purchaseorder.service.PurchaseOrderService;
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
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Money in and out for an agent or the assistant: payments received on customer invoices and made
 * on vendor bills, expenses and expense reports (notes de frais), purchase orders (bons de commande)
 * and the product catalog. The same services as the screens; nothing here deletes anything.
 */
@Component
@RequiredArgsConstructor
public class BentoPurchaseTools {

    private static final String[] PRODUCT_READ_SCOPES = {"partners:read", "partners:write", "sales:read", "sales:write",
            "invoices:read", "invoices:write", "purchases:read", "purchases:write"};
    private static final String DEFAULT_COST_CENTER = "ADM";

    private final McpRunner runner;
    private final PaymentService paymentService;
    private final InvoiceRepository invoiceRepository;
    private final ExpenseService expenseService;
    private final ExpenseReportService expenseReportService;
    private final PurchaseOrderService purchaseOrderService;
    private final ProductService productService;
    private final PartnerRepository partnerRepository;
    private final DealRepository dealRepository;
    private final StoredFileRepository fileRepository;
    private final LedgerSetupService ledgerSetup;
    private final LedgerCostCenterRepository costCenters;

    public record PaymentSummary(UUID paymentId, UUID invoiceId, String invoiceNumber, String invoiceType, UUID partnerId,
                                 LocalDate paymentDate, BigDecimal amount, String method, String reference,
                                 String invoiceStatus, BigDecimal invoiceTotal, BigDecimal remainingDue) {}

    public record ExpenseSummary(UUID id, LocalDate date, String category, String description, BigDecimal amountTtc,
                                 BigDecimal vatAmount, String paymentMethod, String vendorName, String reference,
                                 String costCenter, UUID receiptFileId, UUID expenseReportId) {}

    /** A line of an expense report: something the employee paid out of pocket. */
    public record ExpenseLineInput(String date, String category, String description, BigDecimal amount,
                                   BigDecimal vatAmount, String vendorName, String reference) {}

    public record ExpenseReportSummary(UUID id, String number, String status, String employeeName, String title,
                                       LocalDate periodFrom, LocalDate periodTo, int lines, BigDecimal totalHt,
                                       BigDecimal totalVat, BigDecimal totalTtc) {}

    /** A purchase order line: what is ordered, how many, and the unit cost before VAT. */
    public record OrderLineInput(String product, String productId, BigDecimal quantity, BigDecimal unitCost,
                                 BigDecimal vatRatePercent) {}

    public record PurchaseOrderSummary(UUID id, String orderNumber, String status, UUID vendorPartnerId, String vendorName,
                                       UUID dealId, LocalDate orderDate, LocalDate deliveryDate, BigDecimal subtotalHt,
                                       BigDecimal tax, BigDecimal totalTtc, int lines) {}

    public record ProductSummary(UUID id, String sku, String name, String category, BigDecimal unitPriceHt,
                                 BigDecimal costPriceHt, BigDecimal vatRatePercent, boolean active, boolean trackStock) {
        static ProductSummary of(Product p) {
            return new ProductSummary(p.getId(), p.getSku(), p.getName(), p.getCategory(), p.getUnitPrice(),
                    p.getCostPrice(), p.getTaxRate() == null ? null
                    : p.getTaxRate().multiply(BigDecimal.valueOf(100)).setScale(2, RoundingMode.HALF_UP).stripTrailingZeros(),
                    !Boolean.FALSE.equals(p.getIsActive()), Boolean.TRUE.equals(p.getTrackStock()));
        }
    }

    // Payments ------------------------------------------------------------------------------------

    @McpTool(name = "payments_record_received",
            description = "Record a payment received from a customer on one of their invoices (amount TTC in MAD), so the "
                    + "invoice shows paid or partly paid. Leave amount out to record the whole balance still due. Show "
                    + "the person the invoice, amount, date and method and get their yes before calling.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = false, openWorldHint = false))
    public PaymentSummary recordReceived(
            McpTransportContext context,
            @McpToolParam(description = "Id of the customer invoice, from invoices_list") String invoiceId,
            @McpToolParam(required = false, description = "Amount received, TTC in MAD (default: the balance still due)") BigDecimal amount,
            @McpToolParam(required = false, description = "Date received, YYYY-MM-DD (default today)") String date,
            @McpToolParam(required = false, description = "transfer, cheque, cash, card, direct_debit or other (default transfer)") String method,
            @McpToolParam(required = false, description = "Reference: cheque number, transfer reference...") String reference,
            @McpToolParam(required = false, description = "Id of the bank account it went to (default the main account; cash goes to the till)") String bankAccountId) {
        return recordPayment(context, Invoice.InvoiceType.CUSTOMER, invoiceId, amount, date, method, reference, bankAccountId);
    }

    @McpTool(name = "payments_record_to_supplier",
            description = "Record a payment made to a supplier on one of their vendor bills (amount TTC in MAD), so the bill "
                    + "shows paid or partly paid. Leave amount out to pay the whole balance still due. Show the person the "
                    + "bill, amount, date and method and get their yes before calling.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = false, openWorldHint = false))
    public PaymentSummary recordToSupplier(
            McpTransportContext context,
            @McpToolParam(description = "Id of the vendor bill, from invoices_list") String invoiceId,
            @McpToolParam(required = false, description = "Amount paid, TTC in MAD (default: the balance still due)") BigDecimal amount,
            @McpToolParam(required = false, description = "Date paid, YYYY-MM-DD (default today)") String date,
            @McpToolParam(required = false, description = "transfer, cheque, cash, card, direct_debit or other (default transfer)") String method,
            @McpToolParam(required = false, description = "Reference: cheque number, transfer reference...") String reference,
            @McpToolParam(required = false, description = "Id of the bank account it left from (default the main account; cash comes from the till)") String bankAccountId) {
        return recordPayment(context, Invoice.InvoiceType.VENDOR, invoiceId, amount, date, method, reference, bankAccountId);
    }

    private PaymentSummary recordPayment(McpTransportContext context, Invoice.InvoiceType type, String invoiceId,
                                         BigDecimal amount, String date, String method, String reference, String bankAccountId) {
        ApiTokenPrincipal caller = McpCaller.require(context, "payments:write");
        UUID iid = uuid(invoiceId, "invoiceId");
        UUID bank = bankAccountId == null || bankAccountId.isBlank() ? null : uuid(bankAccountId, "bankAccountId");
        LocalDate day = date(date, "date");
        Payment.Method m = method(method);
        if (amount != null && amount.signum() <= 0) throw new McpCaller.McpToolException("amount must be more than 0");
        return runner.write(caller, () -> {
            Invoice inv = invoiceRepository.findByOrganizationIdAndId(caller.organizationId(), iid)
                    .orElseThrow(() -> new McpCaller.McpToolException("Invoice not found"));
            if (inv.getType() != type) {
                throw new McpCaller.McpToolException(type == Invoice.InvoiceType.CUSTOMER
                        ? "This is a vendor bill: use payments_record_to_supplier"
                        : "This is a customer invoice: use payments_record_received");
            }
            if (inv.getKind() == Invoice.Kind.CREDIT_NOTE) {
                throw new McpCaller.McpToolException("A payment cannot settle a credit note");
            }
            BigDecimal due = remaining(caller.organizationId(), inv);
            if (due.signum() <= 0) throw new McpCaller.McpToolException("Nothing is left to pay on this invoice");
            BigDecimal paid = amount == null ? due : amount;
            if (paid.compareTo(due) > 0) {
                throw new McpCaller.McpToolException("Only " + due.toPlainString() + " MAD is still due on this invoice");
            }
            CreatePaymentRequest r = new CreatePaymentRequest(inv.getPartnerId(), inv.getId(),
                    day == null ? LocalDate.now() : day, paid, m, blankToNull(reference), null, bank, null);
            Payment p = paymentService.createPayment(r);
            Invoice after = invoiceRepository.findByOrganizationIdAndId(caller.organizationId(), iid).orElse(inv);
            return new PaymentSummary(p.getId(), after.getId(), after.getInvoiceNumber(), after.getType().name(),
                    p.getPartnerId(), p.getPaymentDate(), p.getAmount(), p.getMethod() == null ? null : p.getMethod().name(),
                    p.getReference(), after.getStatus() == null ? null : after.getStatus().name(), after.getTotal(),
                    remaining(caller.organizationId(), after));
        }, "PAYMENTS_CREATE");
    }

    private BigDecimal remaining(UUID orgId, Invoice inv) {
        BigDecimal total = inv.getTotal() == null ? BigDecimal.ZERO : inv.getTotal();
        BigDecimal paid = paymentService.listPaymentsByInvoice(inv.getId()).stream().map(Payment::getAmount)
                .filter(java.util.Objects::nonNull).reduce(BigDecimal.ZERO, BigDecimal::add);
        return total.subtract(paid).subtract(paymentService.creditedAmount(orgId, inv.getId())).max(BigDecimal.ZERO);
    }

    // Expenses ------------------------------------------------------------------------------------

    @McpTool(name = "expenses_list",
            description = "List expenses (newest first): date, category, amount TTC and VAT in MAD, how it was paid, "
                    + "supplier and cost center. Filter by dates or category.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = true, openWorldHint = false))
    public List<ExpenseSummary> listExpenses(
            McpTransportContext context,
            @McpToolParam(required = false, description = "From this date, YYYY-MM-DD") String from,
            @McpToolParam(required = false, description = "Up to this date, YYYY-MM-DD") String to,
            @McpToolParam(required = false, description = "Only this category, e.g. TRAVEL, FUEL, MEALS, OFFICE") String category,
            @McpToolParam(required = false, description = "At most this many (default 30, max 100)") Integer limit) {
        ApiTokenPrincipal caller = McpCaller.require(context, "payments:read", "payments:write");
        LocalDate f = date(from, "from");
        LocalDate t = date(to, "to");
        String cat = blankToNull(category) == null ? null : category.strip().toUpperCase(Locale.ROOT);
        int size = limit == null ? 30 : Math.max(1, Math.min(limit, 100));
        return runner.read(caller, () -> {
            List<Expense> page = expenseService.list(f, t, cat,
                    PageRequest.of(0, size)).getContent();
            Map<UUID, String> codes = new java.util.HashMap<>();
            costCenters.findAll(caller.organizationId(), true).forEach(c -> codes.put(c.getId(), c.getCode()));
            return page.stream().map(e -> expense(e, codes.get(e.getCostCenterId()), null)).toList();
        }, "PAYMENTS_READ");
    }

    @McpTool(name = "expenses_create",
            description = "Record an expense the company paid (amount TTC in MAD, VAT inside it), optionally with the "
                    + "receipt the person already uploaded to Bento. Expenses an employee paid from their own pocket go "
                    + "in an expense report instead (expense_reports_create). Show the person the date, category, "
                    + "amount and payment method and get their yes before calling.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = false, openWorldHint = false))
    public ExpenseSummary createExpense(
            McpTransportContext context,
            @McpToolParam(description = "Amount paid, TTC in MAD") BigDecimal amount,
            @McpToolParam(description = "TRAVEL, FUEL, MEALS, OFFICE, RENT, UTILITIES, TELECOM, SOFTWARE, MARKETING, FEES, SALARIES, TAXES or OTHER") String category,
            @McpToolParam(required = false, description = "Date paid, YYYY-MM-DD (default today)") String date,
            @McpToolParam(required = false, description = "What it was for") String description,
            @McpToolParam(required = false, description = "VAT included in the amount, in MAD (default none)") BigDecimal vatAmount,
            @McpToolParam(required = false, description = "transfer, cheque, cash, card, direct_debit or other (default card)") String method,
            @McpToolParam(required = false, description = "Supplier partner id, if it is in Bento") String vendorPartnerId,
            @McpToolParam(required = false, description = "Supplier name, as on the receipt") String vendorName,
            @McpToolParam(required = false, description = "Receipt or invoice number") String reference,
            @McpToolParam(required = false, description = "Cost center id or code (DIR, COM, PROD, ADM, IT, MKT); default ADM") String costCenter,
            @McpToolParam(required = false, description = "Id of the receipt file the person already uploaded to Bento") String receiptFileId) {
        ApiTokenPrincipal caller = McpCaller.require(context, "payments:write");
        if (amount == null || amount.signum() <= 0) throw new McpCaller.McpToolException("amount must be more than 0");
        String cat = category(category);
        LocalDate day = date(date, "date");
        Payment.Method m = method == null || method.isBlank() ? Payment.Method.CARD : method(method);
        UUID vendor = vendorPartnerId == null || vendorPartnerId.isBlank() ? null : uuid(vendorPartnerId, "vendorPartnerId");
        UUID file = receiptFileId == null || receiptFileId.isBlank() ? null : uuid(receiptFileId, "receiptFileId");
        if (file != null && !caller.hasScope("files:write")) {
            throw new McpCaller.McpToolException("Attaching the receipt needs the files:write scope");
        }
        return runner.write(caller, () -> {
            StoredFile receipt = file == null ? null : fileRepository.findByOrganizationIdAndId(caller.organizationId(), file)
                    .orElseThrow(() -> new McpCaller.McpToolException("File not found"));
            LedgerCostCenter cc = costCenter(caller.organizationId(), costCenter);
            Expense e = expenseService.create(new ExpenseDtos.ExpenseRequest(day == null ? LocalDate.now() : day, cat,
                    blankToNull(description), amount, vatAmount, m, vendor, blankToNull(vendorName), blankToNull(reference),
                    cc.getId(), null));
            if (receipt != null) {
                receipt.setOwnerEntityType(ExpenseReportService.LINE_FILES);
                receipt.setOwnerEntityId(e.getId());
                if (vendor != null) receipt.setPartnerId(vendor);
                fileRepository.save(receipt);
            }
            return expense(e, cc.getCode(), file);
        }, "PAYMENTS_CREATE");
    }

    @McpTool(name = "expense_reports_create",
            description = "Create an expense report (note de frais) for an employee with the expenses they paid from their "
                    + "own pocket (each amount TTC in MAD, VAT inside it). It stays a DRAFT for the person to check, post "
                    + "and reimburse in Bento. Show the person the employee and lines and get their yes before calling.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = false, openWorldHint = false))
    public ExpenseReportSummary createExpenseReport(
            McpTransportContext context,
            @McpToolParam(description = "The employee's name") String employeeName,
            @McpToolParam(required = false, description = "Title, e.g. Mission Tanger") String title,
            @McpToolParam(required = false, description = "Period start, YYYY-MM-DD") String periodFrom,
            @McpToolParam(required = false, description = "Period end, YYYY-MM-DD") String periodTo,
            @McpToolParam(required = false, description = "Cost center id or code (DIR, COM, PROD, ADM, IT, MKT); default ADM") String costCenter,
            @McpToolParam(required = false, description = "Notes") String notes,
            @McpToolParam(required = false, description = "The expenses: date (YYYY-MM-DD), category, description, amount (TTC), "
                    + "vatAmount (optional, else 20% VAT is taken as included), vendorName, reference") List<ExpenseLineInput> lines) {
        ApiTokenPrincipal caller = McpCaller.require(context, "payments:write");
        String name = required(employeeName, "employeeName");
        LocalDate from = date(periodFrom, "periodFrom");
        LocalDate to = date(periodTo, "periodTo");
        if (lines != null && lines.size() > 50) throw new McpCaller.McpToolException("At most 50 lines at a time");
        List<ExpenseReportDtos.LineRequest> requests = new ArrayList<>();
        if (lines != null) {
            for (ExpenseLineInput l : lines) {
                if (l == null) continue;
                if (l.amount() == null || l.amount().signum() <= 0) {
                    throw new McpCaller.McpToolException("Each line needs an amount more than 0");
                }
                LocalDate d = date(l.date(), "date");
                requests.add(new ExpenseReportDtos.LineRequest(d == null ? LocalDate.now() : d, category(l.category()),
                        blankToNull(l.description()), l.amount(), l.vatAmount(), l.vatAmount() == null ? "TVA20" : null,
                        null, blankToNull(l.vendorName()), blankToNull(l.reference()), null));
            }
        }
        return runner.write(caller, () -> {
            LedgerCostCenter cc = costCenter(caller.organizationId(), costCenter);
            ExpenseReportDtos.ExpenseReportResponse r = expenseReportService.create(new ExpenseReportDtos.ExpenseReportRequest(
                    null, name, blankToNull(title), from, to, blankToNull(notes), cc.getId()));
            for (ExpenseReportDtos.LineRequest line : requests) {
                r = expenseReportService.addLine(r.id(), line);
            }
            ExpenseReportDtos.Totals t = r.totals();
            return new ExpenseReportSummary(r.id(), r.number(), r.status().name(), r.employeeName(), r.title(),
                    r.periodFrom(), r.periodTo(), r.lineCount(), t == null ? null : t.ht(), t == null ? null : t.vat(),
                    t == null ? null : t.ttc());
        }, "PAYMENTS_CREATE");
    }

    // Purchase orders -----------------------------------------------------------------------------

    @McpTool(name = "purchase_orders_list",
            description = "List purchase orders (bons de commande), newest first: number, supplier, status, dates and "
                    + "totals HT and TTC in MAD.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = true, openWorldHint = false))
    public List<PurchaseOrderSummary> listPurchaseOrders(
            McpTransportContext context,
            @McpToolParam(required = false, description = "Only this status: DRAFT, SENT, CONFIRMED, DELIVERED or INVOICED") String status,
            @McpToolParam(required = false, description = "At most this many (default 30, max 100)") Integer limit) {
        ApiTokenPrincipal caller = McpCaller.require(context, "purchases:read", "purchases:write");
        PurchaseOrder.Status st = status == null || status.isBlank() ? null : parse(PurchaseOrder.Status.class, status, "status");
        int size = limit == null ? 30 : Math.max(1, Math.min(limit, 100));
        return runner.read(caller, () -> {
            List<PurchaseOrder> all = purchaseOrderService.listPurchaseOrders(
                    PageRequest.of(0, st == null ? size : 500, Sort.by(Sort.Direction.DESC, "createdAt"))).getContent();
            return all.stream().filter(po -> st == null || po.getStatus() == st).limit(size)
                    .map(po -> order(caller.organizationId(), po)).toList();
        }, "PURCHASE_ORDERS_READ");
    }

    @McpTool(name = "purchase_orders_create",
            description = "Create a purchase order (bon de commande) to a supplier for a deal, from lines with unit costs "
                    + "before VAT (HT, MAD). It gets its BC number; nothing is sent to the supplier. Show the person the "
                    + "supplier, lines and total and get their yes before calling.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = false, openWorldHint = false))
    public PurchaseOrderSummary createPurchaseOrder(
            McpTransportContext context,
            @McpToolParam(description = "Supplier partner id") String vendorPartnerId,
            @McpToolParam(description = "Id of the deal the order is for") String dealId,
            @McpToolParam(description = "Lines: product (name), productId (optional), quantity, unitCost (HT), vatRatePercent (default 20)")
            List<OrderLineInput> lines,
            @McpToolParam(required = false, description = "DRAFT, SENT or CONFIRMED (default DRAFT)") String status,
            @McpToolParam(required = false, description = "Order date, YYYY-MM-DD (default today)") String orderDate,
            @McpToolParam(required = false, description = "Expected delivery date, YYYY-MM-DD") String deliveryDate,
            @McpToolParam(required = false, description = "Notes") String notes) {
        ApiTokenPrincipal caller = McpCaller.require(context, "purchases:write");
        UUID vendor = uuid(vendorPartnerId, "vendorPartnerId");
        UUID deal = uuid(dealId, "dealId");
        PurchaseOrder.Status st = status == null || status.isBlank() ? PurchaseOrder.Status.DRAFT
                : parse(PurchaseOrder.Status.class, status, "status");
        if (st == PurchaseOrder.Status.DELIVERED || st == PurchaseOrder.Status.INVOICED) {
            throw new McpCaller.McpToolException("A new order is DRAFT, SENT or CONFIRMED");
        }
        if (lines == null || lines.isEmpty()) throw new McpCaller.McpToolException("At least one line is required");
        if (lines.size() > 100) throw new McpCaller.McpToolException("At most 100 lines");
        List<Map<String, Object>> rows = new ArrayList<>();
        for (OrderLineInput l : lines) {
            if (l == null) continue;
            if (l.unitCost() == null || l.unitCost().signum() < 0) throw new McpCaller.McpToolException("Each line needs a unitCost");
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("product", required(l.product(), "product"));
            if (l.productId() != null && !l.productId().isBlank()) row.put("productId", uuid(l.productId(), "productId").toString());
            row.put("qty", l.quantity() == null ? BigDecimal.ONE : l.quantity());
            row.put("cost", l.unitCost());
            if (l.vatRatePercent() != null) row.put("vatRate", l.vatRatePercent());
            rows.add(row);
        }
        LocalDate od = date(orderDate, "orderDate");
        LocalDate dd = date(deliveryDate, "deliveryDate");
        return runner.write(caller, () -> {
            partnerRepository.findByOrganizationIdAndId(caller.organizationId(), vendor)
                    .orElseThrow(() -> new McpCaller.McpToolException("Supplier not found"));
            dealRepository.findByOrganizationIdAndId(caller.organizationId(), deal)
                    .orElseThrow(() -> new McpCaller.McpToolException("Deal not found"));
            CreatePurchaseOrderRequest r = new CreatePurchaseOrderRequest();
            r.setDealId(deal);
            r.setVendorPartnerId(vendor);
            r.setStatus(st);
            r.setOrderDate(od);
            r.setDeliveryDate(dd);
            r.setNotes(blankToNull(notes));
            r.setLines(rows);
            return order(caller.organizationId(), purchaseOrderService.createPurchaseOrder(r));
        }, "PURCHASE_ORDERS_CREATE");
    }

    // Products ------------------------------------------------------------------------------------

    @McpTool(name = "products_list",
            description = "List the product and service catalog: sku, name, category, sale price HT and cost HT in MAD, "
                    + "VAT rate. Search by name, sku or category.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = true, openWorldHint = false))
    public List<ProductSummary> listProducts(
            McpTransportContext context,
            @McpToolParam(required = false, description = "Part of the name, sku or category") String search,
            @McpToolParam(required = false, description = "At most this many (default 50, max 200)") Integer limit) {
        ApiTokenPrincipal caller = McpCaller.require(context, PRODUCT_READ_SCOPES);
        String q = blankToNull(search) == null ? null : search.strip().toLowerCase(Locale.ROOT);
        int size = limit == null ? 50 : Math.max(1, Math.min(limit, 200));
        return runner.read(caller, () -> productService.listProducts(PageRequest.of(0, q == null ? size : 1000)).getContent()
                .stream()
                .filter(p -> q == null || contains(p.getName(), q) || contains(p.getSku(), q) || contains(p.getCategory(), q))
                .limit(size).map(ProductSummary::of).toList());
    }

    @McpTool(name = "products_create",
            description = "Add a product or service to the catalog with its sale price HT in MAD. Show the person the "
                    + "name, sku and price and get their yes before calling.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = false, openWorldHint = false))
    public ProductSummary createProduct(
            McpTransportContext context,
            @McpToolParam(description = "Name") String name,
            @McpToolParam(description = "Sale price per unit, HT in MAD") BigDecimal unitPrice,
            @McpToolParam(required = false, description = "SKU / reference (default made from the name)") String sku,
            @McpToolParam(required = false, description = "Category") String category,
            @McpToolParam(required = false, description = "Description") String description,
            @McpToolParam(required = false, description = "Purchase cost per unit, HT in MAD") BigDecimal costPrice,
            @McpToolParam(required = false, description = "VAT rate in percent (default 20)") BigDecimal vatRatePercent,
            @McpToolParam(required = false, description = "true for goods kept in stock") Boolean trackStock) {
        ApiTokenPrincipal caller = McpCaller.require(context, "partners:write", "sales:write");
        String n = required(name, "name");
        if (unitPrice == null || unitPrice.signum() < 0) throw new McpCaller.McpToolException("unitPrice is required");
        return runner.write(caller, () -> {
            CreateProductRequest r = new CreateProductRequest();
            r.setSku(blankToNull(sku) == null ? skuFrom(n) : sku.strip());
            r.setName(n);
            r.setCategory(blankToNull(category));
            r.setDescription(blankToNull(description));
            r.setUnitPrice(unitPrice);
            r.setCostPrice(costPrice);
            r.setTaxRate(vatRatePercent);
            r.setTrackStock(trackStock);
            return ProductSummary.of(productService.createProduct(r));
        }, "PARTNERS_WRITE", "DEALS_WRITE");
    }

    @McpTool(name = "products_update",
            description = "Change a product: name, sale price HT, cost HT, VAT rate, category, description, or set it "
                    + "active or inactive. Only the fields given change. Show the person the change and get their yes "
                    + "before calling.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = false, idempotentHint = true,
                    openWorldHint = false))
    public ProductSummary updateProduct(
            McpTransportContext context,
            @McpToolParam(description = "Product id, from products_list") String productId,
            @McpToolParam(required = false, description = "New name") String name,
            @McpToolParam(required = false, description = "New sale price per unit, HT in MAD") BigDecimal unitPrice,
            @McpToolParam(required = false, description = "New purchase cost per unit, HT in MAD") BigDecimal costPrice,
            @McpToolParam(required = false, description = "New VAT rate in percent") BigDecimal vatRatePercent,
            @McpToolParam(required = false, description = "New category") String category,
            @McpToolParam(required = false, description = "New description") String description,
            @McpToolParam(required = false, description = "false to stop selling it, true to sell it again") Boolean active) {
        ApiTokenPrincipal caller = McpCaller.require(context, "partners:write", "sales:write");
        UUID pid = uuid(productId, "productId");
        if (unitPrice != null && unitPrice.signum() < 0) throw new McpCaller.McpToolException("unitPrice cannot be negative");
        return runner.write(caller, () -> {
            Product p = productService.getProduct(pid);
            CreateProductRequest r = new CreateProductRequest();
            r.setSku(p.getSku());
            r.setName(blankToNull(name) == null ? p.getName() : name.strip());
            r.setCategory(category == null ? p.getCategory() : blankToNull(category));
            r.setDescription(description == null ? p.getDescription() : blankToNull(description));
            r.setUnitPrice(unitPrice == null ? p.getUnitPrice() : unitPrice);
            r.setCostPrice(costPrice == null ? p.getCostPrice() : costPrice);
            if (vatRatePercent != null) {
                r.setTaxRate(vatRatePercent);
                r.setVatCode(null); // a rate given by hand replaces the VAT code's
            }
            r.setIsActive(active);
            r.setReorderLevel(p.getReorderLevel());
            return ProductSummary.of(productService.updateProduct(pid, r));
        }, "PARTNERS_WRITE", "DEALS_WRITE");
    }

    // Helpers -------------------------------------------------------------------------------------

    private PurchaseOrderSummary order(UUID orgId, PurchaseOrder po) {
        String vendor = po.getVendorPartnerId() == null ? null : partnerRepository
                .findByOrganizationIdAndId(orgId, po.getVendorPartnerId()).map(p -> p.getName()).orElse(null);
        return new PurchaseOrderSummary(po.getId(), po.getOrderNumber(), po.getStatus() == null ? null : po.getStatus().name(),
                po.getVendorPartnerId(), vendor, po.getDealId(), po.getOrderDate(), po.getDeliveryDate(), po.getSubtotal(),
                po.getTax(), po.getTotal(), po.getLines() == null ? 0 : po.getLines().size());
    }

    private static ExpenseSummary expense(Expense e, String costCenterCode, UUID receipt) {
        return new ExpenseSummary(e.getId(), e.getExpenseDate(), e.getCategory(), e.getDescription(), e.getAmount(),
                e.getVatAmount(), e.getPaymentMethod() == null ? null : e.getPaymentMethod().name(), e.getVendorName(),
                e.getReference(), costCenterCode, receipt, e.getExpenseReportId());
    }

    /** A cost center by id or code; ADM when none is given. */
    private LedgerCostCenter costCenter(UUID orgId, String value) {
        ledgerSetup.ensure(orgId);
        String v = blankToNull(value) == null ? DEFAULT_COST_CENTER : value.strip();
        List<LedgerCostCenter> all = costCenters.findAll(orgId, false);
        for (LedgerCostCenter c : all) {
            if (c.getId().toString().equalsIgnoreCase(v) || c.getCode().equalsIgnoreCase(v)) return c;
        }
        if (blankToNull(value) == null && !all.isEmpty()) return all.get(0);
        throw new McpCaller.McpToolException("Unknown cost center " + v + "; the organization has: "
                + String.join(", ", all.stream().map(LedgerCostCenter::getCode).toList()));
    }

    private static String category(String value) {
        String c = required(value, "category").toUpperCase(Locale.ROOT);
        if (!Expense.CATEGORIES.contains(c)) {
            throw new McpCaller.McpToolException("category must be one of " + String.join(", ", Expense.CATEGORIES));
        }
        return c;
    }

    private static Payment.Method method(String value) {
        if (value == null || value.isBlank()) return Payment.Method.BANK_TRANSFER;
        String v = value.strip().toLowerCase(Locale.ROOT).replace('-', '_').replace(' ', '_');
        return switch (v) {
            case "transfer", "bank_transfer", "virement", "wire" -> Payment.Method.BANK_TRANSFER;
            case "cheque", "check", "chèque" -> Payment.Method.CHECK;
            case "cash", "especes", "espèces" -> Payment.Method.CASH;
            case "card", "carte", "credit_card" -> Payment.Method.CARD;
            case "direct_debit", "prelevement", "prélèvement" -> Payment.Method.DIRECT_DEBIT;
            case "other", "autre" -> Payment.Method.OTHER;
            default -> throw new McpCaller.McpToolException("method must be transfer, cheque, cash, card, direct_debit or other");
        };
    }

    private static String skuFrom(String name) {
        String base = java.text.Normalizer.normalize(name, java.text.Normalizer.Form.NFD).replaceAll("\\p{M}", "")
                .toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]+", "-").replaceAll("^-|-$", "");
        if (base.length() > 20) base = base.substring(0, 20);
        return (base.isEmpty() ? "P" : base) + "-" + UUID.randomUUID().toString().substring(0, 4).toUpperCase(Locale.ROOT);
    }

    private static boolean contains(String value, String q) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(q);
    }

    private static <E extends Enum<E>> E parse(Class<E> type, String value, String field) {
        try {
            return Enum.valueOf(type, value.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new McpCaller.McpToolException(field + " is not valid: " + value);
        }
    }

    private static String required(String value, String field) {
        if (value == null || value.isBlank()) throw new McpCaller.McpToolException(field + " is required");
        return value.strip();
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    private static LocalDate date(String value, String field) {
        if (value == null || value.isBlank()) return null;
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
