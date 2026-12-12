package com.bento.crm.cashplan;

import com.bento.crm.common.context.TenantContext;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The cash forecast: month by month, what is realistically coming in and going out (documents
 * already issued or committed) next to what is estimated (deals, taxes, provisions).
 *
 * <ul>
 *   <li>Realistic income: open customer invoices, moved by how late each customer usually pays;
 *       recurring invoices.</li>
 *   <li>Estimated income: won deals not invoiced yet (in full) and open deals (at the open-deal
 *       probability), on their delivery date (else the order date plus the project length) plus
 *       their payment terms.</li>
 *   <li>Realistic expenses: open supplier bills, fixed charges, payroll, purchase orders.</li>
 *   <li>Estimated expenses: VAT due (collected minus deductible, per the tax calendar), corporate tax
 *       (instalments and the year-end balance, estimated from the year's result when not known),
 *       other taxes, costs seen recurring in the bank, and provisions.</li>
 * </ul>
 * Built on {@link CashPlanService}, so both screens agree.
 */
@Service
@RequiredArgsConstructor
public class CashForecastService {

    public static final String REALISTIC_IN = "REALISTIC_IN", ESTIMATED_IN = "ESTIMATED_IN",
            REALISTIC_OUT = "REALISTIC_OUT", ESTIMATED_OUT = "ESTIMATED_OUT";
    static final String PROVISION = "PROVISION", CORPORATE_TAX = "CORPORATE_TAX";
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final BigDecimal ZERO = BigDecimal.ZERO;
    /** Minimum contribution (cotisation minimale): a share of the revenue owed even without profit. */
    static final BigDecimal MINIMUM_CONTRIBUTION = new BigDecimal("0.0025");

    private final CashPlanService plans;
    private final JdbcTemplate jdbc;

    // ── Settings ──

    public record Settings(BigDecimal provisionPercent, BigDecimal openDealProbability, int projectDays, BigDecimal isRate) {
        static final Settings DEFAULT = new Settings(new BigDecimal("5"), new BigDecimal("40"), 30, new BigDecimal("20"));
    }

    public Settings settings() {
        UUID org = TenantContext.getCurrentOrganizationId();
        List<Settings> rows = jdbc.query("""
                SELECT provision_percent, open_deal_probability, project_days, is_rate FROM cash_forecast_settings
                WHERE organization_id = ?""", (rs, i) -> new Settings(rs.getBigDecimal(1), rs.getBigDecimal(2), rs.getInt(3),
                rs.getBigDecimal(4)), org);
        return rows.isEmpty() ? Settings.DEFAULT : rows.get(0);
    }

    public Settings saveSettings(Settings s, UUID by) {
        check(s.provisionPercent(), 0, 50, "Provisions must be between 0 and 50 %");
        check(s.openDealProbability(), 0, 100, "The open-deal probability must be between 0 and 100 %");
        check(s.isRate(), 0, 40, "The corporate tax rate must be between 0 and 40 %");
        if (s.projectDays() < 0 || s.projectDays() > 730) throw new IllegalArgumentException("The project length must be 0 to 730 days");
        jdbc.update("""
                INSERT INTO cash_forecast_settings (organization_id, provision_percent, open_deal_probability, project_days, is_rate, updated_by)
                VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT (organization_id) DO UPDATE SET provision_percent = EXCLUDED.provision_percent,
                    open_deal_probability = EXCLUDED.open_deal_probability, project_days = EXCLUDED.project_days,
                    is_rate = EXCLUDED.is_rate, updated_at = now(), updated_by = EXCLUDED.updated_by
                """, TenantContext.getCurrentOrganizationId(), s.provisionPercent(), s.openDealProbability(), s.projectDays(),
                s.isRate(), by);
        return settings();
    }

    private static void check(BigDecimal v, int min, int max, String message) {
        if (v == null || v.compareTo(BigDecimal.valueOf(min)) < 0 || v.compareTo(BigDecimal.valueOf(max)) > 0) {
            throw new IllegalArgumentException(message);
        }
    }

    // ── The forecast ──

    /** One expected flow, amount positive, in one of the four groups. basis explains the estimate. */
    public record Line(LocalDate date, String group, String source, String label, BigDecimal amount, String basis,
                       String refType, UUID refId) {}

    /** balance: cash at the month's end counting invoiced income only, and all expenses. */
    public record Month(String month, BigDecimal realisticIn, BigDecimal estimatedIn, BigDecimal realisticOut,
                        BigDecimal estimatedOut, BigDecimal net, BigDecimal balance) {}

    /** Per group, the total and its parts by source. */
    public record Group(BigDecimal total, Map<String, BigDecimal> bySource) {}

    public record Forecast(LocalDate today, int months, BigDecimal cash, Settings settings, List<Month> monthly,
                           Map<String, Group> groups, BigDecimal netWorkingCapital, BigDecimal endBalance,
                           BigDecimal lowestBalance, String lowestMonth, List<Line> lines, List<Line> taxDeadlines,
                           List<String> notes) {}

    public Forecast forecast(int months) {
        return forecast(months, LocalDate.now());
    }

    Forecast forecast(int months, LocalDate today) {
        if (months < 1 || months > 12) throw new IllegalArgumentException("Choose a forecast of 1 to 12 months");
        UUID org = TenantContext.getCurrentOrganizationId();
        Settings s = settings();
        CashPlanDtos.Plan plan = plans.plan(months, null, true, today);
        LocalDate end = plan.end();
        List<Line> lines = new ArrayList<>();
        List<String> notes = new ArrayList<>();

        Map<UUID, Integer> delays = paymentDelays(org);
        Map<UUID, UUID> invoicePartner = new HashMap<>();
        jdbc.query("SELECT id, partner_id FROM invoice WHERE organization_id = ? AND type = 'CUSTOMER' AND deleted_at IS NULL",
                rs -> { invoicePartner.put(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)); }, org);
        Map<UUID, String> dealStage = new HashMap<>();
        jdbc.query("SELECT id, stage FROM deal WHERE organization_id = ? AND deleted_at IS NULL",
                rs -> { dealStage.put(rs.getObject(1, UUID.class), rs.getString(2)); }, org);
        BigDecimal openWeight = s.openDealProbability().divide(HUNDRED, 4, RoundingMode.HALF_UP);
        int shifted = 0;

        for (CashPlanDtos.Item i : plan.items()) {
            BigDecimal amount = i.amount().abs();
            if (amount.signum() == 0) continue;
            switch (i.source()) {
                case "RECEIVABLE" -> {
                    // When the customer usually pays late, the money comes later than the due date.
                    UUID partner = i.refId() == null ? null : invoicePartner.get(i.refId());
                    int delay = partner == null ? 0 : delays.getOrDefault(partner, 0);
                    LocalDate when = i.date().plusDays(Math.max(0, delay));
                    if (delay > 0) shifted++;
                    if (when.isAfter(end)) continue;
                    lines.add(new Line(when, REALISTIC_IN, i.source(), i.label(), amount,
                            delay > 0 ? "DELAY:" + delay : "DUE_DATE", i.refType(), i.refId()));
                }
                case CashPlanDtos.RECURRING_INVOICE -> lines.add(line(i, REALISTIC_IN, amount, "SCHEDULE"));
                case CashPlanDtos.PIPELINE -> {
                    String stage = dealStage.get(i.refId());
                    boolean open = stage == null || "OPEN".equals(stage);
                    BigDecimal weighted = open ? amount.multiply(openWeight).setScale(2, RoundingMode.HALF_UP) : amount;
                    lines.add(line(i, ESTIMATED_IN, weighted, open ? "OPEN_DEAL:" + s.openDealProbability().stripTrailingZeros().toPlainString() : "WON_DEAL"));
                }
                case "PAYABLE", CashPlanDtos.FIXED_CHARGE, CashPlanDtos.PAYROLL, CashPlanDtos.PURCHASE_ORDER ->
                        lines.add(line(i, REALISTIC_OUT, amount, i.source()));
                case CashPlanDtos.VAT, CashPlanDtos.TAX, CashPlanDtos.RECURRING_COST ->
                        lines.add(line(i, ESTIMATED_OUT, amount, i.source()));
                default -> { /* nothing else is a flow */ }
            }
        }
        if (shifted > 0) notes.add("CUSTOMER_DELAYS:" + shifted);

        // Deals without a delivery date: the order date plus the project length, then the payment terms.
        undatedDeals(org, plan, s, today, end, openWeight, lines, notes);
        // Corporate tax the calendar could not price: estimated from the year's result.
        corporateTax(org, plan, s, today, end, lines, notes);

        lines.sort((a, b) -> a.date().compareTo(b.date()));

        // Months, then provisions as a share of each month's expenses.
        Map<YearMonth, BigDecimal[]> byMonth = new LinkedHashMap<>();
        for (YearMonth m = YearMonth.from(today); !m.atDay(1).isAfter(end); m = m.plusMonths(1)) {
            byMonth.put(m, new BigDecimal[] {ZERO, ZERO, ZERO, ZERO});
        }
        for (Line l : lines) {
            BigDecimal[] b = byMonth.get(YearMonth.from(l.date()));
            if (b != null) b[index(l.group())] = b[index(l.group())].add(l.amount());
        }
        BigDecimal provisionRate = s.provisionPercent().divide(HUNDRED, 4, RoundingMode.HALF_UP);
        if (provisionRate.signum() > 0) {
            for (Map.Entry<YearMonth, BigDecimal[]> e : byMonth.entrySet()) {
                BigDecimal p = e.getValue()[2].add(e.getValue()[3]).multiply(provisionRate).setScale(2, RoundingMode.HALF_UP);
                if (p.signum() > 0) {
                    LocalDate d = e.getKey().atEndOfMonth().isAfter(end) ? end : e.getKey().atEndOfMonth();
                    lines.add(new Line(d, ESTIMATED_OUT, PROVISION, "Provisions " + e.getKey(), p,
                            "PROVISION:" + s.provisionPercent().stripTrailingZeros().toPlainString(), null, null));
                    e.getValue()[3] = e.getValue()[3].add(p);
                }
            }
        }

        BigDecimal cash = plan.cash().total();
        BigDecimal balance = cash;
        BigDecimal lowest = cash;
        String lowestMonth = null;
        List<Month> monthly = new ArrayList<>();
        for (Map.Entry<YearMonth, BigDecimal[]> e : byMonth.entrySet()) {
            BigDecimal[] b = e.getValue();
            BigDecimal net = b[0].add(b[1]).subtract(b[2]).subtract(b[3]);
            // The balance is cautious: it counts only invoiced income (no deals), and every expense, due or estimated.
            balance = balance.add(b[0]).subtract(b[2]).subtract(b[3]);
            if (balance.compareTo(lowest) < 0) {
                lowest = balance;
                lowestMonth = e.getKey().toString();
            }
            monthly.add(new Month(e.getKey().toString(), b[0], b[1], b[2], b[3], net, balance));
        }

        Map<String, Group> groups = new LinkedHashMap<>();
        for (String g : List.of(REALISTIC_IN, ESTIMATED_IN, REALISTIC_OUT, ESTIMATED_OUT)) {
            Map<String, BigDecimal> parts = new LinkedHashMap<>();
            BigDecimal total = ZERO;
            for (Line l : lines) {
                if (!l.group().equals(g)) continue;
                parts.merge(l.source(), l.amount(), BigDecimal::add);
                total = total.add(l.amount());
            }
            groups.put(g, new Group(total, parts));
        }
        BigDecimal netCapital = groups.get(REALISTIC_IN).total().add(groups.get(ESTIMATED_IN).total())
                .subtract(groups.get(REALISTIC_OUT).total()).subtract(groups.get(ESTIMATED_OUT).total());
        List<Line> taxes = lines.stream().filter(l -> l.source().equals(CashPlanDtos.VAT) || l.source().equals(CashPlanDtos.TAX)
                || l.source().equals(CORPORATE_TAX)).toList();
        lines.sort((a, b) -> a.date().compareTo(b.date()));
        plan.gaps().stream().filter(g -> g.code().equals("NO_TAX_PROFILE")).findAny().ifPresent(g -> notes.add("NO_TAX_PROFILE"));
        return new Forecast(today, months, cash, s, monthly, groups, netCapital, balance, lowest, lowestMonth, lines, taxes, notes);
    }

    private static int index(String group) {
        return switch (group) {
            case REALISTIC_IN -> 0;
            case ESTIMATED_IN -> 1;
            case REALISTIC_OUT -> 2;
            default -> 3;
        };
    }

    private static Line line(CashPlanDtos.Item i, String group, BigDecimal amount, String basis) {
        return new Line(i.date(), group, i.source(), i.label(), amount, basis, i.refType(), i.refId());
    }

    /** How many days after the due date each customer usually pays (paid invoices of the last two years). */
    Map<UUID, Integer> paymentDelays(UUID org) {
        Map<UUID, Integer> out = new HashMap<>();
        jdbc.query("""
                SELECT partner_id, AVG(GREATEST(0, paid_on - due_date))::int AS delay FROM (
                  SELECT i.partner_id, i.due_date, MAX(p.payment_date) AS paid_on
                  FROM invoice i JOIN payment p ON p.invoice_id = i.id AND p.deleted_at IS NULL
                  WHERE i.organization_id = ? AND i.type = 'CUSTOMER' AND i.status = 'PAID' AND i.deleted_at IS NULL
                    AND i.due_date IS NOT NULL AND i.invoice_date >= CURRENT_DATE - 730
                  GROUP BY i.id, i.partner_id, i.due_date
                ) x GROUP BY partner_id
                """, rs -> { out.put(rs.getObject(1, UUID.class), rs.getInt(2)); }, org);
        return out;
    }

    private void undatedDeals(UUID org, CashPlanDtos.Plan plan, Settings s, LocalDate today, LocalDate end,
                              BigDecimal openWeight, List<Line> lines, List<String> notes) {
        List<UUID> ids = plan.gaps().stream().filter(g -> g.code().equals("DEALS_WITHOUT_DATE"))
                .flatMap(g -> g.items().stream()).map(CashPlanDtos.GapItem::id).filter(java.util.Objects::nonNull).toList();
        Map<UUID, BigDecimal> left = new HashMap<>();
        plan.gaps().stream().filter(g -> g.code().equals("DEALS_WITHOUT_DATE")).flatMap(g -> g.items().stream())
                .forEach(gi -> { if (gi.id() != null) left.put(gi.id(), gi.amount()); });
        int added = 0;
        for (UUID id : ids) {
            List<Object[]> rows = jdbc.query("""
                    SELECT d.stage, COALESCE(d.order_date, d.created_at::date), d.payment_terms, d.title, pa.name
                    FROM deal d LEFT JOIN partner pa ON pa.id = d.partner_id WHERE d.id = ? AND d.organization_id = ?
                    """, (rs, i) -> new Object[] {rs.getString(1), rs.getDate(2).toLocalDate(), rs.getString(3),
                    rs.getString(4), rs.getString(5)}, id, org);
            if (rows.isEmpty() || left.get(id) == null) continue;
            Object[] r = rows.get(0);
            LocalDate finish = ((LocalDate) r[1]).plusDays(s.projectDays());
            if (finish.isBefore(today)) finish = today;
            LocalDate pay = CashPlanService.payDate(finish, (String) r[2], CashPlanService.CUSTOMER_TERMS_DAYS);
            if (pay.isAfter(end)) continue;
            boolean open = "OPEN".equals(r[0]);
            BigDecimal amount = open ? left.get(id).multiply(openWeight).setScale(2, RoundingMode.HALF_UP) : left.get(id);
            String label = r[4] == null ? (String) r[3] : r[3] + " – " + r[4];
            lines.add(new Line(pay, ESTIMATED_IN, CashPlanDtos.PIPELINE, label, amount,
                    (open ? "OPEN_DEAL:" + s.openDealProbability().stripTrailingZeros().toPlainString() : "WON_DEAL") + ";PROJECT_DAYS:" + s.projectDays(),
                    "DEAL", id));
            added++;
        }
        if (added > 0) notes.add("DEALS_PROJECT_LENGTH:" + added);
    }

    /**
     * Corporate tax deadlines the calendar has no amount for. The year's IS is its result times the
     * rate (at least the minimum contribution on revenue); instalments are a quarter of the previous
     * year's IS, and the return pays the rest.
     */
    private void corporateTax(UUID org, CashPlanDtos.Plan plan, Settings s, LocalDate today, LocalDate end,
                              List<Line> lines, List<String> notes) {
        List<CashPlanDtos.GapItem> unknown = plan.gaps().stream().filter(g -> g.code().equals("TAX_AMOUNT_UNKNOWN"))
                .flatMap(g -> g.items().stream()).filter(g -> g.label() != null && g.label().startsWith("IS_")).toList();
        if (unknown.isEmpty()) return;
        int fyEndMonth = jdbc.query("""
                SELECT fiscal_year_end_month FROM tax_profile WHERE organization_id = ? AND partner_id IS NULL
                  AND deleted_at IS NULL AND is_active ORDER BY created_at LIMIT 1""", (rs, i) -> rs.getInt(1), org)
                .stream().findFirst().orElse(12);
        BigDecimal rate = s.isRate().divide(HUNDRED, 4, RoundingMode.HALF_UP);
        int estimated = 0;
        for (CashPlanDtos.GapItem g : unknown) {
            LocalDate due = g.date();
            if (due == null || due.isBefore(today) || due.isAfter(end)) continue;
            boolean instalment = g.label().startsWith("IS_INSTALLMENT");
            // The fiscal year the deadline belongs to: instalments pay during it, the return 3 months after its end.
            YearMonth fyEnd = instalment ? fiscalYearEnd(YearMonth.from(due), fyEndMonth) : YearMonth.from(due.minusMonths(3));
            YearMonth fyStart = fyEnd.minusMonths(11);
            BigDecimal amount;
            if (instalment) {
                amount = isOf(org, fyStart.minusYears(1), fyEnd.minusYears(1), today, rate).divide(BigDecimal.valueOf(4), 2, RoundingMode.HALF_UP);
            } else {
                BigDecimal year = isOf(org, fyStart, fyEnd, today, rate);
                BigDecimal paid = isOf(org, fyStart.minusYears(1), fyEnd.minusYears(1), today, rate);
                amount = year.subtract(paid).max(ZERO);
            }
            if (amount.signum() <= 0) continue;
            lines.add(new Line(due, ESTIMATED_OUT, CORPORATE_TAX, g.label().replace('_', ' '), amount,
                    instalment ? "IS_INSTALLMENT" : "IS_RETURN:" + s.isRate().stripTrailingZeros().toPlainString(), "TAX_DEADLINE", g.id()));
            estimated++;
        }
        if (estimated > 0) notes.add("CORPORATE_TAX_ESTIMATED:" + estimated);
    }

    private static YearMonth fiscalYearEnd(YearMonth in, int endMonth) {
        YearMonth e = YearMonth.of(in.getYear(), endMonth);
        return e.isBefore(in) ? e.plusYears(1) : e;
    }

    /** IS of a fiscal year: its result (annualised while it runs) times the rate, at least the minimum contribution. */
    BigDecimal isOf(UUID org, YearMonth from, YearMonth to, LocalDate today, BigDecimal rate) {
        LocalDate start = from.atDay(1);
        LocalDate stop = to.atEndOfMonth().isAfter(today) ? today : to.atEndOfMonth();
        if (!stop.isAfter(start)) return ZERO;
        BigDecimal revenue = sum("""
                SELECT COALESCE(SUM(CASE WHEN COALESCE(kind, 'INVOICE') = 'CREDIT_NOTE' THEN -subtotal ELSE subtotal END), 0)
                FROM invoice WHERE organization_id = ? AND type = 'CUSTOMER' AND deleted_at IS NULL
                  AND status NOT IN ('DRAFT') AND COALESCE(kind, 'INVOICE') <> 'ADVANCE' AND invoice_date BETWEEN ? AND ?""", org, start, stop);
        BigDecimal purchases = sum("""
                SELECT COALESCE(SUM(subtotal), 0) FROM invoice WHERE organization_id = ? AND type = 'VENDOR' AND deleted_at IS NULL
                  AND status NOT IN ('DRAFT', 'CREDITED') AND invoice_date BETWEEN ? AND ?""", org, start, stop);
        BigDecimal expenses = sum("""
                SELECT COALESCE(SUM(amount - COALESCE(vat_amount, 0)), 0) FROM expense WHERE organization_id = ? AND deleted_at IS NULL
                  AND expense_date BETWEEN ? AND ?""", org, start, stop);
        BigDecimal payroll = sum("""
                SELECT COALESCE(SUM(gross_salaries + COALESCE(employer_social, 0)), 0) FROM payroll_run WHERE organization_id = ?
                  AND deleted_at IS NULL AND period BETWEEN ? AND ?""", org, from.toString(), to.toString());
        if (revenue.signum() == 0 && purchases.signum() == 0 && expenses.signum() == 0 && payroll.signum() == 0) return ZERO;
        long days = Math.max(1, ChronoUnit.DAYS.between(start, stop) + 1);
        long yearDays = ChronoUnit.DAYS.between(start, to.atEndOfMonth()) + 1;
        BigDecimal scale = BigDecimal.valueOf(yearDays).divide(BigDecimal.valueOf(days), 6, RoundingMode.HALF_UP);
        BigDecimal result = revenue.subtract(purchases).subtract(expenses).subtract(payroll).multiply(scale);
        BigDecimal is = result.max(ZERO).multiply(rate);
        BigDecimal minimum = revenue.multiply(scale).multiply(MINIMUM_CONTRIBUTION);
        return is.max(minimum).setScale(2, RoundingMode.HALF_UP);
    }

    private BigDecimal sum(String sql, Object... args) {
        BigDecimal v = jdbc.queryForObject(sql, BigDecimal.class, args);
        return v == null ? ZERO : v;
    }
}
