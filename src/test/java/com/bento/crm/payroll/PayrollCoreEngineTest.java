package com.bento.crm.payroll;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * HR plan step 1 in the engine: pay elements in three groups (with the exempt cap of the allowances added to net),
 * CIMR, the employee's IR deductions, the breakdown with both shares, and the simulator. Values from EngineFixtures
 * (the arithmetic is checked, not the rates); the caps here are test values, not confirmed ones.
 */
class PayrollCoreEngineTest {

    private static final YearMonth DEC = YearMonth.of(2026, 12);
    private static final LocalDate HIRED = LocalDate.of(2026, 1, 1); // under 2 years: no seniority bonus

    private static PayrollParameters params() {
        Map<String, BigDecimal> v = new HashMap<>(EngineFixtures.candidateValues());
        v.put(PayrollParameters.IR_HOME_LOAN_CAP_RATE, new BigDecimal("0.10"));
        v.put(PayrollParameters.IR_PENSION_CAP_RATE, new BigDecimal("0.50"));
        v.put(PayrollParameters.TRANSPORT_EXEMPT_CAP_MONTH, new BigDecimal("750"));
        return new PayrollParameters(LocalDate.of(2026, 12, 31), v, EngineFixtures.candidateScales());
    }

    private static PayrollEngine.EmployeeInput employee(String base, String cimrEmployee, String cimrEmployer, String loan, String pension) {
        return new PayrollEngine.EmployeeInput(UUID.randomUUID(), "Test", "BK1", "1", "Agent", "MARRIED", 0, HIRED, null, null, "CDI",
                null, new BigDecimal(base), List.of(), null, null, dec(cimrEmployee), dec(cimrEmployer), dec(loan), dec(pension));
    }

    private static BigDecimal dec(String s) {
        return s == null ? null : new BigDecimal(s);
    }

    private static PayrollEngine.Element el(String code, String group, boolean cnss, boolean ir, String cap, String amount) {
        return new PayrollEngine.Element(code, code, group, cnss, ir, dec(cap), null, null, null, null, new BigDecimal(amount), false);
    }

    private static PayrollEngine.Result calc(PayrollEngine.EmployeeInput e, List<PayrollEngine.Element> els) {
        PayrollParameters p = params();
        PayrollEngine.Result r = PayrollEngine.calculate(e, List.of(), els, p, DEC);
        p.check();
        return r;
    }

    private static PayrollEngine.Line line(PayrollEngine.Result r, String code) {
        return r.lines().stream().filter(l -> l.code().equals(code)).findFirst().orElseThrow(() -> new AssertionError(code));
    }

    @Test
    void anAllowanceAddedToNetIsFreeUpToItsCapAndTheExcessIsTaxableGross() {
        PayrollEngine.EmployeeInput e = employee("8000", null, null, null, null);
        PayrollEngine.Result r0 = calc(e, List.of());
        PayrollEngine.Result r = calc(e, List.of(el("TRANSPORT", PayrollEngine.G_ADD_TO_NET, false, false, "750", "900")));
        assertThat(r.nonTaxable()).isEqualByComparingTo("750.00");
        assertThat(r.gross()).isEqualByComparingTo(r0.gross().add(new BigDecimal("150")));
        assertThat(r.grossCnss()).isEqualByComparingTo(r0.grossCnss().add(new BigDecimal("150")));
        assertThat(line(r, "TRANSPORT").group()).isEqualTo(PayrollEngine.G_ADD_TO_NET);
        assertThat(line(r, "TRANSPORT_EXCESS").group()).isEqualTo(PayrollEngine.G_GROSS);
        assertThat(line(r, "TRANSPORT_EXCESS").amount()).isEqualByComparingTo("150.00");
        // The excess counts exactly like a taxable bonus of the same amount, the rest like a free allowance.
        PayrollEngine.Result same = calc(e, List.of(el("X", PayrollEngine.G_GROSS, true, true, null, "150"),
                el("Y", PayrollEngine.G_ADD_TO_NET, false, false, null, "750")));
        assertThat(r.netPay()).isEqualByComparingTo(same.netPay());
        assertThat(r.ir()).isEqualByComparingTo(same.ir());
        assertThat(r.employerTotal()).isEqualByComparingTo(same.employerTotal());
        // Under the cap: all of it is free, the gross does not move.
        PayrollEngine.Result under = calc(e, List.of(el("TRANSPORT", PayrollEngine.G_ADD_TO_NET, false, false, "750", "500")));
        assertThat(under.gross()).isEqualByComparingTo(r0.gross());
        assertThat(under.netPay()).isEqualByComparingTo(r0.netPay().add(new BigDecimal("500")));
    }

