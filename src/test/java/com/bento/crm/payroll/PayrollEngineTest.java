package com.bento.crm.payroll;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.bento.crm.payroll.EngineFixtures.employee;
import static com.bento.crm.payroll.EngineFixtures.item;
import static com.bento.crm.payroll.EngineFixtures.params;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Each calculation step, figures worked by hand (December 2026, 31 days). */
class PayrollEngineTest {

    private static final YearMonth DEC = YearMonth.of(2026, 12);
    /** One year of service at the end of December 2026: no seniority bonus. */
    private static final LocalDate HIRED = LocalDate.of(2025, 1, 1);

    private static PayrollEngine.Result run(PayrollEngine.EmployeeInput e, PayrollEngine.Item... items) {
        PayrollParameters p = params();
        PayrollEngine.Result r = PayrollEngine.calculate(e, List.of(items), p, DEC);
        p.check();
        return r;
    }

    private static PayrollEngine.Result slip(String base, int dependents) {
        return run(employee(base, dependents, HIRED));
    }

    private static PayrollEngine.Line line(PayrollEngine.Result r, String code) {
        return r.lines().stream().filter(l -> l.code().equals(code)).findFirst().orElseThrow();
    }

    // ── CNSS and AMO ──

    @Test
    void belowTheCeilingTheCnssIsOnTheWholeGross() {
        PayrollEngine.Result r = slip("5000", 0);
        assertThat(r.cnssEmployee()).isEqualByComparingTo("224.00");    // 5,000 × 4.48 %
        assertThat(r.amoEmployee()).isEqualByComparingTo("113.00");     // 5,000 × 2.26 %
        assertThat(r.cnssEmployer()).isEqualByComparingTo("449.00");    // 5,000 × 8.98 %
    }

    @Test
    void atAndAboveTheCeilingTheCnssStopsAt6000() {
        assertThat(slip("6000", 0).cnssEmployee()).isEqualByComparingTo("268.80");
        PayrollEngine.Result r = slip("15000", 0);
        assertThat(r.cnssEmployee()).isEqualByComparingTo("268.80");    // 6,000 × 4.48 %
        assertThat(line(r, "CNSS_EMPLOYEE").base()).isEqualByComparingTo("6000");
        assertThat(r.cnssEmployer()).isEqualByComparingTo("538.80");    // 6,000 × 8.98 %
        assertThat(r.amoEmployee()).isEqualByComparingTo("339.00");     // AMO has no ceiling: 15,000 × 2.26 %
        assertThat(r.familyAllowance()).isEqualByComparingTo("960.00"); // 15,000 × 6.40 %
        assertThat(r.trainingTax()).isEqualByComparingTo("240.00");     // 15,000 × 1.60 %
        assertThat(r.amoEmployer()).isEqualByComparingTo("616.50");     // 15,000 × (2.26 + 1.85) %
    }

    // ── Professional expenses ──

    @Test
    void professionalExpensesAre35PercentUpTo78000AYear() {
        assertThat(slip("6000", 0).proExpenses()).isEqualByComparingTo("2100.00");  // 72,000 a year
        assertThat(slip("6500", 0).proExpenses()).isEqualByComparingTo("2275.00");  // exactly 78,000: still 35 %
    }

    @Test
    void professionalExpensesAre25PercentAboveAndCapped() {
        assertThat(slip("6500.01", 0).proExpenses()).isEqualByComparingTo("1625.00");   // 6,500.01 × 25 %
        assertThat(slip("10000", 0).proExpenses()).isEqualByComparingTo("2500.00");
        PayrollEngine.Result capped = slip("20000", 0);
        assertThat(capped.proExpenses()).isEqualByComparingTo("2916.67");               // 35,000 ÷ 12
        assertThat(line(capped, "PRO_EXPENSES").label()).contains("plafond");
    }

    // ── IR ──

    @Test
    void aSalaryInTheExemptBracketPaysNoIr() {
        PayrollEngine.Result r = slip("4000", 0);
        assertThat(r.netTaxable()).isEqualByComparingTo("2330.40");     // 4,000 − 1,400 − 179.20 − 90.40
        assertThat(r.irBeforeFamily()).isEqualByComparingTo("0.00");    // 27,964.80 a year ≤ 40,000
        assertThat(r.ir()).isEqualByComparingTo("0.00");
        assertThat(r.netPay()).isEqualByComparingTo("3730.40");
    }

