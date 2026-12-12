package com.bento.crm.payroll;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.UUID;

import static com.bento.crm.payroll.EngineFixtures.item;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The five worked examples of PAYROLL_TEST_CASES.md (December 2026), each line computed separately from the
 * engine. [À VALIDER PAR L'EXPERT-COMPTABLE]: the CNSS, AMO, family allowance, training tax, seniority and
 * overtime rates are the published figures pending official confirmation (see EngineFixtures).
 */
class PayrollGoldenTest {

    private static final YearMonth DEC = YearMonth.of(2026, 12);

    private static PayrollEngine.Result calc(String base, int dependents, String hired, List<PayrollEngine.Allowance> allowances,
                                             PayrollEngine.Item... items) {
        PayrollParameters p = EngineFixtures.params();
        PayrollEngine.EmployeeInput e = new PayrollEngine.EmployeeInput(UUID.randomUUID(), "Exemple", "BK1", "1", "Agent", "MARRIED",
                dependents, LocalDate.parse(hired), null, null, "CDI", null, new BigDecimal(base), allowances);
        PayrollEngine.Result r = PayrollEngine.calculate(e, List.of(items), p, DEC);
        p.check();
        return r;
    }

    /** gross, cnss, amo, pro, net taxable, IR before family, family, IR, net, CNSS employer, AMO employer, AF, TFP, employer total. */
    private static void expect(PayrollEngine.Result r, String gross, String cnss, String amo, String pro, String netTaxable,
                               String irBefore, String family, String ir, String net, String cnssEr, String amoEr, String af,
                               String tfp, String employer) {
        assertThat(r.gross()).as("gross").isEqualByComparingTo(gross);
        assertThat(r.cnssEmployee()).as("CNSS").isEqualByComparingTo(cnss);
        assertThat(r.amoEmployee()).as("AMO").isEqualByComparingTo(amo);
        assertThat(r.proExpenses()).as("professional expenses").isEqualByComparingTo(pro);
        assertThat(r.netTaxable()).as("net taxable").isEqualByComparingTo(netTaxable);
        assertThat(r.irBeforeFamily()).as("IR before family").isEqualByComparingTo(irBefore);
        assertThat(r.familyDeduction()).as("family deduction").isEqualByComparingTo(family);
        assertThat(r.ir()).as("IR").isEqualByComparingTo(ir);
        assertThat(r.netPay()).as("net pay").isEqualByComparingTo(net);
        assertThat(r.cnssEmployer()).as("CNSS employer").isEqualByComparingTo(cnssEr);
        assertThat(r.amoEmployer()).as("AMO employer").isEqualByComparingTo(amoEr);
        assertThat(r.familyAllowance()).as("family allowance").isEqualByComparingTo(af);
        assertThat(r.trainingTax()).as("training tax").isEqualByComparingTo(tfp);
        assertThat(r.employerTotal()).as("employer total").isEqualByComparingTo(employer);
    }

    @Test
    void g1SmigLevelSingleNoDependantIsIrExempt() {
        PayrollEngine.Result r = calc("3422.72", 0, "2025-06-01", List.of());
        expect(r, "3422.72", "153.34", "77.35", "1197.95", "1994.08", "0.00", "0.00", "0.00", "3192.03",
                "307.36", "140.67", "219.05", "54.76", "721.84");
    }

    @Test
    void g2AboveTheCeilingThreeDependantsThreeYears() {
        PayrollEngine.Result r = calc("8000", 3, "2023-09-01", List.of());
        assertThat(r.seniorityRate()).isEqualByComparingTo("0.05");
        expect(r, "8400.00", "268.80", "189.84", "2100.00", "5841.36", "334.94", "150.00", "184.94", "7756.42",
                "538.80", "345.24", "537.60", "134.40", "1556.04");
    }

    @Test
    void g3ExecutiveEightDependantsThirteenYearsWithTransport() {
        PayrollEngine.Result r = calc("25000", 8, "2013-03-01",
                List.of(new PayrollEngine.Allowance("Indemnité de transport", new BigDecimal("500"), false, false)));
        assertThat(r.seniorityRate()).isEqualByComparingTo("0.15");
        assertThat(r.nonTaxable()).isEqualByComparingTo("500.00");
        expect(r, "28750.00", "268.80", "649.75", "2916.67", "24914.78", "6935.14", "300.00", "6635.14", "21696.31",
                "538.80", "1181.63", "1840.00", "460.00", "4020.43");
    }

    @Test
    void g4HiredOnThe16thWithOvertime() {
        PayrollEngine.Result r = calc("6000", 1, "2026-12-16", List.of(), item("OVERTIME_25", "10", null), item("OVERTIME_50", "4", null));
        assertThat(r.daysWorked()).isEqualTo(16);
        expect(r, "3677.86", "164.77", "83.12", "1287.25", "2142.72", "0.00", "0.00", "0.00", "3429.97",
                "330.27", "151.16", "235.38", "58.85", "775.66");
    }

    @Test
    void g5BonusUnpaidLeaveAndAdvance() {
        PayrollEngine.Result r = calc("12000", 2, "2020-01-15", List.of(), item("UNPAID_LEAVE_DAYS", "2", null),
                item("BONUS_TAXABLE", null, "2000"), item("ADVANCE", null, "1500"));
        assertThat(r.seniorityRate()).isEqualByComparingTo("0.10");
        assertThat(r.advances()).isEqualByComparingTo("1500.00");
        expect(r, "14348.38", "268.80", "324.27", "2916.67", "10838.64", "1851.80", "100.00", "1751.80", "10503.51",
                "538.80", "589.72", "918.30", "229.57", "2276.39");
    }
}
