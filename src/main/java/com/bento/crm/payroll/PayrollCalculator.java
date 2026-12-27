package com.bento.crm.payroll;

import com.bento.crm.common.context.TenantContext;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Computes a month's payroll from the employees with the rates of {@link PayrollRules}: per employee,
 * the gross for the days employed that month, employee CNSS and AMO, IR, net pay and the employer
 * contributions. Nothing is saved: the totals fill a payroll run, and the cash plan uses them for the
 * months without a run. Bonuses, overtime, seniority bonus, CIMR and benefits in kind are not included.
 */
@Service
@RequiredArgsConstructor
public class PayrollCalculator {

    private static final BigDecimal ZERO = BigDecimal.ZERO.setScale(2);
    private static final BigDecimal TWELVE = new BigDecimal("12");
    private static final BigDecimal HUNDRED = new BigDecimal("100");
    /** Contracts that may be exempt (insertion contract, internship): computed like the others, flagged. */
    private static final Set<String> MAYBE_EXEMPT = Set.of("ANAPEC", "INTERN");

    private final JdbcTemplate jdbc;
    private final FamilyService families;

    /** What the calculator needs of an employee. */
    public record Staff(UUID id, String name, String contractType, LocalDate hired, LocalDate left, BigDecimal monthlyGross,
                        int dependents, UUID costCenterId) {}

    public List<Staff> staff(UUID orgId) {
        return staff(orgId, YearMonth.now());
    }

    /** With the dependants of that month where the family is recorded, the typed number otherwise. */
    private List<Staff> staff(UUID orgId, YearMonth month) {
        Map<UUID, FamilyRules.Situation> family = families.situations(orgId, null, month, month.atEndOfMonth());
        return jdbc.query("""
                SELECT id, first_name, last_name, contract_type, hire_date, exit_date, monthly_gross, dependents, cost_center_id
                FROM employee WHERE organization_id = ? AND deleted_at IS NULL AND monthly_gross > 0 ORDER BY last_name, first_name
                """, (rs, i) -> new Staff(rs.getObject("id", UUID.class), rs.getString("first_name") + " " + rs.getString("last_name"),
                rs.getString("contract_type"), rs.getObject("hire_date", LocalDate.class), rs.getObject("exit_date", LocalDate.class),
                rs.getBigDecimal("monthly_gross"), dependents(family.get(rs.getObject("id", UUID.class)), rs.getInt("dependents")), rs.getObject("cost_center_id", UUID.class)), orgId);
    }

    private static int dependents(FamilyRules.Situation s, int typed) {
        return s == null || s.dependents() == null ? typed : s.dependents();
    }

    /** GET /payroll-runs/compute?period=YYYY-MM for the current organization. */
    public PayrollDtos.Computation compute(String period) {
        YearMonth month;
        try {
            month = YearMonth.parse(period == null ? "" : period.trim());
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("The period must be YYYY-MM");
        }
        return compute(staff(TenantContext.getCurrentOrganizationId(), month), month);
    }

    public static PayrollDtos.Computation compute(List<Staff> staff, YearMonth month) {
        List<PayrollDtos.Payslip> lines = new ArrayList<>();
        for (Staff s : staff) {
            PayrollDtos.Payslip p = payslip(s, month);
            if (p != null) lines.add(p);
        }
        BigDecimal gross = sum(lines, PayrollDtos.Payslip::gross);
        BigDecimal employeeSocial = sum(lines, p -> p.cnssEmployee().add(p.amoEmployee()));
        BigDecimal ir = sum(lines, PayrollDtos.Payslip::incomeTax);
        BigDecimal net = sum(lines, PayrollDtos.Payslip::netPay);
        BigDecimal employer = sum(lines, PayrollDtos.Payslip::employerSocial);
        return new PayrollDtos.Computation(month.toString(), PayrollRules.YEAR, lines, gross, employeeSocial, ir, net, employer,
                allocations(lines));
    }

