package com.bento.crm.payroll;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Payroll core (HR plan step 1): pay elements, the month's variables, the breakdown, accounts and simulations. */
public final class PayrollCoreDtos {

    private PayrollCoreDtos() {}

    public static final Set<String> GROUPS = Set.of(PayrollEngine.G_ADD_TO_NET, PayrollEngine.G_GROSS, PayrollEngine.G_DEDUCT_FROM_NET);
    public static final Set<String> INPUT_MODES = Set.of("AMOUNT", "PERCENT_OF_BASE", "QTY_X_RATE");
    public static final Set<String> TARGETS = Set.of("EMPLOYEE", "DEPARTMENT");

    /**
     * A pay element. group: ADD_TO_NET (free up to exemptCap, the excess taxable), GROSS or DEDUCT_FROM_NET. inputMode:
     * AMOUNT, PERCENT_OF_BASE (value is the rate) or QTY_X_RATE (value is the rate per unit). capParameter: the legal
     * parameter giving the cap when exemptCap is not set. used: it appears in a calculated month (deactivated, not deleted).
     */
    public record Element(UUID id, String code, String label, String group, String inputMode, BigDecimal defaultValue,
                          boolean cnssSubject, boolean irSubject, BigDecimal exemptCap, String capParameter, boolean recurring,
                          String accountCode, boolean system, boolean active, int position, boolean used,
                          List<Assignment> assignments, boolean inSeniorityBase, boolean inOvertimeBase, boolean variablePay,
                          boolean loanRepayment) {}

    public record ElementRequest(@Size(max = 40) String code, @Size(max = 120) String label, String group, String inputMode,
                                 BigDecimal defaultValue, Boolean cnssSubject, Boolean irSubject, BigDecimal exemptCap,
                                 Boolean recurring, @Size(max = 20) String accountCode, Boolean active, Boolean inSeniorityBase,
                                 Boolean inOvertimeBase, Boolean variablePay, Boolean loanRepayment) {

        /** Without the audit flags (V72): their defaults follow the group. */
        public ElementRequest(String code, String label, String group, String inputMode, BigDecimal defaultValue, Boolean cnssSubject,
                              Boolean irSubject, BigDecimal exemptCap, Boolean recurring, String accountCode, Boolean active) {
            this(code, label, group, inputMode, defaultValue, cnssSubject, irSubject, exemptCap, recurring, accountCode, active,
                    null, null, null, null);
        }
    }

    /** Who receives a recurring element: an employee or a department; value and quantity default to the element's. */
    public record Assignment(UUID id, String targetType, UUID employeeId, String employeeName, @Size(max = 80) String department,
                             BigDecimal value, BigDecimal quantity) {}

    /** A product's commission: rate of the sales (qty x unit price); dailyThreshold: units a day before it applies. */
    public record CommissionRate(UUID productId, String sku, String name, BigDecimal unitPrice, BigDecimal rate,
                                 BigDecimal dailyThreshold, boolean active) {}

    /**
     * One variable of the month: an element (amount, or quantity and rate) or a product commission (quantity sold,
     * unit price defaulting to the product's, days for the daily threshold).
     */
    public record Variable(UUID id, UUID employeeId, String employeeName, UUID elementId, String elementCode, UUID productId,
                           String productSku, @Size(max = 120) String label, BigDecimal quantity, BigDecimal rate, BigDecimal amount,
                           BigDecimal days, BigDecimal unitPrice, String source) {}

    /** The result of a spreadsheet import: what was added, or every row refused (nothing added then). */
    public record ImportResult(int added, List<ImportError> errors) {}

    public record ImportError(int row, String message) {}

    /** The accounts of an element or contribution; debit is the expense, credit the amount owed. isDefault: Bento's. */
    public record AccountMapping(String elementCode, String label, String debitAccount, String creditAccount, boolean isDefault) {}

    public record AccountMappingRequest(@Size(max = 40) String elementCode, @Size(max = 20) String debitAccount,
                                        @Size(max = 20) String creditAccount) {}

    /** One row of the breakdown: an employee x element (x their cost center), with the employee and employer shares. */
    public record BreakdownRow(UUID payslipId, UUID employeeId, String employeeName, String department, UUID costCenterId,
                               String costCenterCode, String elementCode, String label, String group, BigDecimal base,
                               BigDecimal quantity, BigDecimal employeeRate, BigDecimal employeeAmount, BigDecimal employerRate,
                               BigDecimal employerAmount, String debitAccount, String creditAccount, String employerCreditAccount) {}

    /** GET /payroll-calcs/{id}/breakdown. */
    public record Breakdown(UUID calcRunId, String period, String status, UUID entryId, List<BreakdownRow> rows) {}

    /**
     * POST /payroll-simulations/calculate. GROSS_TO_NET: amount is the monthly base salary; NET_TO_GROSS: the net pay
     * wanted. Allowances added to net (transport...) and CIMR rates are optional.
     */
    public record SimulationInput(String direction, BigDecimal amount, String maritalStatus, Integer dependents,
                                  Integer seniorityYears, BigDecimal transport, BigDecimal meal, BigDecimal travel,
                                  BigDecimal otherTaxable, BigDecimal cimrEmployeeRate, BigDecimal cimrEmployerRate,
                                  BigDecimal homeLoanInterest, BigDecimal voluntaryPension, String date) {}

    public record SimulationResult(BigDecimal baseSalary, BigDecimal gross, BigDecimal nonTaxable, BigDecimal employeeContributions,
                                   BigDecimal ir, BigDecimal netPay, BigDecimal employerContributions, BigDecimal monthlyCost,
                                   BigDecimal annualCost, List<PayrollDtos.PayslipLine> lines, List<String> missing) {}

    public record SimulationRequest(@Size(max = 120) String name, @Valid SimulationInput input) {}

    public record Simulation(UUID id, String name, String direction, SimulationInput input, SimulationResult result, String byName,
                             Instant createdAt) {}
}