    @ParameterizedTest
    @CsvSource({"40000, 0", "60000, 2000", "80000, 6000", "100000, 12000", "180000, 39200", "200000, 46600", "30000, 0"})
    void theYearlyScaleMatchesRateTimesIncomeLessTheUsualDeduction(String income, String tax) {
        assertThat(PayrollEngine.yearlyIr(new BigDecimal(income), EngineFixtures.candidateScales().get(PayrollParameters.IR_SCALE)))
                .isEqualByComparingTo(tax);
    }

    @Test
    void theMiddleSalaryMatchesTheExistingCalculator() {
        PayrollEngine.Result r = slip("10000", 0);
        assertThat(r.netTaxable()).isEqualByComparingTo("7005.20");
        assertThat(r.ir()).isEqualByComparingTo("601.56");              // (84,062.40 × 30 % − 18,000) ÷ 12
        assertThat(r.netPay()).isEqualByComparingTo("8903.64");
        assertThat(r.employerTotal()).isEqualByComparingTo("1749.80");
    }

    // ── Family deduction ──

    @ParameterizedTest
    @CsvSource({"0, 0.00, 601.56", "1, 50.00, 551.56", "6, 300.00, 301.56", "8, 300.00, 301.56"})
    void eachDependantTakes600AYearAtMost3600(int dependents, String deduction, String ir) {
        PayrollEngine.Result r = slip("10000", dependents);
        assertThat(r.familyDeduction()).isEqualByComparingTo(deduction);
        assertThat(r.ir()).isEqualByComparingTo(ir);
    }

    @Test
    void theFamilyDeductionNeverMakesTheIrNegative() {
        PayrollEngine.Result r = slip("6000", 6);
        assertThat(r.irBeforeFamily()).isEqualByComparingTo("16.23");   // (41,947.20 − 40,000) × 10 % ÷ 12
        assertThat(r.familyDeduction()).isEqualByComparingTo("16.23");
        assertThat(r.ir()).isEqualByComparingTo("0.00");
    }

    // ── Seniority ──

    @ParameterizedTest
    @CsvSource({
            "2025-01-01, 1, 0, 0.00",        // 1 year 11 months: nothing
            "2024-12-31, 2, 0.05, 500.00",
            "2021-12-31, 5, 0.10, 1000.00",
            "2014-12-31, 12, 0.15, 1500.00",
            "2006-12-31, 20, 0.20, 2000.00",
            "2001-12-31, 25, 0.25, 2500.00",
            "1996-12-31, 30, 0.25, 2500.00"})
    void theSeniorityBonusFollowsTheBrackets(String hired, int years, String rate, String bonus) {
        PayrollEngine.Result r = run(employee("10000", 0, LocalDate.parse(hired)));
        assertThat(r.seniorityYears()).isEqualTo(years);
        assertThat(r.seniorityRate()).isEqualByComparingTo(rate);
        assertThat(r.gross()).isEqualByComparingTo(new BigDecimal("10000").add(new BigDecimal(bonus)));
    }

    @Test
    void theSeniorityDateOverridesTheHireDate() {
        PayrollEngine.EmployeeInput e = employee("10000", 0, HIRED);
        e = new PayrollEngine.EmployeeInput(e.id(), e.name(), e.cin(), e.cnssNumber(), e.jobTitle(), e.maritalStatus(), 0,
                HIRED, null, LocalDate.of(2014, 12, 31), "CDI", null, e.baseSalary(), List.of());
        assertThat(run(e).seniorityRate()).isEqualByComparingTo("0.15");
    }

    // ── Partial month, overtime, leave ──

    @Test
    void aHireMidMonthIsPaidForTheCalendarDaysEmployed() {
        PayrollEngine.Result r = run(employee("6200", 0, LocalDate.of(2026, 12, 16)));
        assertThat(r.daysWorked()).isEqualTo(16);
        assertThat(r.gross()).isEqualByComparingTo("3200.00");           // 6,200 × 16 ÷ 31
        assertThat(r.proExpenses()).isEqualByComparingTo("1120.00");     // 38,400 a year: 35 %
    }