    /** One employee's month; null when not employed that month. */
    static PayrollDtos.Payslip payslip(Staff s, YearMonth month) {
        LocalDate from = s.hired().isAfter(month.atDay(1)) ? s.hired() : month.atDay(1);
        LocalDate to = s.left() != null && s.left().isBefore(month.atEndOfMonth()) ? s.left() : month.atEndOfMonth();
        if (from.isAfter(to) || s.monthlyGross() == null || s.monthlyGross().signum() <= 0) return null;
        int days = (int) ChronoUnit.DAYS.between(from, to) + 1;
        int monthDays = month.lengthOfMonth();
        BigDecimal gross = days == monthDays ? money(s.monthlyGross())
                : money(s.monthlyGross().multiply(BigDecimal.valueOf(days)).divide(BigDecimal.valueOf(monthDays), 10, RoundingMode.HALF_UP));

        BigDecimal capped = gross.min(PayrollRules.CNSS_CEILING);
        BigDecimal cnss = money(capped.multiply(PayrollRules.CNSS_EMPLOYEE));
        BigDecimal amo = money(gross.multiply(PayrollRules.AMO_EMPLOYEE));

        BigDecimal yearly = gross.multiply(TWELVE);
        BigDecimal rate = yearly.compareTo(PayrollRules.EXPENSES_THRESHOLD_YEAR) <= 0 ? PayrollRules.EXPENSES_HIGH_RATE
                : PayrollRules.EXPENSES_LOW_RATE;
        BigDecimal expenses = money(gross.multiply(rate)
                .min(PayrollRules.EXPENSES_CAP_YEAR.divide(TWELVE, 10, RoundingMode.HALF_UP)));
        BigDecimal taxable = gross.subtract(cnss).subtract(amo).subtract(expenses).max(ZERO);

        BigDecimal irBefore = money(yearlyIr(taxable.multiply(TWELVE)).divide(TWELVE, 10, RoundingMode.HALF_UP));
        int dependents = Math.max(0, Math.min(s.dependents(), PayrollRules.MAX_DEPENDENTS));
        BigDecimal family = money(PayrollRules.FAMILY_REDUCTION_YEAR.multiply(BigDecimal.valueOf(dependents))
                .divide(TWELVE, 10, RoundingMode.HALF_UP)).min(irBefore);
        BigDecimal ir = irBefore.subtract(family);
        BigDecimal net = gross.subtract(cnss).subtract(amo).subtract(ir);

        BigDecimal cnssEmployer = money(capped.multiply(PayrollRules.CNSS_EMPLOYER));
        BigDecimal allowances = money(gross.multiply(PayrollRules.FAMILY_ALLOWANCES));
        BigDecimal training = money(gross.multiply(PayrollRules.TRAINING_TAX));
        BigDecimal amoEmployer = money(gross.multiply(PayrollRules.AMO_EMPLOYER));
        BigDecimal employer = cnssEmployer.add(allowances).add(training).add(amoEmployer);

        String note = s.contractType() != null && MAYBE_EXEMPT.contains(s.contractType()) ? "CHECK_EXEMPTION" : null;
        return new PayrollDtos.Payslip(s.id(), s.name(), s.contractType(), dependents, days, monthDays, gross, cnss, amo,
                expenses, taxable, irBefore, family, ir, net, cnssEmployer, allowances, training, amoEmployer, employer,
                s.costCenterId(), note);
    }

    /** The yearly IR on a yearly net taxable salary, before the family reduction. */
    static BigDecimal yearlyIr(BigDecimal base) {
        for (PayrollRules.Bracket b : PayrollRules.IR_SCALE) {
            if (b.upTo() == null || base.compareTo(b.upTo()) <= 0) {
                return base.multiply(b.rate()).subtract(b.deduction()).max(BigDecimal.ZERO);
            }
        }
        throw new IllegalStateException("The IR scale has no last bracket");
    }

    /** Each cost center's share of the gross and employer contributions, rounded down so they never pass 100 %. */
    private static List<PayrollDtos.Allocation> allocations(List<PayrollDtos.Payslip> lines) {
        BigDecimal total = sum(lines, p -> p.gross().add(p.employerSocial()));
        if (total.signum() <= 0) return List.of();
        Map<UUID, BigDecimal> byCenter = new LinkedHashMap<>();
        for (PayrollDtos.Payslip p : lines) {
            if (p.costCenterId() != null) byCenter.merge(p.costCenterId(), p.gross().add(p.employerSocial()), BigDecimal::add);
        }
        List<PayrollDtos.Allocation> out = new ArrayList<>();
        byCenter.forEach((cc, amount) -> {
            BigDecimal pct = amount.multiply(HUNDRED).divide(total, 2, RoundingMode.DOWN);
            if (pct.signum() > 0) out.add(new PayrollDtos.Allocation(cc, pct));
        });
        return out;
    }

    private static BigDecimal sum(List<PayrollDtos.Payslip> lines, java.util.function.Function<PayrollDtos.Payslip, BigDecimal> f) {
        return lines.stream().map(f).reduce(ZERO, BigDecimal::add);
    }

    private static BigDecimal money(BigDecimal v) {
        return v.setScale(2, RoundingMode.HALF_UP);
    }
}
