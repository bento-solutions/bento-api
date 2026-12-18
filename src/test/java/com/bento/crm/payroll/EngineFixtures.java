package com.bento.crm.payroll;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Parameters for the engine tests. The confirmed values are those of V62. The CNSS, AMO, family allowance,
 * training tax, seniority and overtime values are seeded NULL ([À VÉRIFIER]) in V62. Here they take the figures
 * secondary sources publish, so the tests check the arithmetic; they do not confirm those rates.
 */
final class EngineFixtures {

    private EngineFixtures() {}

    static Map<String, BigDecimal> candidateValues() {
        Map<String, BigDecimal> v = new HashMap<>();
        v.put(PayrollParameters.CNSS_PS_EMPLOYEE, new BigDecimal("0.0448"));
        v.put(PayrollParameters.CNSS_PS_EMPLOYER, new BigDecimal("0.0898"));
        v.put(PayrollParameters.CNSS_PS_CEILING_MONTH, new BigDecimal("6000"));
        v.put(PayrollParameters.AMO_EMPLOYEE, new BigDecimal("0.0226"));
        v.put(PayrollParameters.AMO_EMPLOYER, new BigDecimal("0.0226"));
        v.put(PayrollParameters.AMO_SOLIDARITY_EMPLOYER, new BigDecimal("0.0185"));
        v.put(PayrollParameters.FAMILY_ALLOWANCE_EMPLOYER, new BigDecimal("0.0640"));
        v.put(PayrollParameters.TRAINING_TAX_EMPLOYER, new BigDecimal("0.0160"));
        v.put(PayrollParameters.PRO_EXPENSES_RATE_LOW, new BigDecimal("0.35"));
        v.put(PayrollParameters.PRO_EXPENSES_RATE_HIGH, new BigDecimal("0.25"));
        v.put(PayrollParameters.PRO_EXPENSES_THRESHOLD_YEAR, new BigDecimal("78000"));
        v.put(PayrollParameters.PRO_EXPENSES_CAP_YEAR, new BigDecimal("35000"));
        v.put(PayrollParameters.FAMILY_DEDUCTION_PER_DEPENDANT, new BigDecimal("600"));
        v.put(PayrollParameters.FAMILY_DEDUCTION_MAX, new BigDecimal("3600"));
        v.put(PayrollParameters.SMIG_HOURLY, new BigDecimal("17.92"));
        v.put(PayrollParameters.LEGAL_HOURS_MONTH, new BigDecimal("191"));
        // Code du travail art. 184 (confirmed in V70): the SMIG owed is the hourly SMIG × 2 288 h / 12, prorated below 44 h a week.
        v.put(ComplianceService.LEGAL_HOURS_YEAR, new BigDecimal("2288"));
        v.put(ComplianceService.LEGAL_HOURS_WEEK, new BigDecimal("44"));
        return v;
    }

    static Map<String, List<PayrollParameters.Step>> candidateScales() {
        Map<String, List<PayrollParameters.Step>> s = new HashMap<>();
        s.put(PayrollParameters.IR_SCALE, List.of(
                step("0", "40000", "0"), step("40000", "60000", "0.10"), step("60000", "80000", "0.20"),
                step("80000", "100000", "0.30"), step("100000", "180000", "0.34"), step("180000", null, "0.37")));
        s.put(PayrollParameters.SENIORITY_SCALE, List.of(
                step("2", null, "0.05"), step("5", null, "0.10"), step("12", null, "0.15"), step("20", null, "0.20"),
                step("25", null, "0.25")));
        s.put(PayrollParameters.OVERTIME_SCALE, List.of(step("25", null, "0.25"), step("50", null, "0.50"), step("100", null, "1.00")));
        return s;
    }

    static PayrollParameters params() {
        return new PayrollParameters(LocalDate.of(2026, 12, 31), candidateValues(), candidateScales());
    }

    static PayrollParameters.Step step(String lower, String upper, String rate) {
        return new PayrollParameters.Step(new BigDecimal(lower), upper == null ? null : new BigDecimal(upper), new BigDecimal(rate));
    }

    static PayrollEngine.EmployeeInput employee(String base, int dependents, LocalDate hired) {
        return employee(base, dependents, hired, null, List.of());
    }

    static PayrollEngine.EmployeeInput employee(String base, int dependents, LocalDate hired, LocalDate left,
                                                List<PayrollEngine.Allowance> allowances) {
        return new PayrollEngine.EmployeeInput(UUID.randomUUID(), "Test Salarié", "BK123456", "123456789", "Agent", "MARRIED",
                dependents, hired, left, null, "CDI", null, new BigDecimal(base), new ArrayList<>(allowances));
    }

    static PayrollEngine.Item item(String kind, String quantity, String amount) {
        return new PayrollEngine.Item(kind, null, quantity == null ? null : new BigDecimal(quantity),
                amount == null ? null : new BigDecimal(amount));
    }
}
