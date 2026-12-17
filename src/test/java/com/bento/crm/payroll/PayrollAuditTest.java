package com.bento.crm.payroll;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.bento.crm.payroll.EngineFixtures.item;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The payroll audit (step 8), each figure worked out by hand below. Rates are the candidate figures of EngineFixtures
 * (seniority 10 % at 5 years; overtime +25/+50/+100 %; 191 legal hours), not confirmed rates.
 */
class PayrollAuditTest {

    private static final YearMonth DEC = YearMonth.of(2026, 12);

    private static PayrollParameters params() {
        Map<String, BigDecimal> v = EngineFixtures.candidateValues();
        v.put(PayrollParameters.LEAVE_PAY_DAYS_PER_MONTH, new BigDecimal("26"));
        v.put(PayrollParameters.LOAN_REPAYMENT_MAX_RATE, new BigDecimal("0.10"));
        return new PayrollParameters(LocalDate.of(2026, 12, 31), v, EngineFixtures.candidateScales());
    }

    private static PayrollEngine.EmployeeInput employee(String base, String hired, LocalDate left, PayrollEngine.Allowance... allowances) {
        return new PayrollEngine.EmployeeInput(UUID.randomUUID(), "Audit", "BK1", "1", "Agent", "SINGLE", 0,
                LocalDate.parse(hired), left, null, "CDI", null, new BigDecimal(base), new ArrayList<>(List.of(allowances)));
    }

    private static PayrollEngine.Result calc(PayrollEngine.EmployeeInput e, List<PayrollEngine.Item> items, List<PayrollEngine.Element> els) {
        PayrollParameters p = params();
        PayrollEngine.Result r = PayrollEngine.calculate(e, items, els, p, DEC);
        p.check();
        return r;
    }

