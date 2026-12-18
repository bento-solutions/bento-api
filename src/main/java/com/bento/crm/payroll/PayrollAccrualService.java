package com.bento.crm.payroll;

import com.bento.crm.ledger.service.PayrollCutoffSource;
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
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The payroll's accrued expenses on a cut-off date, proposed to the cut-off assistant (nothing posts until the user
 * posts the cut-off; it is reversed the next day):
 * <ul>
 * <li>the paid leave each employee is owed: the days a leaver would be paid on that date, with the same art. 251
 * limit (the year and the two before it, {@link HrLeaveService#owed}), × a month's salary and accessories with the
 * seniority bonus ÷ 26 (art. 249-250, 238), as the leave paid to a leaver;</li>
 * <li>a year-end bonus (13th month), when the organization sets YEAR_END_BONUS_MONTHS: the months of base salary ×
 * the share of the year worked to the date, less what payslips of the year already paid under the TREIZIEME_MOIS
 * element (a 13th month typed as a one-off bonus is not seen, so the label says so); interns (INTERN) are left out;</li>
 * <li>each with its employer charges, at the employee's last validated payslip's ratio of employer charges to gross
 * (it carries the CNSS ceiling and the CIMR), else at the employer rates in force without the ceiling.</li>
 * </ul>
 * Credited to 4437 Charges du personnel à payer and 4447 Charges sociales à payer (PCGE, classe 4).
 */
@Service
@RequiredArgsConstructor
public class PayrollAccrualService implements PayrollCutoffSource {

    private static final BigDecimal ZERO = BigDecimal.ZERO.setScale(2);

    private final JdbcTemplate jdbc;
    private final PayrollParameterService parameters;
    private final PayrollCalcService calc;
    private final HrService hr;
    private final HrLeaveService leave;

    @Override
    public List<Accrual> accruals(UUID orgId, LocalDate date) {
        boolean payroll = Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM payroll_calc_run WHERE organization_id = ? AND deleted_at IS NULL)", Boolean.class, orgId));
        if (!payroll) return List.of();
        YearMonth month = YearMonth.from(date);
        PayrollParameters p = parameters.at(orgId, date);
        List<PayrollEngine.EmployeeInput> staff = hr.forPayroll(orgId, month, calc.employees(orgId, month)).stream()
                .filter(e -> !e.hireDate().isAfter(date) && (e.exitDate() == null || e.exitDate().isAfter(date))).toList();
        if (staff.isEmpty()) return List.of();
        Map<UUID, HrLeaveService.Owed> owed = leave.owedAt(orgId, date);
        BigDecimal perMonth = p.optional(PayrollParameters.LEAVE_PAY_DAYS_PER_MONTH);
        BigDecimal bonusMonths = p.optional(PayrollParameters.YEAR_END_BONUS_MONTHS);
        BigDecimal fallbackRate = employerRate(p);
        Map<UUID, BigDecimal> paidBonus = paidBonus(orgId, date);

        BigDecimal leavePay = ZERO, leaveCharges = ZERO, bonusPay = ZERO, bonusCharges = ZERO, leaveDays = BigDecimal.ZERO;
        BigDecimal beyond = BigDecimal.ZERO;
        int leaveCount = 0, bonusCount = 0, noRate = 0, limited = 0, interns = 0;
        for (PayrollEngine.EmployeeInput e : staff) {
            BigDecimal ratio = lastRatio(orgId, e.id(), date);
            if (ratio == null) ratio = fallbackRate;
            if (ratio == null) noRate++;
            HrLeaveService.Owed o = owed.get(e.id());
            BigDecimal days = o == null ? BigDecimal.ZERO : o.days();
            if (o != null && o.beyond().signum() > 0) {
                beyond = beyond.add(o.beyond());
                limited++;
            }
            if (days.signum() > 0 && perMonth != null && perMonth.signum() > 0) {
                BigDecimal amount = PayrollEngine.money(monthlyLeavePay(e, p, date).multiply(days).divide(perMonth, 10, RoundingMode.HALF_UP));
                leavePay = leavePay.add(amount);
                if (ratio != null) leaveCharges = leaveCharges.add(PayrollEngine.money(amount.multiply(ratio)));
                leaveDays = leaveDays.add(days);
                leaveCount++;
            }
            boolean intern = "INTERN".equals(e.contractType());
            if (intern && bonusMonths != null && bonusMonths.signum() > 0) interns++;
            if (!intern && bonusMonths != null && bonusMonths.signum() > 0) {
                LocalDate start = e.hireDate().isAfter(date.withDayOfYear(1)) ? e.hireDate() : date.withDayOfYear(1);
                BigDecimal share = BigDecimal.valueOf(ChronoUnit.DAYS.between(start, date) + 1)
                        .divide(BigDecimal.valueOf(date.lengthOfYear()), 10, RoundingMode.HALF_UP);
                BigDecimal earned = PayrollEngine.money(e.baseSalary().multiply(bonusMonths).multiply(share));
                BigDecimal due = earned.subtract(paidBonus.getOrDefault(e.id(), BigDecimal.ZERO)).max(BigDecimal.ZERO);
                if (due.signum() > 0) {
                    bonusPay = bonusPay.add(due);
                    if (ratio != null) bonusCharges = bonusCharges.add(PayrollEngine.money(due.multiply(ratio)));
                    bonusCount++;
                }
            }
        }
        String expense = debit(orgId, "BASE", "6171");
        String social = debit(orgId, "CNSS", "6174");
        String partial = noRate > 0 ? " – charges non estimées pour " + noRate + " salarié(s) [À VÉRIFIER]" : "";
        String cut = limited == 0 ? "" : " – " + beyond.setScale(2, RoundingMode.HALF_UP).toPlainString() + " j au-delà de l'année et des"
                + " deux précédentes non provisionnés (art. 251), " + limited + " salarié(s) : à revoir";
        List<Accrual> out = new ArrayList<>();
        if (leavePay.signum() > 0) {
            out.add(new Accrual("PAY", "PAYROLL:LEAVE", expense, "Congés payés acquis non pris au " + date + " ("
                    + leaveDays.setScale(2, RoundingMode.HALF_UP).toPlainString() + " j, " + leaveCount + " salarié(s))" + cut, leavePay));
            if (leaveCharges.signum() > 0) {
                out.add(new Accrual("SOC", "PAYROLL:LEAVE_CHARGES", social, "Charges sociales sur congés payés au " + date + partial,
                        leaveCharges));
            }
        }
        if (bonusPay.signum() > 0) {
            out.add(new Accrual("PAY", "PAYROLL:YEAR_END_BONUS", expense, "13e mois acquis non versé au " + date + " ("
                    + bonusCount + " salarié(s)" + (interns > 0 ? ", " + interns + " stagiaire(s) exclu(s)" : "")
                    + ") – déduit seulement ce qui a été payé avec l'élément « 13e mois », pas une prime ponctuelle", bonusPay));
            if (bonusCharges.signum() > 0) {
                out.add(new Accrual("SOC", "PAYROLL:YEAR_END_BONUS_CHARGES", social, "Charges sociales sur 13e mois au " + date + partial,
                        bonusCharges));
            }
        }
        return out;
    }

    /** A month's salary and accessories with the seniority bonus (art. 250), as the engine pays a leaver's leave. */
    private static BigDecimal monthlyLeavePay(PayrollEngine.EmployeeInput e, PayrollParameters p, LocalDate date) {
        BigDecimal base = PayrollEngine.money(e.baseSalary());
        BigDecimal monthly = base, seniorityBase = base;
        for (PayrollEngine.Allowance a : e.allowances() == null ? List.<PayrollEngine.Allowance>of() : e.allowances()) {
            if (a.amount() == null || a.amount().signum() <= 0) continue;
            if (a.inOvertimeBase()) monthly = monthly.add(PayrollEngine.money(a.amount()));
            if (a.inSeniorityBase()) seniorityBase = seniorityBase.add(PayrollEngine.money(a.amount()));
        }
        LocalDate since = e.seniorityDate() != null ? e.seniorityDate() : e.hireDate();
        int years = since.isAfter(date) ? 0 : (int) ChronoUnit.YEARS.between(since, date);
        BigDecimal rate = BigDecimal.ZERO;
        for (PayrollParameters.Step s : p.scale(PayrollParameters.SENIORITY_SCALE)) {
            if (s.lower() != null && s.rate() != null && BigDecimal.valueOf(years).compareTo(s.lower()) >= 0) rate = s.rate();
        }
        return monthly.add(seniorityBase.multiply(rate));
    }

    /** The employer rates in force without the CNSS ceiling, or null when one is not confirmed. */
    private static BigDecimal employerRate(PayrollParameters p) {
        BigDecimal sum = BigDecimal.ZERO;
        for (String code : List.of(PayrollParameters.CNSS_PS_EMPLOYER, PayrollParameters.AMO_EMPLOYER,
                PayrollParameters.AMO_SOLIDARITY_EMPLOYER, PayrollParameters.FAMILY_ALLOWANCE_EMPLOYER,
                PayrollParameters.TRAINING_TAX_EMPLOYER)) {
            BigDecimal v = p.optional(code);
            if (v == null) return null;
            sum = sum.add(v);
        }
        return sum;
    }

    /** Employer charges ÷ gross on the employee's last validated payslip up to the date, or null. */
    private BigDecimal lastRatio(UUID orgId, UUID employeeId, LocalDate date) {
        List<BigDecimal> r = jdbc.queryForList("""
                SELECT s.employer_total / NULLIF(s.gross + s.non_taxable, 0) FROM payslip s
                JOIN payroll_calc_run r ON r.id = s.calc_run_id
                WHERE s.organization_id = ? AND s.employee_id = ? AND r.status = 'VALIDATED' AND r.deleted_at IS NULL AND r.period <= ?
                ORDER BY r.period DESC LIMIT 1
                """, BigDecimal.class, orgId, employeeId, YearMonth.from(date).toString());
        return r.isEmpty() || r.get(0) == null ? null : r.get(0).setScale(6, RoundingMode.HALF_UP);
    }

    /** What validated payslips of the date's year already paid as a 13th month, by employee. */
    private Map<UUID, BigDecimal> paidBonus(UUID orgId, LocalDate date) {
        Map<UUID, BigDecimal> out = new HashMap<>();
        jdbc.query("""
                SELECT s.employee_id, sum(l.amount) FROM payslip_line l JOIN payslip s ON s.id = l.payslip_id
                JOIN payroll_calc_run r ON r.id = s.calc_run_id
                WHERE s.organization_id = ? AND r.status = 'VALIDATED' AND r.deleted_at IS NULL AND l.code = ?
                    AND r.period >= ? AND r.period <= ?
                GROUP BY s.employee_id
                """, rs -> {
            out.put(rs.getObject(1, UUID.class), rs.getBigDecimal(2));
        }, orgId, PayrollElementService.YEAR_END_BONUS, date.getYear() + "-01", YearMonth.from(date).toString());
        return out;
    }

    /** The expense account the organization's payroll entry debits for a line, else the default. */
    private String debit(UUID orgId, String code, String fallback) {
        List<String> own = jdbc.queryForList("""
                SELECT debit_account FROM payroll_account_mapping WHERE organization_id = ? AND element_code = ? AND debit_account IS NOT NULL
                """, String.class, orgId, code);
        return own.isEmpty() || own.get(0).isBlank() ? fallback : own.get(0).trim();
    }
}
