package com.bento.crm.payroll;

import java.math.BigDecimal;

/**
 * Moroccan payroll rates the calculator uses (2026). One set for every period: when a finance law
 * changes them, change them here. Amounts are in dirhams.
 * <ul>
 *   <li>CNSS short and long term benefits: employee 4.48 %, employer 8.98 %, on the gross up to 6,000 a month.</li>
 *   <li>Family allowances 6.40 % and vocational training tax 1.60 %, employer, on the whole gross.</li>
 *   <li>AMO: employee 2.26 %, employer 4.11 % (2.26 % plus the 1.85 % solidarity share), on the whole gross.</li>
 *   <li>Professional expenses: 35 % of the gross when it is 78,000 a year or less, else 25 %, at most 35,000 a year.</li>
 *   <li>IR: the yearly scale on the net taxable salary (gross less employee CNSS and AMO and professional
 *       expenses), less 600 a year per dependent, at most 6.</li>
 * </ul>
 * The CNSS collects all employee and employer contributions, AMO included.
 */
public final class PayrollRules {

    private PayrollRules() {}

    public static final int YEAR = 2026;

    public static final BigDecimal CNSS_CEILING = new BigDecimal("6000");
    public static final BigDecimal CNSS_EMPLOYEE = new BigDecimal("0.0448");
    public static final BigDecimal AMO_EMPLOYEE = new BigDecimal("0.0226");
    public static final BigDecimal CNSS_EMPLOYER = new BigDecimal("0.0898");
    public static final BigDecimal FAMILY_ALLOWANCES = new BigDecimal("0.0640");
    public static final BigDecimal TRAINING_TAX = new BigDecimal("0.0160");
    public static final BigDecimal AMO_EMPLOYER = new BigDecimal("0.0411");

    public static final BigDecimal EXPENSES_HIGH_RATE = new BigDecimal("0.35");
    public static final BigDecimal EXPENSES_LOW_RATE = new BigDecimal("0.25");
    public static final BigDecimal EXPENSES_THRESHOLD_YEAR = new BigDecimal("78000");
    public static final BigDecimal EXPENSES_CAP_YEAR = new BigDecimal("35000");

    public static final BigDecimal FAMILY_REDUCTION_YEAR = new BigDecimal("600");
    public static final int MAX_DEPENDENTS = 6;

    /** Yearly IR scale: up to `upTo` (null: above the last), tax = base × rate − deduction. */
    public record Bracket(BigDecimal upTo, BigDecimal rate, BigDecimal deduction) {}

    public static final Bracket[] IR_SCALE = {
            new Bracket(new BigDecimal("40000"), BigDecimal.ZERO, BigDecimal.ZERO),
            new Bracket(new BigDecimal("60000"), new BigDecimal("0.10"), new BigDecimal("4000")),
            new Bracket(new BigDecimal("80000"), new BigDecimal("0.20"), new BigDecimal("10000")),
            new Bracket(new BigDecimal("100000"), new BigDecimal("0.30"), new BigDecimal("18000")),
            new Bracket(new BigDecimal("180000"), new BigDecimal("0.34"), new BigDecimal("22000")),
            new Bracket(null, new BigDecimal("0.37"), new BigDecimal("27400")),
    };
}
