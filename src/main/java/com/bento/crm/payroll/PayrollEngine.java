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
 * Pay elements (HR plan step 1) come in three groups: part of gross (subject to CNSS and IR as each element says),
 * added to net (free up to its cap; the excess becomes taxable gross) and deducted from net. CIMR is assessed on the
 * taxable gross and, with the employee's IR deductions (home-loan interest, voluntary pension, each within its legal
 * limit), reduces the net taxable. Each line carries its group so the breakdown and the payslip can show it.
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

    /** The groups of the HR plan; CONTRIBUTION is the calculated group (CNSS, AMO, CIMR, IR, employer charges). */
    public static final String G_ADD_TO_NET = "ADD_TO_NET";
    public static final String G_GROSS = "GROSS";
    public static final String G_CONTRIBUTION = "CONTRIBUTION";
    public static final String G_DEDUCT_FROM_NET = "DEDUCT_FROM_NET";
    /** Line codes the engine uses itself: an element's code may not be one of them. */
    public static final Set<String> RESERVED_CODES = Set.of("BASE", "UNPAID_LEAVE", "SICK_WAITING", "SICK_CNSS", "CNSS_LEAVE", "SENIORITY", "OVERTIME_25", "OVERTIME_50",
            "OVERTIME_100", "LEAVE_PAYOUT", "ALLOWANCE_TAXABLE", "ALLOWANCE_NON_TAXABLE", "BONUS_TAXABLE", "BONUS_NON_TAXABLE", "GROSS", "GROSS_CNSS",
            "CNSS_EMPLOYEE", "AMO_EMPLOYEE", "CIMR_EMPLOYEE", "PRO_EXPENSES", "NET_TAXABLE_BEFORE", "IR_HOME_LOAN", "IR_PENSION",
            "NET_TAXABLE", "IR_BEFORE_FAMILY", "FAMILY_DEDUCTION", "IR", "ADVANCE", "NET_PAY", "CNSS_EMPLOYER", "AMO_EMPLOYER",
            "AMO_SOLIDARITY", "CIMR_EMPLOYER", "FAMILY_ALLOWANCE", "TRAINING_TAX", "EMPLOYER_TOTAL");

    public static final Set<String> ITEM_KINDS = Set.of("BONUS_TAXABLE", "BONUS_NON_TAXABLE", "OVERTIME_25", "OVERTIME_50",
            "OVERTIME_100", "UNPAID_LEAVE_DAYS", "ADVANCE", "LEAVE_PAYOUT_DAYS");
    /** Days of paid leave owed to a leaver (art. 251-252): entered by HR, or proposed from the balance by the calculation. */
    public static final String LEAVE_PAYOUT_DAYS = "LEAVE_PAYOUT_DAYS";
    /**
     * Set by the calculation, never typed: the average seniority base of the three previous months (art. 354), for an
     * employee paid partly by commission or piece rate.
     */
    public static final String SENIORITY_AVERAGE = "SENIORITY_AVERAGE";
    /** Contracts that may be exempt (insertion contract, internship): calculated like the others, with a warning. */
    private static final Set<String> MAYBE_EXEMPT = Set.of("ANAPEC", "INTERN");
    private static final BigDecimal ZERO = BigDecimal.ZERO.setScale(2);
    private static final BigDecimal TWELVE = new BigDecimal("12");

    /**
     * A recurring monthly allowance. inSeniorityBase: counts in the seniority bonus base (Code du travail, art. 353);
     * inOvertimeBase: counts in the hourly rate of overtime (art. 202) and in the leave pay (art. 250).
     */
    public record Allowance(String label, BigDecimal amount, boolean taxable, boolean cnssSubject, boolean inSeniorityBase,
                            boolean inOvertimeBase) {

        /** Before the audit flags: a taxable allowance is salary accessory (both bases), a non-taxable one a refund (neither). */
        public Allowance(String label, BigDecimal amount, boolean taxable, boolean cnssSubject) {
            this(label, amount, taxable, cnssSubject, taxable, taxable);
        }
    }

    /** A one-off input of the month: quantity for overtime hours and unpaid leave days, amount for the others. */
    public record Item(String kind, String label, BigDecimal quantity, BigDecimal amount) {}

    /**
     * A pay element resolved for the employee and the month (assignment, variable or commission): amount is what it
     * comes to before any proration; base, rate and quantity only explain it on the payslip. cap: the exempt part of an
     * ADD_TO_NET element (null: no cap); capParameter names the legal parameter it comes from. prorate: a recurring
     * fixed amount follows the days employed like the base.
     */
    public record Element(String code, String label, String group, boolean cnssSubject, boolean irSubject, BigDecimal cap,
                          String capParameter, BigDecimal base, BigDecimal rate, BigDecimal quantity, BigDecimal amount,
                          boolean prorate, boolean inSeniorityBase, boolean inOvertimeBase, boolean variablePay,
                          boolean loanRepayment) {

        /** Before the audit flags: a taxable part of gross counts in both bases, anything else in neither (V72's defaults). */
        public Element(String code, String label, String group, boolean cnssSubject, boolean irSubject, BigDecimal cap,
                       String capParameter, BigDecimal base, BigDecimal rate, BigDecimal quantity, BigDecimal amount, boolean prorate) {
            this(code, label, group, cnssSubject, irSubject, cap, capParameter, base, rate, quantity, amount, prorate,
                    G_GROSS.equals(group) && irSubject, G_GROSS.equals(group) && irSubject, false, false);
        }
    }

    /** The employee as the calculation needs them; baseSalary is the full monthly base. */
    public record EmployeeInput(UUID id, String name, String cin, String cnssNumber, String jobTitle, String maritalStatus,
                                int dependents, LocalDate hireDate, LocalDate exitDate, LocalDate seniorityDate,
                                String contractType, UUID costCenterId, BigDecimal baseSalary, List<Allowance> allowances,
                                String department, String cimrNumber, BigDecimal cimrEmployeeRate, BigDecimal cimrEmployerRate,
                                BigDecimal homeLoanInterest, BigDecimal voluntaryPension, BigDecimal weeklyHours) {

        /** Without the weekly hours (HR step 7: they only prorate the SMIG warning for part-time work). */
        public EmployeeInput(UUID id, String name, String cin, String cnssNumber, String jobTitle, String maritalStatus,
                             int dependents, LocalDate hireDate, LocalDate exitDate, LocalDate seniorityDate,
                             String contractType, UUID costCenterId, BigDecimal baseSalary, List<Allowance> allowances,
                             String department, String cimrNumber, BigDecimal cimrEmployeeRate, BigDecimal cimrEmployerRate,
                             BigDecimal homeLoanInterest, BigDecimal voluntaryPension) {
            this(id, name, cin, cnssNumber, jobTitle, maritalStatus, dependents, hireDate, exitDate, seniorityDate, contractType,
                    costCenterId, baseSalary, allowances, department, cimrNumber, cimrEmployeeRate, cimrEmployerRate, homeLoanInterest,
                    voluntaryPension, null);
        }

        /** Without department, CIMR and IR deductions. */
        public EmployeeInput(UUID id, String name, String cin, String cnssNumber, String jobTitle, String maritalStatus,
                             int dependents, LocalDate hireDate, LocalDate exitDate, LocalDate seniorityDate,
                             String contractType, UUID costCenterId, BigDecimal baseSalary, List<Allowance> allowances) {
            this(id, name, cin, cnssNumber, jobTitle, maritalStatus, dependents, hireDate, exitDate, seniorityDate, contractType,
                    costCenterId, baseSalary, allowances, null, null, null, null, null, null, null);
        }
    }

    /** One step of the payslip. base, rate and quantity are null when they do not apply; group is null for the subtotals. */
    public record Line(int position, String code, String label, String section, BigDecimal base, BigDecimal rate,
                       BigDecimal quantity, BigDecimal amount, String parameterCode, String group) {}

    /**
     * The month calculated. gross: taxable gross; grossCnss: what the CNSS, AMO, family allowance and training
     * tax are assessed on; nonTaxable: allowances and bonuses free of IR, added to the net; advances: everything deducted
     * from the net (advances and the DEDUCT_FROM_NET elements); irDeductions: home-loan interest and voluntary pension
     * taken off the net taxable.
     */
    public record Result(EmployeeInput employee, int daysWorked, int daysInMonth, int seniorityYears, BigDecimal seniorityRate,
                         BigDecimal gross, BigDecimal grossCnss, BigDecimal cnssEmployee, BigDecimal amoEmployee,
                         BigDecimal proExpenses, BigDecimal netTaxable, BigDecimal irBeforeFamily, BigDecimal familyDeduction,
                         BigDecimal ir, BigDecimal nonTaxable, BigDecimal advances, BigDecimal netPay, BigDecimal cnssEmployer,
                         BigDecimal amoEmployer, BigDecimal familyAllowance, BigDecimal trainingTax, BigDecimal employerTotal,
                         BigDecimal cimrEmployee, BigDecimal cimrEmployer, BigDecimal irDeductions,
                         List<Line> lines, List<String> warnings, BigDecimal seniorityBase, BigDecimal leavePayoutDays) {

        /** What the employer books as salary (6171): taxable gross plus the non-taxable allowances. */
        public BigDecimal totalPay() {
            return gross.add(nonTaxable);
        }
    }

    /** A kind of day the employer does not pay, its payslip line and default label. */
    record Absence(String kind, String code, String label) {}

    /** In payslip order. The HR leave and sick-leave records generate all but the unpaid days HR may also enter. */
    static final List<Absence> ABSENCES = List.of(
            new Absence("UNPAID_LEAVE_DAYS", "UNPAID_LEAVE", "Absences non rémunérées"),
            new Absence("SICK_WAITING_DAYS", "SICK_WAITING", "Maladie – délai de carence non payé"),
            new Absence("SICK_CNSS_DAYS", "SICK_CNSS", "Absence maladie – indemnisée par la CNSS"),
            new Absence("CNSS_LEAVE_DAYS", "CNSS_LEAVE", "Congé indemnisé par la CNSS"));

    /** The items' own label when they all share one (for example "Congé de maternité"), else the default. */
    private static String absenceLabel(List<Item> items, Absence a) {
        List<String> labels = items.stream().filter(i -> i.kind().equals(a.kind()))
                .map(i -> i.label() == null || i.label().isBlank() ? a.label() : i.label().trim()).distinct().toList();
        return labels.size() == 1 ? labels.get(0) : a.label();
    }

    /** Collects the lines in order. */
    static final class Lines {
        final List<Line> out = new ArrayList<>();

        BigDecimal add(String code, String label, String section, BigDecimal base, BigDecimal rate, BigDecimal qty,
                       BigDecimal amount, String param) {
            return add(code, label, section, base, rate, qty, amount, param, groupOf(code, section));
        }

        BigDecimal add(String code, String label, String section, BigDecimal base, BigDecimal rate, BigDecimal qty,
                       BigDecimal amount, String param, String group) {
            out.add(new Line(out.size() + 1, code, label, section, base, rate, qty, amount, param, group));
            return amount;
        }

        /** Adds a line at an earlier place (the seniority bonus, calculated last, shown after the base); renumbers. */
        void insert(int index, String code, String label, String section, BigDecimal base, BigDecimal rate, BigDecimal qty,
                    BigDecimal amount, String param) {
            out.add(index, new Line(0, code, label, section, base, rate, qty, amount, param, groupOf(code, section)));
            for (int i = 0; i < out.size(); i++) {
                Line x = out.get(i);
                out.set(i, new Line(i + 1, x.code(), x.label(), x.section(), x.base(), x.rate(), x.quantity(), x.amount(),
                        x.parameterCode(), x.group()));
            }
        }

        static String groupOf(String code, String section) {
            if (INFO.equals(section)) return null;
            if (EMPLOYER.equals(section)) return G_CONTRIBUTION;
            return switch (code) {
                case "ALLOWANCE_NON_TAXABLE", "BONUS_NON_TAXABLE" -> G_ADD_TO_NET;
                case "CNSS_EMPLOYEE", "AMO_EMPLOYEE", "CIMR_EMPLOYEE", "IR" -> G_CONTRIBUTION;
                case "ADVANCE" -> G_DEDUCT_FROM_NET;
                default -> G_GROSS;
            };
        }
    }

    /** The employee's month, or null when they were not employed any day of it. */
    public static Result calculate(EmployeeInput e, List<Item> items, PayrollParameters p, YearMonth month) {
        return calculate(e, items, List.of(), p, month);
    }

    /** The employee's month with pay elements, or null when they were not employed any day of it. */
    public static Result calculate(EmployeeInput e, List<Item> items, List<Element> elements, PayrollParameters p, YearMonth month) {
        LocalDate first = month.atDay(1);
        LocalDate last = month.atEndOfMonth();
        LocalDate from = e.hireDate().isAfter(first) ? e.hireDate() : first;
        LocalDate to = e.exitDate() != null && e.exitDate().isBefore(last) ? e.exitDate() : last;
        if (from.isAfter(to)) return null;
        if (e.baseSalary() == null || e.baseSalary().signum() < 0) {
            throw new IllegalArgumentException(e.name() + ": the base salary is missing");
        }
        items = items == null ? List.of() : items;
        elements = elements == null ? List.of() : elements;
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
        // Days not paid by the employer (unpaid leave, sick days, leave the CNSS pays): the base for one calendar day each.
        BigDecimal absentDays = ZERO;
        for (Absence a : ABSENCES) absentDays = absentDays.add(sumQuantity(items, a.kind()));
        if (absentDays.compareTo(daysQ) > 0) {
            throw new IllegalArgumentException(e.name() + ": more days of absence than days employed");
        }
        BigDecimal leave = ZERO;
        BigDecimal daily = money(base.divide(BigDecimal.valueOf(monthDays), 10, RoundingMode.HALF_UP));
        for (Absence a : ABSENCES) {
            BigDecimal q = sumQuantity(items, a.kind());
            if (q.signum() <= 0) continue;
            BigDecimal amount = money(daily.multiply(q)).min(prorated.subtract(leave));
            leave = leave.add(amount);
            l.add(a.code(), absenceLabel(items, a), GAIN, daily, null, q, amount.negate(), null);
        }
        BigDecimal baseEarned = prorated.subtract(leave);

        // 2. Seniority rate, by completed years at the month's last day. The bonus itself comes after overtime and the
        // elements, since its base includes them (art. 353); its line goes here, after the base.
        LocalDate since = e.seniorityDate() != null ? e.seniorityDate() : e.hireDate();
        int years = since.isAfter(last) ? 0 : (int) ChronoUnit.YEARS.between(since, last);
        BigDecimal seniorityRate = BigDecimal.ZERO;
        for (PayrollParameters.Step s : p.scale(PayrollParameters.SENIORITY_SCALE)) {
            if (BigDecimal.valueOf(years).compareTo(s.lower()) >= 0) seniorityRate = s.rate();
        }
        int seniorityAt = l.out.size();
        List<Allowance> allowances = e.allowances() == null ? List.of() : e.allowances();

        // 3. Overtime (art. 201-202): hours × hourly rate × (1 + increase). The hourly rate is the full monthly salary and
        // its accessories (the allowances and elements that count in the overtime base) ÷ the legal hours. Convention:
        // the seniority bonus is not in it (art. 353 puts overtime in the seniority base, so the reverse would be circular).
        BigDecimal overtime = ZERO;
        boolean anyOvertime = items.stream().anyMatch(i -> i.kind().startsWith("OVERTIME_"));
        if (anyOvertime) {
            BigDecimal hours = p.get(PayrollParameters.LEGAL_HOURS_MONTH);
            List<PayrollParameters.Step> majorations = p.scale(PayrollParameters.OVERTIME_SCALE);
            BigDecimal monthly = base;
            for (Allowance a : allowances) {
                if (a.inOvertimeBase() && a.amount() != null && a.amount().signum() > 0) monthly = monthly.add(money(a.amount()));
            }
            for (Element el : elements) {
                if (el.inOvertimeBase() && !G_DEDUCT_FROM_NET.equals(el.group()) && el.amount() != null && el.amount().signum() > 0) {
                    monthly = monthly.add(money(el.amount()));
                }
            }
            BigDecimal hourly = hours.signum() > 0 ? money(monthly.divide(hours, 10, RoundingMode.HALF_UP)) : ZERO;
            for (String kind : List.of("OVERTIME_25", "OVERTIME_50", "OVERTIME_100")) {
                BigDecimal q = sumQuantity(items, kind);
                if (q.signum() <= 0) continue;
                BigDecimal key = new BigDecimal(kind.substring("OVERTIME_".length()));
                BigDecimal maj = majorations.stream().filter(s -> s.lower() != null && s.lower().compareTo(key) == 0)
                        .map(PayrollParameters.Step::rate).findFirst().orElseThrow(() -> new IllegalArgumentException(
                                "The overtime scale has no +" + key.toPlainString() + " % row (Payroll settings)"));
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
        BigDecimal seniorityExtra = ZERO; // what counts in the seniority base besides the base earned and overtime
        BigDecimal leaveMonthly = base; // the salary and accessories of a full month (art. 250), for the leave paid to a leaver
        BigDecimal seniorityMonthly = base; // the seniority base of a full month without overtime, for the same
        for (Allowance a : allowances) {
            if (a.amount() == null || a.amount().signum() <= 0) continue;
            BigDecimal amount = fullMonth ? money(a.amount())
                    : money(a.amount().multiply(daysQ).divide(BigDecimal.valueOf(monthDays), 10, RoundingMode.HALF_UP));
            l.add(a.taxable() ? "ALLOWANCE_TAXABLE" : "ALLOWANCE_NON_TAXABLE",
                    a.label() + (a.taxable() ? "" : " (non imposable)"), GAIN, money(a.amount()), null, daysQ, amount, null);
            if (a.inSeniorityBase()) seniorityExtra = seniorityExtra.add(amount);
            if (a.inOvertimeBase()) leaveMonthly = leaveMonthly.add(money(a.amount()));
            if (a.inSeniorityBase()) seniorityMonthly = seniorityMonthly.add(money(a.amount()));
            if (a.taxable()) {
                taxableExtra = taxableExtra.add(amount);
                if (!a.cnssSubject()) cnssAdjust = cnssAdjust.subtract(amount);
            } else {
                nonTaxable = nonTaxable.add(amount);
                if (a.cnssSubject()) cnssAdjust = cnssAdjust.add(amount);
            }
        }
        // One-off bonuses are gratifications or random rewards (art. 353, 3° and 4°): they count in neither base. A regular
        // bonus that should count is a pay element with its flags set.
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
        // Pay elements: part of gross (subject as the element says) or added to net (exempt up to the cap, the excess
        // taxable and subject to CNSS). Deductions from net come after the IR.
        List<Element> fromNet = new ArrayList<>();
        boolean variablePay = false;
        for (Element el : elements) {
            if (G_DEDUCT_FROM_NET.equals(el.group())) {
                fromNet.add(el);
                continue;
            }
            if (el.amount() == null || el.amount().signum() < 0) {
                throw new IllegalArgumentException(e.name() + ": " + el.label() + " cannot be negative");
            }
            BigDecimal amount = el.prorate() && !fullMonth
                    ? money(el.amount().multiply(daysQ).divide(BigDecimal.valueOf(monthDays), 10, RoundingMode.HALF_UP))
                    : money(el.amount());
            if (amount.signum() == 0) continue;
            if (el.variablePay()) variablePay = true;
            if (el.inSeniorityBase()) seniorityExtra = seniorityExtra.add(amount);
            if (el.inOvertimeBase() && el.prorate()) leaveMonthly = leaveMonthly.add(money(el.amount()));
            if (el.inSeniorityBase() && el.prorate()) seniorityMonthly = seniorityMonthly.add(money(el.amount()));
            if (G_GROSS.equals(el.group())) {
                l.add(el.code(), el.label() + (el.irSubject() ? "" : " (non imposable)"), GAIN, el.base(), el.rate(), el.quantity(),
                        amount, null, el.irSubject() ? G_GROSS : G_ADD_TO_NET);
                if (el.irSubject()) {
                    taxableExtra = taxableExtra.add(amount);
                    if (!el.cnssSubject()) cnssAdjust = cnssAdjust.subtract(amount);
                } else {
                    nonTaxable = nonTaxable.add(amount);
                    if (el.cnssSubject()) cnssAdjust = cnssAdjust.add(amount);
                }
            } else {
                BigDecimal exempt = el.cap() == null ? amount : amount.min(money(el.cap()).max(ZERO));
                BigDecimal excess = amount.subtract(exempt);
                if (exempt.signum() > 0) {
                    l.add(el.code(), el.label() + " (exonéré)", GAIN, el.base(), el.rate(), el.quantity(), exempt,
                            el.capParameter(), G_ADD_TO_NET);
                    nonTaxable = nonTaxable.add(exempt);
                }
                if (excess.signum() > 0) {
                    l.add(el.code() + "_EXCESS", el.label() + " (au-delà du plafond)", GAIN, money(el.cap()), null, null, excess,
                            el.capParameter(), G_GROSS);
                    taxableExtra = taxableExtra.add(excess);
                }
            }
        }

        // Leave paid to a leaver (art. 251-252): the days × the salary and accessories of a month (art. 249-250, with the
        // seniority bonus) ÷ the working days of a month (art. 238). Taxable and subject to the CNSS like the salary.
        BigDecimal payoutDays = sumQuantity(items, LEAVE_PAYOUT_DAYS);
        if (payoutDays.signum() > 0) {
            BigDecimal perMonth = p.get(PayrollParameters.LEAVE_PAY_DAYS_PER_MONTH);
            BigDecimal monthly = money(leaveMonthly.add(seniorityMonthly.multiply(seniorityRate)));
            BigDecimal leaveDaily = perMonth.signum() > 0 ? money(monthly.divide(perMonth, 10, RoundingMode.HALF_UP)) : ZERO;
            BigDecimal amount = money(leaveDaily.multiply(payoutDays));
            l.add("LEAVE_PAYOUT", "Indemnité compensatrice de congés payés", GAIN, leaveDaily, null, payoutDays, amount,
                    PayrollParameters.LEAVE_PAY_DAYS_PER_MONTH);
            taxableExtra = taxableExtra.add(amount);
            warnings.add("LEAVE_PAYOUT");
        }

        // The seniority bonus (art. 353): salary, accessories and overtime, less what the elements leave out. Paid partly by
        // commission or piece rate: the average of the three previous months instead (art. 354), when Bento has them.
        BigDecimal seniorityBase = baseEarned.add(overtime).add(seniorityExtra);
        BigDecimal average = items.stream().filter(i -> SENIORITY_AVERAGE.equals(i.kind()) && i.amount() != null)
                .map(Item::amount).findFirst().orElse(null);
        BigDecimal applied = seniorityBase;
        if (variablePay && seniorityRate.signum() > 0) {
            if (average != null) {
                applied = money(average);
                warnings.add("SENIORITY_AVERAGE");
            } else {
                warnings.add("SENIORITY_NO_HISTORY");
            }
        }
        BigDecimal seniority = money(applied.multiply(seniorityRate));
        if (seniority.signum() != 0) {
            l.insert(seniorityAt, "SENIORITY", "Prime d'ancienneté (" + years + " ans)", GAIN, applied, seniorityRate,
                    BigDecimal.valueOf(years), seniority, PayrollParameters.SENIORITY_SCALE);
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
        // CIMR: the rates of the employer's CIMR contract, on the taxable gross.
        BigDecimal cimrRate = rateOrZero(e.cimrEmployeeRate());
        BigDecimal cimr = ZERO;
        if (cimrRate.signum() > 0) {
            cimr = l.add("CIMR_EMPLOYEE", "Cotisation CIMR (retraite complémentaire)", DEDUCTION, gross, cimrRate, null,
                    money(gross.multiply(cimrRate)), null);
        }

        // 7. Professional expenses: 35 % or 25 % of the taxable gross by the yearly threshold, capped.
        BigDecimal threshold = p.get(PayrollParameters.PRO_EXPENSES_THRESHOLD_YEAR);
        boolean low = gross.multiply(TWELVE).compareTo(threshold) <= 0;
        String rateCode = low ? PayrollParameters.PRO_EXPENSES_RATE_LOW : PayrollParameters.PRO_EXPENSES_RATE_HIGH;
        BigDecimal proRate = p.get(rateCode);
        BigDecimal cap = money(p.get(PayrollParameters.PRO_EXPENSES_CAP_YEAR).divide(TWELVE, 10, RoundingMode.HALF_UP));
        BigDecimal pro = money(gross.multiply(proRate)).min(cap);
        l.add("PRO_EXPENSES", "Frais professionnels" + (pro.compareTo(cap) == 0 && cap.signum() > 0 ? " (plafond)" : ""),
                INFO, gross, proRate, null, pro, rateCode);

        // 8. Net taxable, less the employee's IR deductions within their legal limits (CGI art. 28-II and 28-III-A).
        BigDecimal netTaxable = gross.subtract(pro).subtract(cnss).subtract(amo).subtract(cimr).max(ZERO);
        BigDecimal irDeductions = ZERO;
        BigDecimal loan = money(e.homeLoanInterest());
        BigDecimal pension = money(e.voluntaryPension());
        if (loan.signum() > 0 || pension.signum() > 0) {
            BigDecimal before = netTaxable;
            l.add("NET_TAXABLE_BEFORE", "Salaire net imposable avant déductions", INFO, null, null, null, before, null);
            if (loan.signum() > 0) {
                BigDecimal capRate = p.get(PayrollParameters.IR_HOME_LOAN_CAP_RATE);
                BigDecimal d = loan.min(money(before.multiply(capRate)));
                irDeductions = irDeductions.add(l.add("IR_HOME_LOAN", "Intérêts du prêt pour l'habitation principale (déduits)",
                        INFO, loan, capRate, null, d, PayrollParameters.IR_HOME_LOAN_CAP_RATE));
            }
            if (pension.signum() > 0) {
                BigDecimal capRate = p.get(PayrollParameters.IR_PENSION_CAP_RATE);
                BigDecimal d = pension.min(money(before.multiply(capRate)));
                irDeductions = irDeductions.add(l.add("IR_PENSION", "Cotisations de retraite volontaire (déduites)",
                        INFO, pension, capRate, null, d, PayrollParameters.IR_PENSION_CAP_RATE));
            }
            netTaxable = before.subtract(irDeductions).max(ZERO);
        }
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

        // 10. Net pay. Loans from the employer are repaid at most a tenth of the salary due (art. 386), taken as what is due
        // before the deductions from net; salary advances are not loans.
        BigDecimal due = gross.add(nonTaxable).subtract(cnss).subtract(amo).subtract(cimr).subtract(ir);
        BigDecimal loans = fromNet.stream().filter(Element::loanRepayment).map(x -> money(x.amount())).reduce(ZERO, BigDecimal::add);
        if (loans.signum() > 0) {
            BigDecimal max = money(due.max(ZERO).multiply(p.get(PayrollParameters.LOAN_REPAYMENT_MAX_RATE)));
            if (loans.compareTo(max) > 0) {
                throw new IllegalArgumentException(e.name() + ": the loan repayment (" + loans.toPlainString() + ") is more than a tenth "
                        + "of the salary due (" + max.toPlainString() + " at most, Code du travail art. 386): lower it this month");
            }
        }
        BigDecimal advances = ZERO;
        for (Item i : items) {
            if (!i.kind().equals("ADVANCE")) continue;
            BigDecimal amount = money(i.amount());
            if (amount.signum() <= 0) continue;
            advances = advances.add(amount);
            l.add("ADVANCE", i.label() == null || i.label().isBlank() ? "Avance sur salaire" : i.label().trim(), DEDUCTION,
                    null, null, null, amount, null);
        }
        for (Element el : fromNet) {
            BigDecimal amount = money(el.amount());
            if (amount.signum() < 0) throw new IllegalArgumentException(e.name() + ": " + el.label() + " cannot be negative");
            if (amount.signum() == 0) continue;
            advances = advances.add(amount);
            l.add(el.code(), el.label(), DEDUCTION, el.base(), el.rate(), el.quantity(), amount, null, G_DEDUCT_FROM_NET);
        }
        BigDecimal net = gross.add(nonTaxable).subtract(cnss).subtract(amo).subtract(cimr).subtract(ir).subtract(advances);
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
        BigDecimal cimrErRate = rateOrZero(e.cimrEmployerRate());
        BigDecimal cimrEr = ZERO;
        if (cimrErRate.signum() > 0) {
            cimrEr = l.add("CIMR_EMPLOYER", "CIMR (patronale)", EMPLOYER, gross, cimrErRate, null, money(gross.multiply(cimrErRate)), null);
        }
        BigDecimal employer = cnssEr.add(amoEr).add(sol).add(af).add(tfp).add(cimrEr);
        l.add("EMPLOYER_TOTAL", "Total charges patronales", INFO, null, null, null, employer, null);

        // Warnings: they never block.
        BigDecimal smig = p.optional(PayrollParameters.SMIG_HOURLY);
        BigDecimal owed = ComplianceService.smigFor(smig, p.optional(ComplianceService.LEGAL_HOURS_YEAR),
                p.optional(ComplianceService.LEGAL_HOURS_WEEK), e.weeklyHours());
        if (owed != null && base.compareTo(owed) < 0) warnings.add("BELOW_SMIG");
        if (e.contractType() != null && MAYBE_EXEMPT.contains(e.contractType().toUpperCase(Locale.ROOT))) warnings.add("CHECK_EXEMPTION");
        if (blank(e.cin())) warnings.add("MISSING_CIN");
        if (blank(e.cnssNumber())) warnings.add("MISSING_CNSS_NUMBER");

        return new Result(e, days, monthDays, years, seniorityRate, gross, grossCnss, cnss, amo, pro, netTaxable, irBefore, family,
                ir, nonTaxable, advances, net, cnssEr, amoEr.add(sol), af, tfp, employer, cimr, cimrEr, irDeductions,
                List.copyOf(l.out), List.copyOf(warnings), money(seniorityBase), payoutDays.signum() > 0 ? payoutDays : null);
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

    private static BigDecimal rateOrZero(BigDecimal r) {
        return r == null || r.signum() < 0 ? BigDecimal.ZERO : r;
    }

    static BigDecimal money(BigDecimal v) {
        return v == null ? ZERO : v.setScale(2, RoundingMode.HALF_UP);
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
