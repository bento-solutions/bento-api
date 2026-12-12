package com.bento.crm.payroll;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * Calculates one employee's month from the parameters in force (no database). Every step adds a line,
 * in this order: base earned (prorated by calendar days, less unpaid leave) → seniority bonus → overtime
 * → allowances and bonuses → gross → CNSS (ceiling) → AMO → professional expenses → net taxable → IR from
 * the yearly scale less the family deduction → net pay (+ non-taxable, − advances) → employer CNSS, AMO,
 * family allowance and training tax.
 * <p>
 * Rounding: every amount is rounded to the centime, half up, where it appears, and the next steps use the
 * rounded figure, so each line can be checked by hand. A parameter not confirmed yet is recorded as missing
 * by {@link PayrollParameters}; the caller refuses the calculation with {@link PayrollParameters#check()}.
 */
public final class PayrollEngine {

    private PayrollEngine() {}

    public static final String GAIN = "GAIN";
    public static final String DEDUCTION = "DEDUCTION";
    public static final String EMPLOYER = "EMPLOYER";
    public static final String INFO = "INFO";

    public static final Set<String> ITEM_KINDS = Set.of("BONUS_TAXABLE", "BONUS_NON_TAXABLE", "OVERTIME_25", "OVERTIME_50",
            "OVERTIME_100", "UNPAID_LEAVE_DAYS", "ADVANCE");
    /** Contracts that may be exempt (insertion contract, internship): calculated like the others, with a warning. */
    private static final Set<String> MAYBE_EXEMPT = Set.of("ANAPEC", "INTERN");
    private static final BigDecimal ZERO = BigDecimal.ZERO.setScale(2);
    private static final BigDecimal TWELVE = new BigDecimal("12");

    /** A recurring monthly allowance. */
    public record Allowance(String label, BigDecimal amount, boolean taxable, boolean cnssSubject) {}

    /** A one-off input of the month: quantity for overtime hours and unpaid leave days, amount for the others. */
    public record Item(String kind, String label, BigDecimal quantity, BigDecimal amount) {}

    /** The employee as the calculation needs them; baseSalary is the full monthly base. */
    public record EmployeeInput(UUID id, String name, String cin, String cnssNumber, String jobTitle, String maritalStatus,
                                int dependents, LocalDate hireDate, LocalDate exitDate, LocalDate seniorityDate,
                                String contractType, UUID costCenterId, BigDecimal baseSalary, List<Allowance> allowances) {}

    /** One step of the payslip. base, rate and quantity are null when they do not apply. */
    public record Line(int position, String code, String label, String section, BigDecimal base, BigDecimal rate,
                       BigDecimal quantity, BigDecimal amount, String parameterCode) {}

    /**
     * The month calculated. gross: taxable gross; grossCnss: what the CNSS, AMO, family allowance and training
     * tax are assessed on; nonTaxable: allowances and bonuses free of IR, added to the net.
     */
    public record Result(EmployeeInput employee, int daysWorked, int daysInMonth, int seniorityYears, BigDecimal seniorityRate,
                         BigDecimal gross, BigDecimal grossCnss, BigDecimal cnssEmployee, BigDecimal amoEmployee,
                         BigDecimal proExpenses, BigDecimal netTaxable, BigDecimal irBeforeFamily, BigDecimal familyDeduction,
                         BigDecimal ir, BigDecimal nonTaxable, BigDecimal advances, BigDecimal netPay, BigDecimal cnssEmployer,
                         BigDecimal amoEmployer, BigDecimal familyAllowance, BigDecimal trainingTax, BigDecimal employerTotal,
                         List<Line> lines, List<String> warnings) {

        /** What the employer books as salary (6171): taxable gross plus the non-taxable allowances. */
        public BigDecimal totalPay() {
            return gross.add(nonTaxable);
        }
    }

    /** Collects the lines in order. */
    private static final class Lines {
        final List<Line> out = new ArrayList<>();

        BigDecimal add(String code, String label, String section, BigDecimal base, BigDecimal rate, BigDecimal qty,
                       BigDecimal amount, String param) {
            out.add(new Line(out.size() + 1, code, label, section, base, rate, qty, amount, param));
            return amount;
        }
    }

    /** The employee's month, or null when they were not employed any day of it. */
    public static Result calculate(EmployeeInput e, List<Item> items, PayrollParameters p, YearMonth month) {
        LocalDate first = month.atDay(1);
        LocalDate last = month.atEndOfMonth();
        LocalDate from = e.hireDate().isAfter(first) ? e.hireDate() : first;
        LocalDate to = e.exitDate() != null && e.exitDate().isBefore(last) ? e.exitDate() : last;
        if (from.isAfter(to)) return null;
        if (e.baseSalary() == null || e.baseSalary().signum() < 0) {
            throw new IllegalArgumentException(e.name() + ": the base salary is missing");
        }
        items = items == null ? List.of() : items;
        int days = (int) ChronoUnit.DAYS.between(from, to) + 1;
        int monthDays = month.lengthOfMonth();
        boolean fullMonth = days == monthDays;
        BigDecimal daysQ = BigDecimal.valueOf(days);
        Lines l = new Lines();
        List<String> warnings = new ArrayList<>();

        // 1. Base earned: prorated by calendar days, less unpaid leave (the base for one calendar day each).
        BigDecimal base = money(e.baseSalary());
        BigDecimal prorated = fullMonth ? base : money(base.multiply(daysQ).divide(BigDecimal.valueOf(monthDays), 10, RoundingMode.HALF_UP));
        l.add("BASE", "Salaire de base", GAIN, base, null, daysQ, prorated, null);
        BigDecimal leaveDays = sumQuantity(items, "UNPAID_LEAVE_DAYS");
        BigDecimal leave = ZERO;
        if (leaveDays.signum() > 0) {
            if (leaveDays.compareTo(daysQ) > 0) {
                throw new IllegalArgumentException(e.name() + ": more unpaid leave days than days employed");
            }
            BigDecimal daily = money(base.divide(BigDecimal.valueOf(monthDays), 10, RoundingMode.HALF_UP));
            leave = money(daily.multiply(leaveDays)).min(prorated);
            l.add("UNPAID_LEAVE", "Absences non rémunérées", GAIN, daily, null, leaveDays, leave.negate(), null);
        }
        BigDecimal baseEarned = prorated.subtract(leave);

        // 2. Seniority bonus on the base earned, by completed years at the month's last day.
        LocalDate since = e.seniorityDate() != null ? e.seniorityDate() : e.hireDate();
        int years = since.isAfter(last) ? 0 : (int) ChronoUnit.YEARS.between(since, last);
        BigDecimal seniorityRate = BigDecimal.ZERO;
        for (PayrollParameters.Step s : p.scale(PayrollParameters.SENIORITY_SCALE)) {
            if (BigDecimal.valueOf(years).compareTo(s.lower()) >= 0) seniorityRate = s.rate();
        }
        BigDecimal seniority = money(baseEarned.multiply(seniorityRate));
        if (seniority.signum() != 0) {
            l.add("SENIORITY", "Prime d'ancienneté (" + years + " ans)", GAIN, baseEarned, seniorityRate,
                    BigDecimal.valueOf(years), seniority, PayrollParameters.SENIORITY_SCALE);
        }

        // 3. Overtime: hours × hourly rate (full base ÷ legal hours) × (1 + majoration).
        BigDecimal overtime = ZERO;
        boolean anyOvertime = items.stream().anyMatch(i -> i.kind().startsWith("OVERTIME_"));
        if (anyOvertime) {
            BigDecimal hours = p.get(PayrollParameters.LEGAL_HOURS_MONTH);
            List<PayrollParameters.Step> majorations = p.scale(PayrollParameters.OVERTIME_SCALE);
            BigDecimal hourly = hours.signum() > 0 ? money(base.divide(hours, 10, RoundingMode.HALF_UP)) : ZERO;
            for (String kind : List.of("OVERTIME_25", "OVERTIME_50", "OVERTIME_100")) {
                BigDecimal q = sumQuantity(items, kind);
                if (q.signum() <= 0) continue;
                BigDecimal key = new BigDecimal(kind.substring("OVERTIME_".length()));
                BigDecimal maj = majorations.stream().filter(s -> s.lower() != null && s.lower().compareTo(key) == 0)
                        .map(PayrollParameters.Step::rate).findFirst().orElse(BigDecimal.ZERO);
                BigDecimal factor = BigDecimal.ONE.add(maj);
                BigDecimal amount = money(hourly.multiply(factor).multiply(q));
                overtime = overtime.add(amount);
                l.add(kind, "Heures supplémentaires +" + key.toPlainString() + " %", GAIN, hourly, factor, q, amount,
                        PayrollParameters.OVERTIME_SCALE);
            }
        }

        // 4. Allowances (recurring, prorated like the base) and the month's bonuses.
        BigDecimal taxableExtra = ZERO;
        BigDecimal nonTaxable = ZERO;
        BigDecimal cnssAdjust = ZERO; // taxable not subject to CNSS (−), non-taxable subject to CNSS (+)
        for (Allowance a : e.allowances() == null ? List.<Allowance>of() : e.allowances()) {
            if (a.amount() == null || a.amount().signum() <= 0) continue;
            BigDecimal amount = fullMonth ? money(a.amount())
                    : money(a.amount().multiply(daysQ).divide(BigDecimal.valueOf(monthDays), 10, RoundingMode.HALF_UP));
            l.add(a.taxable() ? "ALLOWANCE_TAXABLE" : "ALLOWANCE_NON_TAXABLE",
                    a.label() + (a.taxable() ? "" : " (non imposable)"), GAIN, money(a.amount()), null, daysQ, amount, null);
            if (a.taxable()) {
                taxableExtra = taxableExtra.add(amount);
                if (!a.cnssSubject()) cnssAdjust = cnssAdjust.subtract(amount);
            } else {
                nonTaxable = nonTaxable.add(amount);
                if (a.cnssSubject()) cnssAdjust = cnssAdjust.add(amount);
            }
        }
        for (Item i : items) {
            if (!i.kind().startsWith("BONUS_")) continue;
            BigDecimal amount = money(i.amount());
            if (amount.signum() <= 0) continue;
            boolean taxable = i.kind().equals("BONUS_TAXABLE");
            String label = i.label() == null || i.label().isBlank() ? "Prime" : i.label().trim();
            l.add(i.kind(), label + (taxable ? "" : " (non imposable)"), GAIN, null, null, null, amount, null);
            if (taxable) taxableExtra = taxableExtra.add(amount);
            else nonTaxable = nonTaxable.add(amount);
        }

        // 5. Gross.
        BigDecimal gross = baseEarned.add(seniority).add(overtime).add(taxableExtra);
        BigDecimal grossCnss = gross.add(cnssAdjust).max(ZERO);
        l.add("GROSS", "Salaire brut imposable", INFO, null, null, null, gross, null);
        if (grossCnss.compareTo(gross) != 0) l.add("GROSS_CNSS", "Salaire brut soumis à la CNSS", INFO, null, null, null, grossCnss, null);

        // 6. Employee CNSS (ceiling) and AMO (no ceiling).
        BigDecimal ceiling = p.get(PayrollParameters.CNSS_PS_CEILING_MONTH);
        BigDecimal capped = grossCnss.min(ceiling);
        BigDecimal cnssRate = p.get(PayrollParameters.CNSS_PS_EMPLOYEE);
        BigDecimal cnss = l.add("CNSS_EMPLOYEE", "Cotisation CNSS (prestations sociales)", DEDUCTION, capped, cnssRate, null,
                money(capped.multiply(cnssRate)), PayrollParameters.CNSS_PS_EMPLOYEE);
        BigDecimal amoRate = p.get(PayrollParameters.AMO_EMPLOYEE);
        BigDecimal amo = l.add("AMO_EMPLOYEE", "Cotisation AMO", DEDUCTION, grossCnss, amoRate, null,
                money(grossCnss.multiply(amoRate)), PayrollParameters.AMO_EMPLOYEE);

        // 7. Professional expenses: 35 % or 25 % of the taxable gross by the yearly threshold, capped.
        BigDecimal threshold = p.get(PayrollParameters.PRO_EXPENSES_THRESHOLD_YEAR);
        boolean low = gross.multiply(TWELVE).compareTo(threshold) <= 0;
        String rateCode = low ? PayrollParameters.PRO_EXPENSES_RATE_LOW : PayrollParameters.PRO_EXPENSES_RATE_HIGH;
        BigDecimal proRate = p.get(rateCode);
        BigDecimal cap = money(p.get(PayrollParameters.PRO_EXPENSES_CAP_YEAR).divide(TWELVE, 10, RoundingMode.HALF_UP));
        BigDecimal pro = money(gross.multiply(proRate)).min(cap);
        l.add("PRO_EXPENSES", "Frais professionnels" + (pro.compareTo(cap) == 0 && cap.signum() > 0 ? " (plafond)" : ""),
                INFO, gross, proRate, null, pro, rateCode);

        // 8. Net taxable.
        BigDecimal netTaxable = gross.subtract(pro).subtract(cnss).subtract(amo).max(ZERO);
        l.add("NET_TAXABLE", "Salaire net imposable", INFO, null, null, null, netTaxable, null);

        // 9. IR: yearly scale on the net taxable × 12, ÷ 12, less the family deduction.
        List<PayrollParameters.Step> scale = p.scale(PayrollParameters.IR_SCALE);
        BigDecimal yearly = yearlyIr(netTaxable.multiply(TWELVE), scale);
        BigDecimal irBefore = money(yearly.divide(TWELVE, 10, RoundingMode.HALF_UP));
        l.add("IR_BEFORE_FAMILY", "IR brut (barème annuel ÷ 12)", INFO, netTaxable, marginalRate(netTaxable.multiply(TWELVE), scale),
                null, irBefore, PayrollParameters.IR_SCALE);
        int dependents = Math.max(0, e.dependents());
        BigDecimal perDependant = p.get(PayrollParameters.FAMILY_DEDUCTION_PER_DEPENDANT);
        BigDecimal maxYear = p.get(PayrollParameters.FAMILY_DEDUCTION_MAX);
        BigDecimal familyYear = perDependant.multiply(BigDecimal.valueOf(dependents)).min(maxYear);
        BigDecimal family = money(familyYear.divide(TWELVE, 10, RoundingMode.HALF_UP)).min(irBefore);
        if (dependents > 0) {
            l.add("FAMILY_DEDUCTION", "Réduction pour charges de famille (" + dependents + ")", INFO,
                    money(perDependant.divide(TWELVE, 10, RoundingMode.HALF_UP)), null, BigDecimal.valueOf(dependents), family,
                    PayrollParameters.FAMILY_DEDUCTION_PER_DEPENDANT);
        }
        BigDecimal ir = l.add("IR", "Impôt sur le revenu", DEDUCTION, netTaxable, null, null, irBefore.subtract(family), null);

        // 10. Net pay.
        BigDecimal advances = ZERO;
        for (Item i : items) {
            if (!i.kind().equals("ADVANCE")) continue;
            BigDecimal amount = money(i.amount());
            if (amount.signum() <= 0) continue;
            advances = advances.add(amount);
            l.add("ADVANCE", i.label() == null || i.label().isBlank() ? "Avance sur salaire" : i.label().trim(), DEDUCTION,
                    null, null, null, amount, null);
        }
        BigDecimal net = gross.add(nonTaxable).subtract(cnss).subtract(amo).subtract(ir).subtract(advances);
        if (net.signum() < 0) throw new IllegalArgumentException(e.name() + ": the deductions are more than the pay");
        l.add("NET_PAY", "Net à payer", INFO, null, null, null, net, null);

        // 11. Employer contributions.
        BigDecimal cnssErRate = p.get(PayrollParameters.CNSS_PS_EMPLOYER);
        BigDecimal cnssEr = l.add("CNSS_EMPLOYER", "CNSS prestations sociales (patronale)", EMPLOYER, capped, cnssErRate, null,
                money(capped.multiply(cnssErRate)), PayrollParameters.CNSS_PS_EMPLOYER);
        BigDecimal amoErRate = p.get(PayrollParameters.AMO_EMPLOYER);
        BigDecimal amoEr = l.add("AMO_EMPLOYER", "AMO (patronale)", EMPLOYER, grossCnss, amoErRate, null,
                money(grossCnss.multiply(amoErRate)), PayrollParameters.AMO_EMPLOYER);
        BigDecimal solRate = p.get(PayrollParameters.AMO_SOLIDARITY_EMPLOYER);
        BigDecimal sol = l.add("AMO_SOLIDARITY", "AMO participation de solidarité", EMPLOYER, grossCnss, solRate, null,
                money(grossCnss.multiply(solRate)), PayrollParameters.AMO_SOLIDARITY_EMPLOYER);
        BigDecimal afRate = p.get(PayrollParameters.FAMILY_ALLOWANCE_EMPLOYER);
        BigDecimal af = l.add("FAMILY_ALLOWANCE", "Prestations familiales", EMPLOYER, grossCnss, afRate, null,
                money(grossCnss.multiply(afRate)), PayrollParameters.FAMILY_ALLOWANCE_EMPLOYER);
        BigDecimal tfpRate = p.get(PayrollParameters.TRAINING_TAX_EMPLOYER);
        BigDecimal tfp = l.add("TRAINING_TAX", "Taxe de formation professionnelle", EMPLOYER, grossCnss, tfpRate, null,
                money(grossCnss.multiply(tfpRate)), PayrollParameters.TRAINING_TAX_EMPLOYER);
        BigDecimal employer = cnssEr.add(amoEr).add(sol).add(af).add(tfp);
        l.add("EMPLOYER_TOTAL", "Total charges patronales", INFO, null, null, null, employer, null);

        // Warnings: they never block.
        BigDecimal smig = p.optional(PayrollParameters.SMIG_HOURLY);
        BigDecimal legal = p.optional(PayrollParameters.LEGAL_HOURS_MONTH);
        if (smig != null && legal != null && base.compareTo(money(smig.multiply(legal))) < 0) warnings.add("BELOW_SMIG");
        if (e.contractType() != null && MAYBE_EXEMPT.contains(e.contractType().toUpperCase(Locale.ROOT))) warnings.add("CHECK_EXEMPTION");
        if (blank(e.cin())) warnings.add("MISSING_CIN");
        if (blank(e.cnssNumber())) warnings.add("MISSING_CNSS_NUMBER");

        return new Result(e, days, monthDays, years, seniorityRate, gross, grossCnss, cnss, amo, pro, netTaxable, irBefore, family,
                ir, nonTaxable, advances, net, cnssEr, amoEr.add(sol), af, tfp, employer, List.copyOf(l.out), List.copyOf(warnings));
    }

    /** The yearly IR on a yearly net taxable income, bracket by bracket. */
    static BigDecimal yearlyIr(BigDecimal income, List<PayrollParameters.Step> scale) {
        BigDecimal tax = BigDecimal.ZERO;
        for (PayrollParameters.Step s : scale) {
            if (income.compareTo(s.lower()) <= 0) break;
            BigDecimal top = s.upper() == null ? income : income.min(s.upper());
            tax = tax.add(top.subtract(s.lower()).multiply(s.rate()));
        }
        return tax;
    }

    /** The rate of the bracket the income falls in (shown on the IR line). */
    static BigDecimal marginalRate(BigDecimal income, List<PayrollParameters.Step> scale) {
        BigDecimal rate = null;
        for (PayrollParameters.Step s : scale) {
            if (income.compareTo(s.lower()) > 0 || rate == null) rate = s.rate();
        }
        return rate;
    }

    private static BigDecimal sumQuantity(List<Item> items, String kind) {
        return items.stream().filter(i -> i.kind().equals(kind) && i.quantity() != null)
                .map(Item::quantity).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    static BigDecimal money(BigDecimal v) {
        return v == null ? ZERO : v.setScale(2, RoundingMode.HALF_UP);
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