    @Test
    void anExitMidMonthAndAHireAndExitInTheSameMonthAreProrated() {
        assertThat(run(employee("6200", 0, HIRED, LocalDate.of(2026, 12, 10), List.of())).gross()).isEqualByComparingTo("2000.00");
        assertThat(run(employee("6200", 0, LocalDate.of(2026, 12, 5), LocalDate.of(2026, 12, 20), List.of())).gross())
                .isEqualByComparingTo("3200.00");
    }

    @Test
    void noPayslipWhenNotEmployedThatMonth() {
        assertThat(PayrollEngine.calculate(employee("6200", 0, LocalDate.of(2027, 1, 2)), List.of(), params(), DEC)).isNull();
        assertThat(PayrollEngine.calculate(employee("6200", 0, HIRED, LocalDate.of(2026, 11, 30), List.of()), List.of(), params(), DEC))
                .isNull();
    }

    @Test
    void overtimeIsTheHourlyRateTimesTheMajoration() {
        PayrollEngine.Result r = run(employee("9550", 0, HIRED),            // 9,550 ÷ 191 = 50.00 an hour
                item("OVERTIME_25", "10", null), item("OVERTIME_50", "4", null), item("OVERTIME_100", "2", null));
        assertThat(line(r, "OVERTIME_25").amount()).isEqualByComparingTo("625.00");
        assertThat(line(r, "OVERTIME_50").amount()).isEqualByComparingTo("300.00");
        assertThat(line(r, "OVERTIME_100").amount()).isEqualByComparingTo("200.00");
        assertThat(r.gross()).isEqualByComparingTo("10675.00");
    }

    @Test
    void unpaidLeaveTakesOneCalendarDayOfBaseEach() {
        PayrollEngine.Result r = run(employee("6200", 0, HIRED), item("UNPAID_LEAVE_DAYS", "2", null));
        assertThat(line(r, "UNPAID_LEAVE").amount()).isEqualByComparingTo("-400.00");   // 200.00 a day
        assertThat(r.gross()).isEqualByComparingTo("5800.00");
        assertThatThrownBy(() -> run(employee("6200", 0, LocalDate.of(2026, 12, 30)), item("UNPAID_LEAVE_DAYS", "3", null)))
                .hasMessageContaining("days of absence");
    }

    // ── Allowances, advances, net ──

    @Test
    void aNonTaxableAllowanceIsAddedToTheNetAndAnAdvanceTakenOff() {
        PayrollEngine.Result r = run(employee("10000", 0, HIRED, null,
                        List.of(new PayrollEngine.Allowance("Indemnité de transport", new BigDecimal("500"), false, false))),
                item("ADVANCE", null, "1000"));
        assertThat(r.gross()).isEqualByComparingTo("10000.00");
        assertThat(r.nonTaxable()).isEqualByComparingTo("500.00");
        assertThat(r.ir()).isEqualByComparingTo("601.56");
        assertThat(r.advances()).isEqualByComparingTo("1000.00");
        assertThat(r.netPay()).isEqualByComparingTo("8403.64");           // 8,903.64 + 500 − 1,000
        assertThat(r.totalPay()).isEqualByComparingTo("10500.00");
    }

    @Test
    void aTaxableAllowanceAndBonusRaiseTheGross() {
        PayrollEngine.Result r = run(employee("10000", 0, HIRED, null,
                        List.of(new PayrollEngine.Allowance("Prime de responsabilité", new BigDecimal("1000"), true, true))),
                item("BONUS_TAXABLE", null, "500"));
        assertThat(r.gross()).isEqualByComparingTo("11500.00");
        assertThat(r.grossCnss()).isEqualByComparingTo("11500.00");
    }

    @Test
    void anAllowanceIsProratedInAPartialMonth() {
        PayrollEngine.Result r = run(employee("6200", 0, LocalDate.of(2026, 12, 16), null,
                List.of(new PayrollEngine.Allowance("Transport", new BigDecimal("310"), false, false))));
        assertThat(r.nonTaxable()).isEqualByComparingTo("160.00");        // 310 × 16 ÷ 31
    }