    @Test
    void anAllowanceWhoseCapIsNotConfirmedStopsTheMonth() {
        Map<String, BigDecimal> v = new HashMap<>(EngineFixtures.candidateValues());
        v.put(PayrollParameters.TRANSPORT_EXEMPT_CAP_MONTH, null);
        PayrollParameters p = new PayrollParameters(LocalDate.of(2026, 12, 31), v, EngineFixtures.candidateScales());
        BigDecimal cap = p.get(PayrollParameters.TRANSPORT_EXEMPT_CAP_MONTH); // as PayrollElementService resolves it
        PayrollEngine.calculate(employee("8000", null, null, null, null), List.of(),
                List.of(new PayrollEngine.Element("TRANSPORT", "Transport", PayrollEngine.G_ADD_TO_NET, false, false, cap,
                        PayrollParameters.TRANSPORT_EXEMPT_CAP_MONTH, null, null, null, new BigDecimal("500"), false)), p, DEC);
        assertThat(p.missing()).contains(PayrollParameters.TRANSPORT_EXEMPT_CAP_MONTH);
    }

    @Test
    void aGrossElementFollowsItsOwnCnssAndIrSubjection() {
        PayrollEngine.EmployeeInput e = employee("5000", null, null, null, null);
        PayrollEngine.Result r0 = calc(e, List.of());
        PayrollEngine.Result irOnly = calc(e, List.of(el("COMM", PayrollEngine.G_GROSS, false, true, null, "1000")));
        assertThat(irOnly.gross()).isEqualByComparingTo(r0.gross().add(new BigDecimal("1000")));
        assertThat(irOnly.grossCnss()).isEqualByComparingTo(r0.grossCnss());
        PayrollEngine.Result neither = calc(e, List.of(el("GIFT", PayrollEngine.G_GROSS, false, false, null, "1000")));
        assertThat(neither.gross()).isEqualByComparingTo(r0.gross());
        assertThat(neither.nonTaxable()).isEqualByComparingTo("1000.00");
        assertThat(line(neither, "GIFT").group()).isEqualTo(PayrollEngine.G_ADD_TO_NET);
    }

    @Test
    void aRecurringElementIsProratedLikeTheBase() {
        PayrollEngine.EmployeeInput e = new PayrollEngine.EmployeeInput(UUID.randomUUID(), "Test", "BK1", "1", "Agent", "SINGLE", 0,
                LocalDate.of(2026, 12, 16), null, null, "CDI", null, new BigDecimal("6200"), List.of());
        PayrollEngine.Result r = calc(e, List.of(new PayrollEngine.Element("CAISSE", "Caisse", PayrollEngine.G_GROSS, true, true, null, null,
                null, null, null, new BigDecimal("310"), true)));
        assertThat(line(r, "CAISSE").amount()).isEqualByComparingTo("160.00"); // 310 × 16 / 31
    }

    @Test
    void cimrIsOnTheTaxableGrossAndReducesTheNetTaxable() {
        PayrollEngine.Result r0 = calc(employee("10000", null, null, null, null), List.of());
        PayrollEngine.Result r = calc(employee("10000", "0.06", "0.078", null, null), List.of());
        assertThat(r.cimrEmployee()).isEqualByComparingTo("600.00");
        assertThat(r.cimrEmployer()).isEqualByComparingTo("780.00");
        assertThat(r.netTaxable()).isEqualByComparingTo(r0.netTaxable().subtract(new BigDecimal("600")));
        assertThat(r.ir()).isLessThan(r0.ir());
        assertThat(r.netPay()).isEqualByComparingTo(r0.netPay().subtract(new BigDecimal("600")).add(r0.ir().subtract(r.ir())));
        assertThat(r.employerTotal()).isEqualByComparingTo(r0.employerTotal().add(new BigDecimal("780")));
        assertThat(line(r, "CIMR_EMPLOYEE").group()).isEqualTo(PayrollEngine.G_CONTRIBUTION);
    }

    @Test
    void homeLoanInterestAndVoluntaryPensionAreDeductedWithinTheirLimits() {
        PayrollEngine.Result r0 = calc(employee("15000", null, null, null, null), List.of());
        BigDecimal limit = PayrollEngine.money(r0.netTaxable().multiply(new BigDecimal("0.10")));
        PayrollEngine.Result capped = calc(employee("15000", null, null, "5000", null), List.of());
        assertThat(capped.irDeductions()).isEqualByComparingTo(limit);
        assertThat(capped.netTaxable()).isEqualByComparingTo(r0.netTaxable().subtract(limit));
        assertThat(capped.ir()).isLessThan(r0.ir());
        // The deductions lower the IR only: the employee does not receive them.
        assertThat(capped.netPay()).isEqualByComparingTo(r0.netPay().add(r0.ir().subtract(capped.ir())));
        PayrollEngine.Result both = calc(employee("15000", null, null, "300", "200"), List.of());
        assertThat(both.irDeductions()).isEqualByComparingTo("500.00");
        assertThat(line(both, "IR_HOME_LOAN").amount()).isEqualByComparingTo("300.00");
        assertThat(line(both, "IR_PENSION").amount()).isEqualByComparingTo("200.00");
    }

