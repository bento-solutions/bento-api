package com.bento.crm.cashplan;

import com.bento.crm.bank.dto.BankDtos;
import com.bento.crm.bank.service.BankService;
import com.bento.crm.bank.service.CashService;
import com.bento.crm.cashplan.CashPlanDtos.*;
import static com.bento.crm.cashplan.CashPlanDtos.*;
import com.bento.crm.common.context.TenantContext;
import com.bento.crm.invoice.model.RecurringInvoice;
import com.bento.crm.ledger.dto.LedgerClosingDtos;
import com.bento.crm.ledger.service.CashRegisterService;
import com.bento.crm.ledger.service.LedgerVatService;
import com.bento.crm.tax.model.TaxDeadline;
import com.bento.crm.tax.model.TaxProfile;
import com.bento.crm.tax.service.TaxRules;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.time.DayOfWeek;
import java.time.YearMonth;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The cash plan: cash today, then week by week what is expected in and out over the coming months,
 * and whether the balance covers it (red below -band, blue within ±band, green above).
 * <ul>
 *   <li>Open invoices and bills, on their planned payment date or due date (late ones: today).</li>
 *   <li>Recurring invoices still to be issued, after their payment terms.</li>
 *   <li>Fixed charges: the latest expense or supplier bill of each series marked as one, repeated at
 *       its frequency until its end date. A bill is paid as many days after its date as the latest one was.</li>
 *   <li>Costs that come back every month guessed from bank lines (salaries, CNSS, rent...), for the
 *       categories no fixed charge covers.</li>
 *   <li>Open deals (the pipeline): what is left to invoice, VAT added, on the delivery date plus the
 *       deal's payment terms. Optional.</li>
 *   <li>Purchase orders sent but not billed, 30 days after delivery.</li>
 *   <li>VAT of each declaration period of the tax calendar: what the ledger holds for its past days,
 *       plus the VAT in the flows above for the rest; a credit carries to the next period.</li>
 *   <li>IS instalments and return, IR on salaries and CNSS: the amount on the deadline, else the
 *       last one paid of the same kind. CNSS is left out when social charges already come from a fixed
 *       charge or the bank lines.</li>
 *   <li>Payroll, from the employees: each month's gross pay of those employed that month, split by
 *       the latest payroll run into net pay (paid at month end), CNSS (the 10th of the next month) and
 *       IR (end of the next month); a month with its own run uses its amounts. Without any run the
 *       gross pay counts as net pay. The employees replace the salaries (and, with a run, the social
 *       charges) guessed from fixed charges and bank lines, and from this month on the CNSS and IR of
 *       the tax calendar.</li>
 * </ul>
 * Everything but open invoices and bills is an estimate; nothing is booked.
 * Not transactional: the VAT summary of a period runs in its own transaction, and one that fails
 * leaves the rest of the plan.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class CashPlanService {

    static final BigDecimal DEFAULT_VAT_RATE = new BigDecimal("0.20");
    static final int CUSTOMER_TERMS_DAYS = 30;
    static final int SUPPLIER_TERMS_DAYS = 30;
    public static final BigDecimal DEFAULT_BAND = new BigDecimal("1000");
    private static final int GAP_ITEMS = 20;
    private static final BigDecimal ZERO = BigDecimal.ZERO;

    private final BankService bankService;
    private final CashService cashService;
    private final CashRegisterService cashRegisterService;
    private final LedgerVatService ledgerVat;
    private final JdbcTemplate jdbc;

    public Plan plan(int months, BigDecimal band, boolean withPipeline) {
        return plan(months, band, withPipeline, LocalDate.now());
    }

    Plan plan(int months, BigDecimal band, boolean withPipeline, LocalDate today) {
        if (months < 1 || months > 24) throw new IllegalArgumentException("Choose a plan of 1 to 24 months");
        BigDecimal b = band == null ? DEFAULT_BAND : band;
        if (b.signum() < 0) throw new IllegalArgumentException("The band cannot be negative");
        UUID orgId = TenantContext.getCurrentOrganizationId();
        LocalDate end = today.plusMonths(months);

        BigDecimal bank = bankService.accounts().stream().filter(BankDtos.Account::active).map(BankDtos.Account::balance)
                .reduce(ZERO, BigDecimal::add);
        BigDecimal register = registerBalance();
        Cash cash = new Cash(bank, register, register == null ? bank : bank.add(register));

        List<Item> items = new ArrayList<>();
        List<Gap> gaps = new ArrayList<>();
        for (BankDtos.ForecastItem f : cashService.openDocuments(orgId, today, end)) {
            items.add(new Item(f.date(), null, f.kind(), f.label(), null, f.amount(), ZERO, "INVOICE", f.invoiceId(), false));
        }
        overdue(orgId, today, gaps);
        for (BankDtos.ForecastItem f : cashService.recurringInvoices(orgId, today, end)) {
            items.add(new Item(f.date(), null, RECURRING_INVOICE, f.label(), null, f.amount(), vatIn(f.amount()), null, null, true));
        }

        Payroll payroll = payroll(orgId, today, end, gaps);
        Set<String> covered = new HashSet<>();
        List<Item> fixed = fixedCharges(orgId, today, end, covered);
        if (payroll.active()) {
            // The employees replace the salaries (and, with a run, the social charges) guessed elsewhere.
            fixed.removeIf(i -> payroll.replaces().contains(i.category()));
            covered.addAll(payroll.replaces());
        }
        items.addAll(fixed);
        items.addAll(payroll.items());
        CashService.RecurringCosts costs = cashService.recurringCosts(orgId, today, end, covered);
        for (BankDtos.ForecastItem f : costs.items()) {
            items.add(new Item(f.date(), f.date(), RECURRING_COST, f.label(), f.label(), f.amount(), ZERO, null, null, true));
        }
        if (!costs.monthly().isEmpty()) {
            gaps.add(new Gap("FIXED_CHARGES_FROM_BANK", costs.monthly().size(),
                    costs.monthly().stream().map(BankDtos.CategoryTotal::amount).reduce(ZERO, BigDecimal::add),
                    costs.monthly().stream().map(c -> new GapItem(null, c.category(), c.amount(), null)).toList()));
        }

        List<Item> pipeline = pipeline(orgId, today, end, gaps);
        if (withPipeline) items.addAll(pipeline);
        items.addAll(purchaseOrders(orgId, today, end));

        // With a payroll run, the payroll holds the CNSS from this month on; last month's comes from the tax calendar.
        boolean socialCovered = !payroll.replaces().contains("SOCIAL_CHARGES") && (covered.contains("SOCIAL_CHARGES")
                || costs.monthly().stream().anyMatch(c -> "SOCIAL_CHARGES".equals(c.category())));
        items.addAll(taxes(orgId, today, end, items, socialCovered, payroll.taxesFrom(), gaps));
        items.sort(Comparator.comparing(Item::date).thenComparing(Item::source));

        List<Week> weeks = weeks(items, cash.total(), today, end, b);
        Coverage coverage = coverage(weeks, cash.total());
        Totals totals = totals(items, pipeline, cash.total(), weeks);
        return new Plan(today, end, withPipeline, b, cash, totals, coverage, weeks, items, gaps,
                new Assumptions(DEFAULT_VAT_RATE, CUSTOMER_TERMS_DAYS, SUPPLIER_TERMS_DAYS, true));
    }

    // ── Sources ──

    private BigDecimal registerBalance() {
        try {
            LedgerClosingDtos.CashRegister r = cashRegisterService.register();
            return r == null ? null : r.balance();
        } catch (RuntimeException e) {
            log.debug("No cash register balance: {}", e.getMessage());
            return null;
        }
    }

    private void overdue(UUID orgId, LocalDate today, List<Gap> gaps) {
        List<GapItem> late = jdbc.query("""
                SELECT * FROM (
                  SELECT i.id, i.invoice_number, COALESCE(pa.name, i.customer_name) AS partner,
                         COALESCE(i.scheduled_payment_date, i.due_date, i.invoice_date + 30) AS expected,
                         i.total - COALESCE((SELECT SUM(p.amount) FROM payment p WHERE p.invoice_id = i.id AND p.deleted_at IS NULL), 0) AS outstanding
                  FROM invoice i LEFT JOIN partner pa ON pa.id = i.partner_id
                  WHERE i.organization_id = ? AND i.deleted_at IS NULL AND i.type = 'CUSTOMER' AND i.total IS NOT NULL
                    AND i.status IN ('SENT', 'PARTIALLY_PAID', 'OVERDUE')
                ) x WHERE outstanding > 0 AND expected < ? ORDER BY expected
                """, (rs, i) -> new GapItem(rs.getObject("id", UUID.class),
                label(rs.getString("invoice_number"), rs.getString("partner")), rs.getBigDecimal("outstanding"),
                rs.getDate("expected").toLocalDate()), orgId, today);
        if (!late.isEmpty()) {
            gaps.add(new Gap("OVERDUE_RECEIVABLES", late.size(), sum(late),
                    late.size() > GAP_ITEMS ? late.subList(0, GAP_ITEMS) : late));
        }
    }

    /** A fixed charge as recorded: the latest one of its series is repeated. */
    private record FixedRecord(String key, UUID id, String refType, LocalDate date, int lag, BigDecimal amount,
                               BigDecimal vat, String label, String category, RecurringInvoice.Frequency frequency,
                               LocalDate until) {}

    /** Fixed charges repeated; the categories they cover are added to {@code covered}. */
    private List<Item> fixedCharges(UUID orgId, LocalDate today, LocalDate end, Set<String> covered) {
        Map<String, FixedRecord> latest = new HashMap<>();
        jdbc.query("""
                SELECT e.id, e.expense_date, e.category, e.amount, COALESCE(e.vat_amount, 0) AS vat, e.description,
                       COALESCE(p.name, e.vendor_name) AS vendor, e.vendor_partner_id, e.fixed_frequency, e.fixed_until
                FROM expense e LEFT JOIN partner p ON p.id = e.vendor_partner_id
                WHERE e.organization_id = ? AND e.deleted_at IS NULL AND e.fixed_charge
                """, rs -> {
            RecurringInvoice.Frequency f = frequency(rs.getString("fixed_frequency"));
            String vendor = rs.getString("vendor");
            UUID vendorId = rs.getObject("vendor_partner_id", UUID.class);
            String category = rs.getString("category");
            String key = "E|" + category + "|" + (vendorId != null ? vendorId : vendor == null ? "" : vendor.trim().toLowerCase(Locale.ROOT)) + "|" + f;
            String description = rs.getString("description");
            keepLatest(latest, new FixedRecord(key, rs.getObject("id", UUID.class), "EXPENSE",
                    rs.getDate("expense_date").toLocalDate(), 0, rs.getBigDecimal("amount"), rs.getBigDecimal("vat"),
                    firstOf(description, vendor, category), category, f, date(rs.getDate("fixed_until"))));
        }, orgId);
        jdbc.query("""
                SELECT i.id, i.invoice_date, i.due_date, i.total, COALESCE(i.tax, 0) AS vat, i.invoice_number,
                       p.name AS vendor, i.partner_id, i.fixed_frequency, i.fixed_until, i.fixed_category
                FROM invoice i LEFT JOIN partner p ON p.id = i.partner_id
                WHERE i.organization_id = ? AND i.deleted_at IS NULL AND i.fixed_charge AND i.type = 'VENDOR'
                  AND COALESCE(i.kind, 'INVOICE') <> 'CREDIT_NOTE' AND i.status <> 'CREDITED'
                  AND i.total IS NOT NULL AND i.invoice_date IS NOT NULL
                """, rs -> {
            RecurringInvoice.Frequency f = frequency(rs.getString("fixed_frequency"));
            LocalDate date = rs.getDate("invoice_date").toLocalDate();
            LocalDate due = date(rs.getDate("due_date"));
            int lag = due == null ? SUPPLIER_TERMS_DAYS : (int) Math.max(0, ChronoUnit.DAYS.between(date, due));
            String category = rs.getString("fixed_category");
            String key = "B|" + rs.getObject("partner_id", UUID.class) + "|" + (category == null ? "" : category) + "|" + f;
            keepLatest(latest, new FixedRecord(key, rs.getObject("id", UUID.class), "INVOICE", date, lag,
                    rs.getBigDecimal("total"), rs.getBigDecimal("vat"),
                    firstOf(rs.getString("vendor"), rs.getString("invoice_number"), category), category, f,
                    date(rs.getDate("fixed_until"))));
        }, orgId);

        List<Item> items = new ArrayList<>();
        for (FixedRecord r : latest.values()) {
            if (r.until() != null && r.until().isBefore(today)) continue; // ended
            if (r.category() != null) covered.add(r.category());
            for (int n = 1; n < 1000; n++) {
                LocalDate d = CashService.next(r.date(), r.frequency(), n);
                if (r.until() != null && d.isAfter(r.until())) break;
                LocalDate pay = d.plusDays(r.lag());
                if (pay.isAfter(end)) break;
                if (pay.isBefore(today)) continue; // already in today's cash, or never recorded
                items.add(new Item(pay, d, FIXED_CHARGE, r.label(), r.category(), r.amount().negate(), r.vat().negate(),
                        r.refType(), r.id(), true));
            }
        }
        return items;
    }

    private static void keepLatest(Map<String, FixedRecord> latest, FixedRecord r) {
        latest.merge(r.key(), r, (a, b) -> b.date().isAfter(a.date()) ? b : a);
    }

    /** Open deals: what is left to invoice, VAT added, on the delivery date plus the payment terms. */
    private List<Item> pipeline(UUID orgId, LocalDate today, LocalDate end, List<Gap> gaps) {
        List<Item> items = new ArrayList<>();
        List<GapItem> undated = new ArrayList<>();
        BigDecimal factor = BigDecimal.ONE.add(DEFAULT_VAT_RATE);
        jdbc.query("""
                SELECT d.id, d.title, pa.name AS partner, d.amount, d.order_total_amount, d.estimated_delivery_date,
                       d.requested_delivery_date, d.payment_terms,
                       COALESCE((SELECT SUM(i.total) FROM invoice i WHERE i.organization_id = d.organization_id AND i.deal_id = d.id
                                   AND i.deleted_at IS NULL AND i.type = 'CUSTOMER' AND i.status NOT IN ('DRAFT', 'CREDITED')
                                   AND COALESCE(i.kind, 'INVOICE') <> 'CREDIT_NOTE'), 0) AS invoiced
                FROM deal d LEFT JOIN partner pa ON pa.id = d.partner_id
                WHERE d.organization_id = ? AND d.deleted_at IS NULL
                  AND d.stage IN ('OPEN', 'PO_SENT', 'AWAITING_DELIVERY', 'AWAITING_INVOICING')
                """, rs -> {
            BigDecimal total = rs.getBigDecimal("order_total_amount");
            BigDecimal ht = total != null && total.signum() > 0 ? total : rs.getBigDecimal("amount");
            if (ht == null || ht.signum() <= 0) return;
            BigDecimal left = ht.multiply(factor).subtract(rs.getBigDecimal("invoiced")).setScale(2, RoundingMode.HALF_UP);
            if (left.signum() <= 0) return;
            UUID id = rs.getObject("id", UUID.class);
            String label = label(rs.getString("title"), rs.getString("partner"));
            LocalDate finish = date(rs.getDate("estimated_delivery_date"));
            if (finish == null) finish = date(rs.getDate("requested_delivery_date"));
            if (finish == null) {
                undated.add(new GapItem(id, label, left, null));
                return;
            }
            LocalDate pay = payDate(finish, rs.getString("payment_terms"), CUSTOMER_TERMS_DAYS);
            if (pay.isBefore(today)) pay = today;
            if (pay.isAfter(end)) return;
            items.add(new Item(pay, finish, PIPELINE, label, null, left, vatIn(left), "DEAL", id, true));
        }, orgId);
        if (!undated.isEmpty()) {
            gaps.add(new Gap("DEALS_WITHOUT_DATE", undated.size(), sum(undated),
                    undated.size() > GAP_ITEMS ? undated.subList(0, GAP_ITEMS) : undated));
        }
        return items;
    }

    private static final Pattern DAYS = Pattern.compile("(\\d{1,3})");
    private static final Pattern ON_RECEIPT = Pattern.compile("r[ée]ception|comptant|imm[ée]diat|on receipt|upon receipt|cash on delivery|immediate");
    private static final Pattern END_OF_MONTH = Pattern.compile("fin de mois|\\bfdm\\b|end of month|\\beom\\b");

    /** The day a payment is expected from free-text terms: "30 jours", "60 days end of month", "à réception"... */
    static LocalDate payDate(LocalDate from, String terms, int defaultDays) {
        if (terms == null || terms.isBlank()) return from.plusDays(defaultDays);
        String t = terms.toLowerCase(Locale.ROOT);
        Matcher m = DAYS.matcher(t);
        LocalDate d;
        if (m.find()) d = from.plusDays(Integer.parseInt(m.group(1)));
        else if (ON_RECEIPT.matcher(t).find()) d = from;
        else d = from.plusDays(defaultDays);
        if (END_OF_MONTH.matcher(t).find()) d = d.with(TemporalAdjusters.lastDayOfMonth());
        return d;
    }

    /** Purchase orders sent and not billed yet: paid 30 days after delivery (or after the order when no delivery date). */
    private List<Item> purchaseOrders(UUID orgId, LocalDate today, LocalDate end) {
        List<Item> items = new ArrayList<>();
        jdbc.query("""
                SELECT po.id, po.order_number, pa.name AS vendor, po.order_date, po.delivery_date, po.total, COALESCE(po.tax, 0) AS vat
                FROM purchase_order po LEFT JOIN partner pa ON pa.id = po.vendor_partner_id
                WHERE po.organization_id = ? AND po.deleted_at IS NULL AND po.status IN ('SENT', 'CONFIRMED', 'DELIVERED')
                  AND po.total > 0
                  AND NOT EXISTS (SELECT 1 FROM invoice i WHERE i.purchase_order_id = po.id AND i.deleted_at IS NULL
                                    AND i.status <> 'CREDITED')
                """, rs -> {
            LocalDate base = date(rs.getDate("delivery_date"));
            if (base == null) base = date(rs.getDate("order_date"));
            LocalDate pay = base == null ? today : base.plusDays(SUPPLIER_TERMS_DAYS);
            if (pay.isBefore(today)) pay = today;
            if (pay.isAfter(end)) return;
            items.add(new Item(pay, base, PURCHASE_ORDER, label(rs.getString("order_number"), rs.getString("vendor")), null,
                    rs.getBigDecimal("total").negate(), rs.getBigDecimal("vat").negate(), "PURCHASE_ORDER",
                    rs.getObject("id", UUID.class), true));
        }, orgId);
        return items;
    }

    /**
     * The payroll flows. replaces: the fixed-charge and bank categories they stand for. taxesFrom: the
     * first month whose CNSS and IR the tax calendar no longer counts (null: it counts them all).
     */
    private record Payroll(List<Item> items, Set<String> replaces, YearMonth taxesFrom) {
        boolean active() { return !items.isEmpty() || !replaces.isEmpty(); }
    }

    /** One month's payroll: what goes to the staff (net pay and other deductions), to the CNSS and as IR. */
    private record PayrollMonth(UUID runId, BigDecimal net, BigDecimal cnss, BigDecimal ir) {}

    private Payroll payroll(UUID orgId, LocalDate today, LocalDate end, List<Gap> gaps) {
        record Employee(LocalDate hired, LocalDate left, BigDecimal gross) {}
        List<Employee> staff = jdbc.query("""
                SELECT hire_date, exit_date, monthly_gross FROM employee
                WHERE organization_id = ? AND deleted_at IS NULL AND monthly_gross > 0
                """, (rs, i) -> new Employee(rs.getDate("hire_date").toLocalDate(), date(rs.getDate("exit_date")),
                rs.getBigDecimal("monthly_gross")), orgId);
        if (staff.isEmpty()) return new Payroll(List.of(), Set.of(), null);

        Map<YearMonth, PayrollMonth> runs = new HashMap<>();
        PayrollMonth[] latest = {null};
        BigDecimal[] latestGross = {null};
        jdbc.query("""
                SELECT id, period, gross_salaries, employee_social, income_tax, other_deductions, net_pay, employer_social
                FROM payroll_run WHERE organization_id = ? AND deleted_at IS NULL ORDER BY period
                """, rs -> {
            PayrollMonth m = new PayrollMonth(rs.getObject("id", UUID.class),
                    rs.getBigDecimal("net_pay").add(rs.getBigDecimal("other_deductions")),
                    rs.getBigDecimal("employee_social").add(rs.getBigDecimal("employer_social")),
                    rs.getBigDecimal("income_tax"));
            runs.put(YearMonth.parse(rs.getString("period")), m);
            latest[0] = m;
            latestGross[0] = rs.getBigDecimal("gross_salaries");
        }, orgId);

        List<Item> items = new ArrayList<>();
        YearMonth first = YearMonth.from(today);
        for (YearMonth m = first; !m.atDay(1).isAfter(end); m = m.plusMonths(1)) {
            final YearMonth month = m;
            BigDecimal gross = staff.stream()
                    .filter(e -> !e.hired().isAfter(month.atEndOfMonth()) && (e.left() == null || !e.left().isBefore(month.atDay(1))))
                    .map(Employee::gross).reduce(ZERO, BigDecimal::add);
            PayrollMonth p = runs.get(m);
            boolean fromRun = p != null;
            if (p == null) {
                if (gross.signum() <= 0) continue;
                p = latest[0] == null ? new PayrollMonth(null, gross, null, null)
                        : new PayrollMonth(null, share(gross, latest[0].net(), latestGross[0]),
                                share(gross, latest[0].cnss(), latestGross[0]), share(gross, latest[0].ir(), latestGross[0]));
            }
            String period = m.toString();
            String refType = fromRun ? "PAYROLL_RUN" : null;
            addPayroll(items, m.atEndOfMonth(), m, period, PAYROLL_NET, p.net(), refType, p.runId(), today, end);
            addPayroll(items, m.plusMonths(1).atDay(10), m, period, PAYROLL_CNSS, p.cnss(), refType, p.runId(), today, end);
            addPayroll(items, m.plusMonths(1).atEndOfMonth(), m, period, PAYROLL_IR, p.ir(), refType, p.runId(), today, end);
        }
        if (latest[0] == null) {
            BigDecimal monthly = staff.stream()
                    .filter(e -> !e.hired().isAfter(today) && (e.left() == null || !e.left().isBefore(today)))
                    .map(Employee::gross).reduce(ZERO, BigDecimal::add);
            gaps.add(new Gap("PAYROLL_WITHOUT_RUN", staff.size(), monthly, List.of()));
            return new Payroll(items, Set.of("SALARIES"), null);
        }
        return new Payroll(items, Set.of("SALARIES", "SOCIAL_CHARGES"), first);
    }

    private static void addPayroll(List<Item> items, LocalDate date, YearMonth month, String period, String category,
                                   BigDecimal amount, String refType, UUID refId, LocalDate today, LocalDate end) {
        if (amount == null || amount.signum() <= 0 || date.isBefore(today) || date.isAfter(end)) return;
        items.add(new Item(date, month.atEndOfMonth(), PAYROLL, period, category,
                amount.setScale(2, RoundingMode.HALF_UP).negate(), ZERO, refType, refId, true));
    }

    /** part / whole of the latest run, applied to this month's gross pay. */
    private static BigDecimal share(BigDecimal gross, BigDecimal part, BigDecimal whole) {
        if (whole == null || whole.signum() <= 0) return null;
        return gross.multiply(part).divide(whole, 2, RoundingMode.HALF_UP);
    }

    private record Stored(UUID id, String status, BigDecimal amount) {}

    /** VAT and the other taxes of the company's own tax calendar. */
    private List<Item> taxes(UUID orgId, LocalDate today, LocalDate end, List<Item> flows, boolean socialCovered,
                             YearMonth payrollFrom, List<Gap> gaps) {
        List<TaxProfile> profiles = jdbc.query("""
                SELECT vat_regime, corporate_tax, fiscal_year_end_month, has_employees FROM tax_profile
                WHERE organization_id = ? AND partner_id IS NULL AND deleted_at IS NULL AND is_active ORDER BY created_at LIMIT 1
                """, (rs, i) -> {
            TaxProfile p = new TaxProfile();
            p.setVatRegime(TaxProfile.VatRegime.valueOf(rs.getString("vat_regime")));
            p.setCorporateTax(rs.getBoolean("corporate_tax"));
            p.setFiscalYearEndMonth(rs.getInt("fiscal_year_end_month"));
            p.setHasEmployees(rs.getBoolean("has_employees"));
            return p;
        }, orgId);
        if (profiles.isEmpty()) {
            gaps.add(new Gap("NO_TAX_PROFILE", 1, null, List.of()));
            return List.of();
        }
        Map<String, Stored> stored = new HashMap<>();
        jdbc.query("""
                SELECT id, kind, period_label, status, amount FROM tax_deadline
                WHERE organization_id = ? AND partner_id IS NULL AND deleted_at IS NULL
                """, rs -> {
            stored.put(rs.getString("kind") + "|" + rs.getString("period_label"),
                    new Stored(rs.getObject("id", UUID.class), rs.getString("status"), rs.getBigDecimal("amount")));
        }, orgId);
        Map<String, BigDecimal> lastPaid = new HashMap<>();
        jdbc.query("""
                SELECT DISTINCT ON (kind) kind, amount FROM tax_deadline
                WHERE organization_id = ? AND partner_id IS NULL AND deleted_at IS NULL AND status = 'DONE' AND amount IS NOT NULL
                ORDER BY kind, due_date DESC
                """, rs -> {
            lastPaid.put(rs.getString("kind"), rs.getBigDecimal("amount"));
        }, orgId);

        List<TaxRules.Deadline> deadlines = new ArrayList<>(TaxRules.between(profiles.get(0), today, end));
        deadlines.sort(Comparator.comparing(TaxRules.Deadline::periodStart).thenComparing(TaxRules.Deadline::dueDate));
        List<Item> items = new ArrayList<>();
        List<GapItem> unknown = new ArrayList<>();
        BigDecimal credit = ZERO;
        boolean ledgerFailed = false;
        for (TaxRules.Deadline d : deadlines) {
            Stored s = stored.get(d.kind().name() + "|" + d.periodLabel());
            if (s != null && !"TODO".equals(s.status())) continue; // filed, or not applicable
            UUID ref = s == null ? null : s.id();
            String kind = d.kind().name();
            if (d.kind() == TaxDeadline.Kind.TVA) {
                if (s != null && s.amount() != null) {
                    if (s.amount().signum() > 0) items.add(new Item(d.dueDate(), d.periodEnd(), VAT, d.periodLabel(), kind, s.amount().negate(), ZERO, "TAX_DEADLINE", ref, false));
                    continue;
                }
                BigDecimal net = ZERO;
                if (d.periodStart().isBefore(today)) {
                    try {
                        LocalDate to = d.periodEnd().isBefore(today) ? d.periodEnd() : today.minusDays(1);
                        LedgerClosingDtos.VatSummary v = ledgerVat.summary(d.periodStart(), to);
                        net = nz(v.due()).subtract(nz(v.credit()));
                    } catch (RuntimeException e) {
                        log.debug("VAT of {} not read from the ledger: {}", d.periodLabel(), e.getMessage());
                        ledgerFailed = true;
                    }
                }
                LocalDate from = d.periodStart().isBefore(today) ? today : d.periodStart();
                for (Item f : flows) {
                    if (!f.date().isBefore(from) && !f.date().isAfter(d.periodEnd())) net = net.add(f.vat());
                }
                net = net.subtract(credit).setScale(2, RoundingMode.HALF_UP);
                if (net.signum() <= 0) {
                    credit = net.negate();
                    continue;
                }
                credit = ZERO;
                items.add(new Item(d.dueDate(), d.periodEnd(), VAT, d.periodLabel(), kind, net.negate(), ZERO, "TAX_DEADLINE", ref, true));
                continue;
            }
            if (d.kind() == TaxDeadline.Kind.IR_ANNUAL_SALARIES) continue; // a declaration, nothing to pay
            if (payrollFrom != null && (d.kind() == TaxDeadline.Kind.CNSS || d.kind() == TaxDeadline.Kind.IR_SALARIES)
                    && !YearMonth.from(d.periodStart()).isBefore(payrollFrom)) continue; // in the payroll
            if (d.kind() == TaxDeadline.Kind.CNSS && socialCovered) continue; // already in the social charges
            BigDecimal amount = s != null && s.amount() != null ? s.amount() : lastPaid.get(kind);
            if (amount == null) {
                unknown.add(new GapItem(ref, kind + " " + d.periodLabel(), null, d.dueDate()));
                continue;
            }
            if (amount.signum() > 0) {
                items.add(new Item(d.dueDate(), d.periodEnd(), TAX, d.periodLabel(), kind, amount.negate(), ZERO, "TAX_DEADLINE", ref,
                        s == null || s.amount() == null));
            }
        }
        if (!unknown.isEmpty()) {
            gaps.add(new Gap("TAX_AMOUNT_UNKNOWN", unknown.size(), null,
                    unknown.size() > GAP_ITEMS ? unknown.subList(0, GAP_ITEMS) : unknown));
        }
        if (ledgerFailed) gaps.add(new Gap("VAT_FROM_LEDGER_FAILED", 1, null, List.of()));
        return items;
    }

    // ── Weeks and totals ──

    static String status(BigDecimal balance, BigDecimal band) {
        if (balance.compareTo(band.negate()) < 0) return RED;
        if (balance.compareTo(band) <= 0) return BLUE;
        return GREEN;
    }

    private static List<Week> weeks(List<Item> items, BigDecimal start, LocalDate today, LocalDate end, BigDecimal band) {
        LocalDate week0 = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        int count = (int) (ChronoUnit.DAYS.between(week0, end) / 7) + 1;
        List<Map<String, BigDecimal>> in = new ArrayList<>(), out = new ArrayList<>();
        for (int w = 0; w < count; w++) {
            in.add(new LinkedHashMap<>());
            out.add(new LinkedHashMap<>());
        }
        for (Item it : items) {
            int w = (int) Math.min(count - 1, Math.max(0, ChronoUnit.DAYS.between(week0, it.date()) / 7));
            if (it.amount().signum() >= 0) in.get(w).merge(it.source(), it.amount(), BigDecimal::add);
            else out.get(w).merge(it.source(), it.amount().negate(), BigDecimal::add);
        }
        List<Week> weeks = new ArrayList<>();
        BigDecimal running = start;
        for (int w = 0; w < count; w++) {
            BigDecimal ti = in.get(w).values().stream().reduce(ZERO, BigDecimal::add);
            BigDecimal to = out.get(w).values().stream().reduce(ZERO, BigDecimal::add);
            running = running.add(ti).subtract(to);
            weeks.add(new Week(week0.plusWeeks(w), in.get(w), out.get(w), ti, to, running, status(running, band)));
        }
        return weeks;
    }

    private static Coverage coverage(List<Week> weeks, BigDecimal start) {
        BigDecimal lowest = start;
        LocalDate lowestWeek = weeks.isEmpty() ? null : weeks.get(0).weekStart();
        LocalDate firstRed = null;
        int red = 0, blue = 0, green = 0;
        for (Week w : weeks) {
            if (w.balance().compareTo(lowest) < 0) {
                lowest = w.balance();
                lowestWeek = w.weekStart();
            }
            switch (w.status()) {
                case RED -> {
                    red++;
                    if (firstRed == null) firstRed = w.weekStart();
                }
                case BLUE -> blue++;
                default -> green++;
            }
        }
        String status = red > 0 ? RED : blue > 0 ? BLUE : GREEN;
        return new Coverage(status, lowest, lowestWeek, firstRed, red, blue, green);
    }

    private static Totals totals(List<Item> items, List<Item> pipeline, BigDecimal cash, List<Week> weeks) {
        BigDecimal receivables = total(items, RECEIVABLE), payables = total(items, PAYABLE).negate();
        BigDecimal inflow = items.stream().map(Item::amount).filter(a -> a.signum() > 0).reduce(ZERO, BigDecimal::add);
        BigDecimal outflow = items.stream().map(Item::amount).filter(a -> a.signum() < 0).reduce(ZERO, BigDecimal::add).negate();
        return new Totals(receivables, payables, cash.add(receivables).subtract(payables),
                pipeline.stream().map(Item::amount).reduce(ZERO, BigDecimal::add), total(items, RECURRING_INVOICE),
                total(items, FIXED_CHARGE).add(total(items, RECURRING_COST)).negate(), total(items, PURCHASE_ORDER).negate(),
                total(items, VAT).negate(), total(items, TAX).negate(), inflow, outflow,
                weeks.isEmpty() ? cash : weeks.get(weeks.size() - 1).balance(), total(items, PAYROLL).negate());
    }

    // ── Helpers ──

    private static BigDecimal total(List<Item> items, String source) {
        return items.stream().filter(i -> source.equals(i.source())).map(Item::amount).reduce(ZERO, BigDecimal::add);
    }

    /** The VAT in an amount with VAT, at the default rate. */
    private static BigDecimal vatIn(BigDecimal gross) {
        return gross.multiply(DEFAULT_VAT_RATE).divide(BigDecimal.ONE.add(DEFAULT_VAT_RATE), 2, RoundingMode.HALF_UP);
    }

    private static BigDecimal sum(List<GapItem> items) {
        return items.stream().map(GapItem::amount).filter(Objects::nonNull).reduce(ZERO, BigDecimal::add);
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? ZERO : v;
    }

    private static LocalDate date(Date d) {
        return d == null ? null : d.toLocalDate();
    }

    private static RecurringInvoice.Frequency frequency(String f) {
        return f == null ? RecurringInvoice.Frequency.MONTHLY : RecurringInvoice.Frequency.valueOf(f);
    }

    private static String label(String a, String b) {
        String s = ((a == null ? "" : a.trim()) + " " + (b == null ? "" : b.trim())).trim();
        return s.isEmpty() ? null : s;
    }

    private static String firstOf(String... values) {
        for (String v : values) if (v != null && !v.isBlank()) return v.trim();
        return null;
    }
}
