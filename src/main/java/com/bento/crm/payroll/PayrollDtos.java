package com.bento.crm.payroll;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Payroll: employees, the month's payroll totals, and the payroll computed from the employees. */
public final class PayrollDtos {

    private PayrollDtos() {}

    public static final Set<String> CONTRACT_TYPES = Set.of("CDI", "CDD", "ANAPEC", "INTERN", "OTHER");

    public record EmployeeRequest(@Size(max = 80) String firstName, @Size(max = 80) String lastName,
                                  @Size(max = 20) String cin, @Size(max = 20) String cnssNumber,
                                  @Size(max = 120) String jobTitle, @Size(max = 80) String department,
                                  String contractType, LocalDate hireDate, LocalDate exitDate, BigDecimal monthlyGross,
                                  UUID costCenterId, @Size(max = 255) String email, @Size(max = 40) String phone,
                                  @Size(max = 2000) String notes, Integer dependents, String maritalStatus,
                                  LocalDate seniorityDate, @Valid List<AllowanceDto> allowances) {}

    /** active: no exit date, or one still ahead. */
    public record Employee(UUID id, String firstName, String lastName, String cin, String cnssNumber, String jobTitle,
                           String department, String contractType, LocalDate hireDate, LocalDate exitDate,
                           BigDecimal monthlyGross, UUID costCenterId, String costCenterCode, String costCenterName,
                           String email, String phone, String notes, boolean active, int dependents,
                           String maritalStatus, LocalDate seniorityDate, List<AllowanceDto> allowances) {}

    public static final Set<String> MARITAL_STATUSES = Set.of("SINGLE", "MARRIED", "DIVORCED", "WIDOWED");

    /** A recurring monthly allowance of an employee (V58). In a request, allowances replace the list; null keeps it. */
    public record AllowanceDto(UUID id, @Size(max = 120) String label, BigDecimal amount, boolean taxable, boolean cnssSubject) {}

    public record Allocation(UUID costCenterId, BigDecimal percent) {}

    /** POST / PUT /payroll-runs. date defaults to the period's last day; amounts default to 0 except gross. */
    public record RunRequest(String period, LocalDate date, BigDecimal grossSalaries, BigDecimal employeeSocial,
                             BigDecimal incomeTax, BigDecimal otherDeductions, BigDecimal employerSocial,
                             List<Allocation> costCenterAllocations, @Size(max = 2000) String notes) {}

    /** netPay = gross - employee social - income tax - other deductions. entryId is the OD entry it posted. */
    public record Run(UUID id, String period, LocalDate date, BigDecimal grossSalaries, BigDecimal employeeSocial,
                      BigDecimal incomeTax, BigDecimal otherDeductions, BigDecimal netPay, BigDecimal employerSocial,
                      List<Allocation> costCenterAllocations, String notes, UUID entryId) {}

    /**
     * One employee's computed month. employerSocial = cnssEmployer + familyAllowances + trainingTax + amoEmployer.
     * note: CHECK_EXEMPTION for insertion contracts and interns, which may be exempt.
     */
    public record Payslip(UUID employeeId, String name, String contractType, int dependents, int daysEmployed, int daysInMonth,
                          BigDecimal gross, BigDecimal cnssEmployee, BigDecimal amoEmployee, BigDecimal professionalExpenses,
                          BigDecimal netTaxable, BigDecimal incomeTaxBeforeFamily, BigDecimal familyReduction,
                          BigDecimal incomeTax, BigDecimal netPay, BigDecimal cnssEmployer, BigDecimal familyAllowances,
                          BigDecimal trainingTax, BigDecimal amoEmployer, BigDecimal employerSocial, UUID costCenterId,
                          String note) {}

    /** GET /payroll-runs/compute: the payslips and the totals a RunRequest takes. rulesYear: the rates used. */
    public record Computation(String period, int rulesYear, List<Payslip> payslips, BigDecimal grossSalaries,
                              BigDecimal employeeSocial, BigDecimal incomeTax, BigDecimal netPay, BigDecimal employerSocial,
                              List<Allocation> costCenterAllocations) {}

    // ── Payroll engine (V58): parameters, settings, calculated runs and payslips ──

    public record Parameter(String code, BigDecimal value, String unit, LocalDate effectiveFrom, LocalDate effectiveTo,
                            String sourceRef, String sourceUrl, String status, String notes) {}

    public record ScaleRow(String scale, int position, BigDecimal lowerBound, BigDecimal upperBound, BigDecimal rate,
                           LocalDate effectiveFrom, String sourceRef, String sourceUrl, String status, String notes) {}

    /** GET /payroll-parameters: what is in force on the date, NULL values being [À VÉRIFIER]. */
    public record ParameterSheet(LocalDate date, List<Parameter> parameters, List<ScaleRow> scales) {}

    public static final Set<String> MODES = Set.of("MANUAL", "CALCULATED");

    /** GET / PUT /payroll-settings. MANUAL: totals typed from a provider (as before); CALCULATED: Bento calculates. */
    public record Settings(String mode) {}

    /** POST /payroll-calcs. paymentDate defaults to the period's last day. */
    public record CalcRunRequest(String period, LocalDate paymentDate) {}

    /** A one-off input of the month for an employee: quantity for hours and leave days, amount otherwise. */
    public record Item(UUID employeeId, String kind, @Size(max = 120) String label, BigDecimal quantity, BigDecimal amount) {}

    public record PayslipLine(int position, String code, String label, String section, BigDecimal base, BigDecimal rate,
                              BigDecimal quantity, BigDecimal amount, String parameterCode) {}

    /** One employee's calculated month; the employee fields are as they were when it was calculated. */
    public record CalcPayslip(UUID id, UUID employeeId, String employeeName, String cin, String cnssNumber, String jobTitle,
                              String maritalStatus, int dependents, LocalDate hireDate, String contractType, UUID costCenterId,
                              BigDecimal baseSalary, int daysWorked, int daysInMonth, int seniorityYears, BigDecimal seniorityRate,
                              BigDecimal gross, BigDecimal grossCnss, BigDecimal cnssEmployee, BigDecimal amoEmployee,
                              BigDecimal proExpenses, BigDecimal netTaxable, BigDecimal irBeforeFamily, BigDecimal familyDeduction,
                              BigDecimal ir, BigDecimal nonTaxable, BigDecimal advances, BigDecimal netPay, BigDecimal cnssEmployer,
                              BigDecimal amoEmployer, BigDecimal familyAllowance, BigDecimal trainingTax, BigDecimal employerTotal,
                              List<String> warnings, List<PayslipLine> lines) {}

    /**
     * A month calculated in Bento. grossSalaries: taxable gross plus non-taxable allowances (6171); the totals are
     * those the payroll run takes on validation. payrollRunId / entryId: the run and the entry it posted.
     */
    public record CalcRun(UUID id, String period, String status, LocalDate paymentDate, java.time.Instant calculatedAt,
                          java.time.Instant validatedAt, UUID payrollRunId, UUID entryId, int employees, BigDecimal grossSalaries,
                          BigDecimal employeeSocial, BigDecimal incomeTax, BigDecimal advances, BigDecimal netPay,
                          BigDecimal employerSocial, List<CalcPayslip> payslips, List<Item> items) {}
}