    @Test
    void aDeductionFromNetLowersTheNetButNotTheTax() {
        PayrollEngine.Result r0 = calc(employee("9000", null, null, null, null), List.of());
        PayrollEngine.Result r = calc(employee("9000", null, null, null, null),
                List.of(el("LOAN", PayrollEngine.G_DEDUCT_FROM_NET, false, false, null, "300")));
        assertThat(r.ir()).isEqualByComparingTo(r0.ir());
        assertThat(r.advances()).isEqualByComparingTo("300.00");
        assertThat(r.netPay()).isEqualByComparingTo(r0.netPay().subtract(new BigDecimal("300")));
        assertThat(line(r, "LOAN").group()).isEqualTo(PayrollEngine.G_DEDUCT_FROM_NET);
    }

    @Test
    void theBreakdownCarriesEveryAmountWithBothSharesAndBalances() {
        PayrollEngine.Result r = calc(employee("12000", "0.06", "0.078", null, null), List.of(
                el("TRANSPORT", PayrollEngine.G_ADD_TO_NET, false, false, "750", "900"),
                el("PRIME", PayrollEngine.G_GROSS, true, true, null, "1000"),
                el("RETENUE", PayrollEngine.G_DEDUCT_FROM_NET, false, false, null, "250")));
        List<PayrollAccountService.Row> rows = PayrollAccountService.breakdown(r, Map.of(), Map.of());
        BigDecimal gains = BigDecimal.ZERO, mine = BigDecimal.ZERO, deducted = BigDecimal.ZERO, employer = BigDecimal.ZERO;
        for (PayrollAccountService.Row row : rows) {
            switch (row.group()) {
                case PayrollEngine.G_GROSS, PayrollEngine.G_ADD_TO_NET -> gains = gains.add(row.employeeAmount());
                case PayrollEngine.G_DEDUCT_FROM_NET -> deducted = deducted.add(row.employeeAmount());
                default -> mine = mine.add(row.employeeAmount());
            }
            employer = employer.add(row.employerAmount());
        }
        assertThat(gains).isEqualByComparingTo(r.gross().add(r.nonTaxable()));
        assertThat(employer).isEqualByComparingTo(r.employerTotal());
        assertThat(gains.subtract(mine).subtract(deducted)).isEqualByComparingTo(r.netPay());
        PayrollAccountService.Row cnss = rows.stream().filter(x -> x.elementCode().equals("CNSS")).findFirst().orElseThrow();
        assertThat(cnss.employeeAmount()).isEqualByComparingTo(r.cnssEmployee());
        assertThat(cnss.employerAmount()).isEqualByComparingTo(r.cnssEmployer());
        assertThat(cnss.credit()).isEqualTo("4441");
        PayrollAccountService.Row cimr = rows.stream().filter(x -> x.elementCode().equals("CIMR")).findFirst().orElseThrow();
        assertThat(cimr.credit()).isEqualTo("4443");
        assertThat(cimr.employerAmount()).isEqualByComparingTo(r.cimrEmployer());
        // The excess over the cap keeps the element's code, in the gross group.
        assertThat(rows.stream().filter(x -> x.elementCode().equals("TRANSPORT")).map(PayrollAccountService.Row::group))
                .containsExactly(PayrollEngine.G_ADD_TO_NET, PayrollEngine.G_GROSS);
        assertThat(rows.stream().filter(x -> x.elementCode().equals("RETENUE")).findFirst().orElseThrow().credit()).isEqualTo("4432");
    }

    @Test
    void theSimulatorGoesFromGrossToNetAndBack() {
        PayrollParameterService parameters = mock(PayrollParameterService.class);
        when(parameters.at(any(), any())).thenReturn(params());
        PayrollSimulationService sim = new PayrollSimulationService(null, parameters, new com.fasterxml.jackson.databind.ObjectMapper());
        PayrollCoreDtos.SimulationInput toNet = new PayrollCoreDtos.SimulationInput("GROSS_TO_NET", new BigDecimal("8000"), "MARRIED", 2, 0,
                new BigDecimal("900"), null, null, null, null, null, null, null, "2026-12-15");
        PayrollCoreDtos.SimulationResult a = sim.calculate(java.util.UUID.randomUUID(), toNet);
        assertThat(a.missing()).isEmpty();
        assertThat(a.nonTaxable()).isEqualByComparingTo("750.00");
        assertThat(a.monthlyCost()).isEqualByComparingTo(a.gross().add(a.nonTaxable()).add(a.employerContributions()));
        assertThat(a.annualCost()).isEqualByComparingTo(a.monthlyCost().multiply(new BigDecimal("12")));
        PayrollCoreDtos.SimulationResult b = sim.calculate(java.util.UUID.randomUUID(), new PayrollCoreDtos.SimulationInput("NET_TO_GROSS", a.netPay(), "MARRIED", 2, 0,
                new BigDecimal("900"), null, null, null, null, null, null, null, "2026-12-15"));
        assertThat(b.netPay()).isEqualByComparingTo(a.netPay());
        assertThat(b.baseSalary().subtract(new BigDecimal("8000")).abs()).isLessThanOrEqualTo(new BigDecimal("0.05"));
    }
}