    private static BigDecimal line(PayrollEngine.Result r, String code) {
        return r.lines().stream().filter(l -> l.code().equals(code)).map(PayrollEngine.Line::amount)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private static BigDecimal overtime(PayrollEngine.Result r) {
        return line(r, "OVERTIME_25").add(line(r, "OVERTIME_50")).add(line(r, "OVERTIME_100"));
    }

    private static final List<PayrollEngine.Item> HOURS = List.of(item("OVERTIME_25", "10", null), item("OVERTIME_50", "4", null),
            item("OVERTIME_100", "2", null));

    private static PayrollEngine.Element gross(String code, String amount, boolean seniority, boolean overtime, boolean variable) {
        return new PayrollEngine.Element(code, code, PayrollEngine.G_GROSS, true, true, null, null, null, null, null,
                new BigDecimal(amount), true, seniority, overtime, variable, false);
    }

    // ── 1-2. Seniority base (art. 353) and overtime base (art. 202) ──

    /**
     * The audit's case: base 8 000, a regular taxable bonus of 1 000, 5 years (10 %), 10 h +25 %, 4 h +50 %, 2 h +100 %.
     * Hourly = (8 000 + 1 000) / 191 = 47.12; overtime = 10 × 47.12 × 1.25 + 4 × 47.12 × 1.5 + 2 × 47.12 × 2
     * = 589.00 + 282.72 + 188.48 = 1 060.20. Seniority = (8 000 + 1 060.20 + 1 000) × 10 % = 1 006.02.
     * Before the fix: hourly 8 000 / 191 = 41.88, overtime 942.30, seniority 8 000 × 10 % = 800.00.
     */
    @Test
    void regularBonusCountsInBothBasesAndOvertimeInSeniority() {
        PayrollEngine.Result r = calc(employee("8000", "2021-06-01", null,
                new PayrollEngine.Allowance("Prime de rendement", new BigDecimal("1000"), true, true)), HOURS, List.of());
        assertThat(overtime(r)).isEqualByComparingTo("1060.20");
        assertThat(line(r, "OVERTIME_25")).isEqualByComparingTo("589.00");
        assertThat(line(r, "OVERTIME_50")).isEqualByComparingTo("282.72");
        assertThat(line(r, "OVERTIME_100")).isEqualByComparingTo("188.48");
        assertThat(line(r, "SENIORITY")).isEqualByComparingTo("1006.02");
        assertThat(r.seniorityBase()).isEqualByComparingTo("10060.20");
        // Gross = 8 000 + 1 006.02 + 1 060.20 + 1 000 = 11 066.22; the seniority line still comes right after the base.
        assertThat(r.gross()).isEqualByComparingTo("11066.22");
        assertThat(r.lines().get(1).code()).isEqualTo("SENIORITY");
    }

    /** The same bonus as a pay element with both flags gives the same figures. */
    @Test
    void elementFlagsWorkLikeAllowanceFlags() {
        PayrollEngine.Result r = calc(employee("8000", "2021-06-01", null), HOURS, List.of(gross("PRIME", "1000", true, true, false)));
        assertThat(overtime(r)).isEqualByComparingTo("1060.20");
        assertThat(line(r, "SENIORITY")).isEqualByComparingTo("1006.02");
    }

    /**
     * Left out of both (an expense refund, a gratification): overtime on 8 000 only = 942.30; seniority
     * (8 000 + 942.30) × 10 % = 894.23. The one-off bonus is paid but counts in neither base.
     */
    @Test
    void excludedItemsStayOutOfBothBases() {
        List<PayrollEngine.Item> items = new ArrayList<>(HOURS);
        items.add(item("BONUS_TAXABLE", null, "1500"));
        PayrollEngine.Result r = calc(employee("8000", "2021-06-01", null,
                        new PayrollEngine.Allowance("Indemnité de transport", new BigDecimal("400"), false, false)), items,
                List.of(gross("TREIZIEME_MOIS", "8000", false, false, false)));
        assertThat(overtime(r)).isEqualByComparingTo("942.30");
        assertThat(line(r, "SENIORITY")).isEqualByComparingTo("894.23");
    }

    /** A responsibility allowance (CAISSE): in the overtime base, not the seniority one. Hourly (8 000 + 191) / 191 = 42.88. */
    @Test
    void cashAllowanceCountsForOvertimeOnly() {
        PayrollEngine.Result r = calc(employee("8000", "2021-06-01", null), List.of(item("OVERTIME_25", "10", null)),
                List.of(gross("CAISSE", "191", false, true, false)));
        // 10 × 42.88 × 1.25 = 536.00; seniority (8 000 + 536.00) × 10 % = 853.60.
        assertThat(overtime(r)).isEqualByComparingTo("536.00");
        assertThat(line(r, "SENIORITY")).isEqualByComparingTo("853.60");
    }

    /** Commission pay (art. 354): the average of the three previous months' bases, 9 500 → 950.00, instead of this month's. */
    @Test
    void variablePayUsesThePreviousMonthsAverage() {
        PayrollEngine.Result r = calc(employee("6000", "2021-06-01", null),
                List.of(new PayrollEngine.Item(PayrollEngine.SENIORITY_AVERAGE, null, null, new BigDecimal("9500"))),
                List.of(gross("COMMISSION", "5000", true, true, true)));
        assertThat(line(r, "SENIORITY")).isEqualByComparingTo("950.00");
        assertThat(r.warnings()).contains("SENIORITY_AVERAGE");
        // Without history: this month's base (6 000 + 5 000) × 10 % = 1 100.00, flagged.
        PayrollEngine.Result first = calc(employee("6000", "2021-06-01", null), List.of(),
                List.of(gross("COMMISSION", "5000", true, true, true)));
        assertThat(line(first, "SENIORITY")).isEqualByComparingTo("1100.00");
        assertThat(first.warnings()).contains("SENIORITY_NO_HISTORY");
    }

    // ── 3. Leave paid to a leaver (art. 249-252) ──

    /**
     * 18 days owed, base 8 000 with a 1 000 allowance (both bases), 10 % seniority: a month's pay = 8 000 + 1 000 +
     * 10 % × 9 000 = 9 900; per day 9 900 / 26 = 380.77; 18 days = 6 853.86, taxable and subject to CNSS.
     */
    @Test
    void leaverIsPaidTheLeaveOwed() {
        PayrollEngine.Result without = calc(employee("8000", "2021-06-01", LocalDate.of(2026, 12, 31),
                new PayrollEngine.Allowance("Prime", new BigDecimal("1000"), true, true)), List.of(), List.of());
        PayrollEngine.Result r = calc(employee("8000", "2021-06-01", LocalDate.of(2026, 12, 31),
                        new PayrollEngine.Allowance("Prime", new BigDecimal("1000"), true, true)),
                List.of(item(PayrollEngine.LEAVE_PAYOUT_DAYS, "18", null)), List.of());
        assertThat(line(r, "LEAVE_PAYOUT")).isEqualByComparingTo("6853.86");
        assertThat(r.gross().subtract(without.gross())).isEqualByComparingTo("6853.86");
        assertThat(r.leavePayoutDays()).isEqualByComparingTo("18");
        assertThat(r.warnings()).contains("LEAVE_PAYOUT");
        // Not part of the seniority base.
        assertThat(line(r, "SENIORITY")).isEqualByComparingTo(line(without, "SENIORITY"));
    }

    @Test
    void startedMonthEndsTheAccrualPeriod() {
        LocalDate from = LocalDate.of(2026, 1, 1);
        assertThat(LeaveRules.startedPeriodEnd(from, LocalDate.of(2026, 3, 10))).isEqualTo(LocalDate.of(2026, 3, 31));
        assertThat(LeaveRules.startedPeriodEnd(from, LocalDate.of(2026, 3, 31))).isEqualTo(LocalDate.of(2026, 3, 31));
        assertThat(LeaveRules.startedPeriodEnd(LocalDate.of(2026, 1, 15), LocalDate.of(2026, 2, 15)))
                .isEqualTo(LocalDate.of(2026, 3, 14));
    }

    // ── 4. Loans (art. 386) ──

    private static PayrollEngine.Element loan(String amount) {
        return new PayrollEngine.Element("PRET", "Remboursement de prêt", PayrollEngine.G_DEDUCT_FROM_NET, false, false, null, null,
                null, null, null, new BigDecimal(amount), false, false, false, false, true);
    }

    /**
     * Base 8 000, single, hired 2026 (no seniority). Salary due = gross − CNSS − AMO − IR = 8 000 − 268.80 − 180.80 − IR;
     * a tenth of it is the most a month may take back.
     */
    @Test
    void loanRepaymentIsCappedAtATenthOfTheSalaryDue() {
        PayrollEngine.Result base = calc(employee("8000", "2026-01-05", null), List.of(), List.of());
        BigDecimal due = base.gross().add(base.nonTaxable()).subtract(base.cnssEmployee()).subtract(base.amoEmployee())
                .subtract(base.cimrEmployee()).subtract(base.ir());
        BigDecimal max = PayrollEngine.money(due.multiply(new BigDecimal("0.10")));
        PayrollEngine.Result ok = calc(employee("8000", "2026-01-05", null), List.of(), List.of(loan(max.toPlainString())));
        assertThat(ok.netPay()).isEqualByComparingTo(base.netPay().subtract(max));
        assertThatThrownBy(() -> calc(employee("8000", "2026-01-05", null), List.of(),
                List.of(loan(max.add(new BigDecimal("0.01")).toPlainString()))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("art. 386").hasMessageContaining(max.toPlainString());
    }

    /** A salary advance is not a loan (art. 386): it is not capped. */
    @Test
    void salaryAdvanceIsNotALoan() {
        PayrollEngine.Result r = calc(employee("8000", "2026-01-05", null), List.of(item("ADVANCE", null, "3000")), List.of());
        assertThat(r.advances()).isEqualByComparingTo("3000");
    }
}