    @Test
    void deductionsAboveThePayAreRefused() {
        assertThatThrownBy(() -> run(employee("3000", 0, HIRED), item("ADVANCE", null, "5000")))
                .hasMessageContaining("deductions are more than the pay");
    }

    // ── Parameters, rounding, order ──

    @Test
    void aMissingParameterRefusesTheCalculationAndNamesIt() {
        Map<String, BigDecimal> values = new HashMap<>(EngineFixtures.candidateValues());
        values.remove(PayrollParameters.CNSS_PS_EMPLOYEE);
        var scales = new HashMap<>(EngineFixtures.candidateScales());
        scales.put(PayrollParameters.SENIORITY_SCALE, List.of(new PayrollParameters.Step(null, null, null)));
        PayrollParameters p = new PayrollParameters(LocalDate.of(2026, 12, 31), values, scales);
        PayrollEngine.calculate(employee("10000", 0, HIRED), List.of(), p, DEC);
        assertThatThrownBy(p::check).isInstanceOf(PayrollParameters.MissingParameterException.class)
                .hasMessageContaining("CNSS_PS_EMPLOYEE").hasMessageContaining("SENIORITY");
    }

    @Test
    void overtimeParametersAreOnlyNeededWhenThereIsOvertime() {
        Map<String, BigDecimal> values = new HashMap<>(EngineFixtures.candidateValues());
        values.remove(PayrollParameters.LEGAL_HOURS_MONTH);
        PayrollParameters p = new PayrollParameters(LocalDate.of(2026, 12, 31), values, EngineFixtures.candidateScales());
        PayrollEngine.calculate(employee("10000", 0, HIRED), List.of(), p, DEC);
        assertThat(p.missing()).isEmpty();
        PayrollEngine.calculate(employee("10000", 0, HIRED), List.of(item("OVERTIME_25", "1", null)), p, DEC);
        assertThat(p.missing()).containsExactly(PayrollParameters.LEGAL_HOURS_MONTH);
    }

    @Test
    void everyAmountIsRoundedToTheCentime() {
        PayrollEngine.Result r = slip("3333.33", 0);
        assertThat(r.cnssEmployee()).isEqualByComparingTo("149.33");     // 149.333184
        assertThat(r.amoEmployee()).isEqualByComparingTo("75.33");       // 75.333258
        assertThat(r.lines()).allSatisfy(l -> assertThat(l.amount().scale()).isEqualTo(2));
    }

    @Test
    void theLinesFollowThePipelineOrder() {
        PayrollEngine.Result r = run(employee("12000", 2, LocalDate.of(2020, 1, 15), null,
                        List.of(new PayrollEngine.Allowance("Transport", new BigDecimal("300"), false, false))),
                item("UNPAID_LEAVE_DAYS", "1", null), item("OVERTIME_25", "2", null), item("BONUS_TAXABLE", null, "100"),
                item("ADVANCE", null, "200"));
        assertThat(r.lines()).extracting(PayrollEngine.Line::code).containsExactly(
                "BASE", "UNPAID_LEAVE", "SENIORITY", "OVERTIME_25", "ALLOWANCE_NON_TAXABLE", "BONUS_TAXABLE", "GROSS",
                "CNSS_EMPLOYEE", "AMO_EMPLOYEE", "PRO_EXPENSES", "NET_TAXABLE", "IR_BEFORE_FAMILY", "FAMILY_DEDUCTION", "IR",
                "ADVANCE", "NET_PAY", "CNSS_EMPLOYER", "AMO_EMPLOYER", "AMO_SOLIDARITY", "FAMILY_ALLOWANCE", "TRAINING_TAX",
                "EMPLOYER_TOTAL");
        assertThat(r.lines()).extracting(PayrollEngine.Line::position).isSorted();
    }

    @Test
    void warningsFlagMissingIdentifiersAndPossibleExemptions() {
        PayrollEngine.EmployeeInput e = new PayrollEngine.EmployeeInput(null, "Stagiaire", null, null, null, null, 0, HIRED, null,
                null, "INTERN", null, new BigDecimal("2000"), List.of());
        assertThat(run(e).warnings()).containsExactly("BELOW_SMIG", "CHECK_EXEMPTION", "MISSING_CIN", "MISSING_CNSS_NUMBER");
    }
}
