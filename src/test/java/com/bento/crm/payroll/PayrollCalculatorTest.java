package com.bento.crm.payroll;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Figures worked by hand with the 2026 rates of PayrollRules. */
class PayrollCalculatorTest {

    private static final YearMonth NOV = YearMonth.of(2026, 11);

    private static PayrollCalculator.Staff staff(String gross, int dependents, LocalDate hired, LocalDate left, String contract, UUID cc) {
        return new PayrollCalculator.Staff(UUID.randomUUID(), "Test", contract, hired, left, new BigDecimal(gross), dependents, cc);
    }

    private static PayrollDtos.Payslip slip(String gross, int dependents) {
        return PayrollCalculator.payslip(staff(gross, dependents, LocalDate.of(2025, 1, 1), null, "CDI", null), NOV);
    }

    @Test
    void aMiddleSalaryUsesTheCeilingAndThe25PercentExpenses() {
        PayrollDtos.Payslip p = slip("10000", 0);
        assertThat(p.cnssEmployee()).isEqualByComparingTo("268.80");   // 6,000 × 4.48 %
        assertThat(p.amoEmployee()).isEqualByComparingTo("226.00");    // 10,000 × 2.26 %
        assertThat(p.professionalExpenses()).isEqualByComparingTo("2500.00");
        assertThat(p.netTaxable()).isEqualByComparingTo("7005.20");
        assertThat(p.incomeTax()).isEqualByComparingTo("601.56");      // (84,062.40 × 30 % − 18,000) / 12
        assertThat(p.netPay()).isEqualByComparingTo("8903.64");
        assertThat(p.cnssEmployer()).isEqualByComparingTo("538.80");
        assertThat(p.familyAllowances()).isEqualByComparingTo("640.00");
        assertThat(p.trainingTax()).isEqualByComparingTo("160.00");
        assertThat(p.amoEmployer()).isEqualByComparingTo("411.00");
        assertThat(p.employerSocial()).isEqualByComparingTo("1749.80");
    }

    @Test
    void dependentsLowerTheIrButNeverBelowZero() {
        PayrollDtos.Payslip p = slip("6000", 2);
        assertThat(p.professionalExpenses()).isEqualByComparingTo("2100.00"); // 72,000 a year: 35 %
        assertThat(p.incomeTaxBeforeFamily()).isEqualByComparingTo("16.23");
        assertThat(p.familyReduction()).isEqualByComparingTo("16.23");
        assertThat(p.incomeTax()).isEqualByComparingTo("0.00");
        assertThat(p.netPay()).isEqualByComparingTo("5595.60");
    }

    @Test
    void aHighSalaryHitsTheExpensesCapAndTheTopBracket() {
        PayrollDtos.Payslip p = slip("30000", 3);
        assertThat(p.professionalExpenses()).isEqualByComparingTo("2916.67");
        assertThat(p.netTaxable()).isEqualByComparingTo("26136.53");
        assertThat(p.incomeTaxBeforeFamily()).isEqualByComparingTo("7387.18");
        assertThat(p.familyReduction()).isEqualByComparingTo("150.00");
        assertThat(p.incomeTax()).isEqualByComparingTo("7237.18");
        assertThat(p.netPay()).isEqualByComparingTo("21816.02");
    }

    @Test
    void aMonthStartedHalfwayIsProratedAndOneNotEmployedIsLeftOut() {
        PayrollDtos.Payslip p = PayrollCalculator.payslip(staff("10000", 0, LocalDate.of(2026, 11, 16), null, "CDI", null), NOV);
        assertThat(p.daysEmployed()).isEqualTo(15);
        assertThat(p.gross()).isEqualByComparingTo("5000.00");
        assertThat(p.incomeTax()).isEqualByComparingTo("0.00");
        assertThat(p.netPay()).isEqualByComparingTo("4663.00");
        assertThat(PayrollCalculator.payslip(staff("10000", 0, LocalDate.of(2025, 1, 1), LocalDate.of(2026, 10, 31), "CDI", null), NOV)).isNull();
        assertThat(PayrollCalculator.payslip(staff("10000", 0, LocalDate.of(2026, 12, 1), null, "CDI", null), NOV)).isNull();
    }

    @Test
    void theTotalsFillARunAndSplitByCostCenter() {
        UUID cc = UUID.randomUUID();
        PayrollDtos.Computation c = PayrollCalculator.compute(List.of(
                staff("10000", 0, LocalDate.of(2025, 1, 1), null, "CDI", cc),
                staff("6000", 2, LocalDate.of(2025, 1, 1), null, "ANAPEC", null)), NOV);
        assertThat(c.grossSalaries()).isEqualByComparingTo("16000");
        assertThat(c.employeeSocial()).isEqualByComparingTo("899.20");
        assertThat(c.incomeTax()).isEqualByComparingTo("601.56");
        assertThat(c.netPay()).isEqualByComparingTo("14499.24");
        assertThat(c.employerSocial()).isEqualByComparingTo("3015.20");
        assertThat(c.netPay()).isEqualByComparingTo(c.grossSalaries().subtract(c.employeeSocial()).subtract(c.incomeTax()));
        // 11,749.80 of 19,015.20
        assertThat(c.costCenterAllocations()).singleElement().satisfies(a -> {
            assertThat(a.costCenterId()).isEqualTo(cc);
            assertThat(a.percent()).isEqualByComparingTo("61.79");
        });
        assertThat(c.payslips().get(1).note()).isEqualTo("CHECK_EXEMPTION");
    }

    @Test
    void theScaleIsContinuousAtEachBracket() {
        for (String b : List.of("40000", "60000", "80000", "100000", "180000")) {
            BigDecimal at = PayrollCalculator.yearlyIr(new BigDecimal(b));
            BigDecimal above = PayrollCalculator.yearlyIr(new BigDecimal(b).add(new BigDecimal("0.01")));
            assertThat(above.subtract(at).abs()).as(b).isLessThan(new BigDecimal("0.01"));
        }
    }
}
