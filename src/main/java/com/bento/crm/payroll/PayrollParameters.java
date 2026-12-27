package com.bento.crm.payroll;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The payroll parameters in force on one date, loaded from payroll_parameter and payroll_scale (V61/V62).
 * A value is null when it is not confirmed yet ([À VÉRIFIER]): asking for it records it as missing, and
 * {@link #check()} then refuses the calculation, naming every missing code.
 */
public final class PayrollParameters {

    public static final String CNSS_PS_EMPLOYEE = "CNSS_PS_EMPLOYEE";
    public static final String CNSS_PS_EMPLOYER = "CNSS_PS_EMPLOYER";
    public static final String CNSS_PS_CEILING_MONTH = "CNSS_PS_CEILING_MONTH";
    public static final String AMO_EMPLOYEE = "AMO_EMPLOYEE";
    public static final String AMO_EMPLOYER = "AMO_EMPLOYER";
    public static final String AMO_SOLIDARITY_EMPLOYER = "AMO_SOLIDARITY_EMPLOYER";
    public static final String FAMILY_ALLOWANCE_EMPLOYER = "FAMILY_ALLOWANCE_EMPLOYER";
    public static final String TRAINING_TAX_EMPLOYER = "TRAINING_TAX_EMPLOYER";
    public static final String PRO_EXPENSES_RATE_LOW = "PRO_EXPENSES_RATE_LOW";
    public static final String PRO_EXPENSES_RATE_HIGH = "PRO_EXPENSES_RATE_HIGH";
    public static final String PRO_EXPENSES_THRESHOLD_YEAR = "PRO_EXPENSES_THRESHOLD_YEAR";
    public static final String PRO_EXPENSES_CAP_YEAR = "PRO_EXPENSES_CAP_YEAR";
    public static final String FAMILY_DEDUCTION_PER_DEPENDANT = "FAMILY_DEDUCTION_PER_DEPENDANT";
    public static final String FAMILY_DEDUCTION_MAX = "FAMILY_DEDUCTION_MAX";
    /** Up to which age a child counts for the family deduction; a disabled child has no limit. */
    public static final String FAMILY_DEDUCTION_CHILD_MAX_AGE = "FAMILY_DEDUCTION_CHILD_MAX_AGE";
    /** The CNSS family allowance (V77): information on the family tab, never read by the calculation. */
    public static final String FAMILY_ALLOWANCE_PER_CHILD_MONTH = "FAMILY_ALLOWANCE_PER_CHILD_MONTH";
    public static final String FAMILY_ALLOWANCE_CHILD_MAX_AGE = "FAMILY_ALLOWANCE_CHILD_MAX_AGE";
    public static final String FAMILY_ALLOWANCE_DISABLED_FOR_LIFE = "FAMILY_ALLOWANCE_DISABLED_FOR_LIFE";
    public static final String SMIG_HOURLY = "SMIG_HOURLY";
    public static final String TRANSPORT_EXEMPT_CAP_MONTH = "TRANSPORT_EXEMPT_CAP_MONTH";
    public static final String MEAL_EXEMPT_CAP_MONTH = "MEAL_EXEMPT_CAP_MONTH";
    public static final String TRAVEL_EXEMPT_CAP_MONTH = "TRAVEL_EXEMPT_CAP_MONTH";
    public static final String IR_HOME_LOAN_CAP_RATE = "IR_HOME_LOAN_CAP_RATE";
    public static final String IR_PENSION_CAP_RATE = "IR_PENSION_CAP_RATE";
    public static final String LEGAL_HOURS_MONTH = "LEGAL_HOURS_MONTH";
    public static final String LEAVE_PAY_DAYS_PER_MONTH = "LEAVE_PAY_DAYS_PER_MONTH";
    public static final String LOAN_REPAYMENT_MAX_RATE = "LOAN_REPAYMENT_MAX_RATE";
    public static final String YEAR_END_BONUS_MONTHS = "YEAR_END_BONUS_MONTHS";
    // HR step 3: paid leave (Code du travail art. 231–232) and sick leave (dahir 1-72-184 art. 33–34, CT art. 271).
    public static final String LEAVE_DAYS_PER_MONTH = "LEAVE_DAYS_PER_MONTH";
    public static final String LEAVE_ELIGIBILITY_MONTHS = "LEAVE_ELIGIBILITY_MONTHS";
    public static final String LEAVE_SENIORITY_DAYS = "LEAVE_SENIORITY_DAYS";
    public static final String LEAVE_SENIORITY_YEARS = "LEAVE_SENIORITY_YEARS";
    public static final String LEAVE_ANNUAL_MAX = "LEAVE_ANNUAL_MAX";
    public static final String SICK_WAITING_DAYS = "SICK_WAITING_DAYS";
    public static final String SICK_CNSS_NOTICE_DAYS = "SICK_CNSS_NOTICE_DAYS";
    public static final String SICK_CERTIFICATE_AFTER_DAYS = "SICK_CERTIFICATE_AFTER_DAYS";
    /** Annual overtime hours per employee (HR step 4); only warns, NULL until verified. */
    public static final String OVERTIME_ANNUAL_HOURS = "OVERTIME_ANNUAL_HOURS";
    public static final String IR_SCALE = "IR_ANNUAL";
    public static final String SENIORITY_SCALE = "SENIORITY";
    public static final String OVERTIME_SCALE = "OVERTIME";

    /** One scale row: above `lower`, up to `upper` (null: no upper bound), at `rate`. Nulls: not confirmed. */
    public record Step(BigDecimal lower, BigDecimal upper, BigDecimal rate) {
        boolean complete(boolean needsLower) {
            return rate != null && (!needsLower || lower != null);
        }
    }

    /** Thrown when a parameter the calculation needs is not confirmed yet. */
    public static class MissingParameterException extends IllegalArgumentException {
        private final List<String> codes;

        public MissingParameterException(List<String> codes) {
            super("Payroll parameters not confirmed yet ([À VÉRIFIER]): " + String.join(", ", codes)
                    + ". The calculation is refused until an official source fills them in.");
            this.codes = codes;
        }

        public List<String> codes() {
            return codes;
        }
    }

    private final LocalDate date;
    private final Map<String, BigDecimal> values;
    private final Map<String, List<Step>> scales;
    private final Set<String> missing = new LinkedHashSet<>();

    public PayrollParameters(LocalDate date, Map<String, BigDecimal> values, Map<String, List<Step>> scales) {
        this.date = date;
        this.values = new LinkedHashMap<>(values);
        this.scales = new LinkedHashMap<>();
        scales.forEach((k, v) -> this.scales.put(k, List.copyOf(v)));
    }

    public LocalDate date() {
        return date;
    }

    /** The value, or zero when it is missing (recorded: {@link #check()} will refuse). */
    public BigDecimal get(String code) {
        BigDecimal v = values.get(code);
        if (v == null) {
            missing.add(code);
            return BigDecimal.ZERO;
        }
        return v;
    }

    /** The value or null, without recording it as missing: for references that only raise warnings. */
    public BigDecimal optional(String code) {
        return values.get(code);
    }

    /** The scale's rows, or an empty list when one of them is incomplete (recorded as missing). */
    public List<Step> scale(String code) {
        List<Step> rows = scales.get(code);
        boolean needsLower = !OVERTIME_SCALE.equals(code);
        if (rows == null || rows.isEmpty() || rows.stream().anyMatch(s -> !s.complete(needsLower))) {
            missing.add(code);
            return List.of();
        }
        return rows;
    }

    /** Clears what was recorded as missing, before a new calculation. */
    public void reset() {
        missing.clear();
    }

    public List<String> missing() {
        return new ArrayList<>(missing);
    }

    /** Refuses when anything asked for was missing. */
    public void check() {
        if (!missing.isEmpty()) throw new MissingParameterException(missing());
    }

    public Map<String, BigDecimal> values() {
        return Map.copyOf(values.entrySet().stream().filter(e -> e.getValue() != null)
                .collect(java.util.stream.Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue)));
    }

    public Map<String, List<Step>> scales() {
        return scales;
    }
}
