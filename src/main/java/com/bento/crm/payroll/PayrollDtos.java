package com.bento.crm.payroll;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Payroll: employees, the month's payroll totals, and the payroll computed from the employees. */
public final class PayrollDtos {

    private PayrollDtos() {}

    public static final Set<String> CONTRACT_TYPES = Set.of("CDI", "CDD", "ANAPEC", "INTERN", "OTHER");

    /** employeeIds: the employees on screen, in their order (null: all); lang: en, fr or ar, the language of the headers. */
    public record EmployeeExport(@Size(max = 10000) List<UUID> employeeIds, String lang) {}

    public record EmployeeRequest(@Size(max = 80) String firstName, @Size(max = 80) String lastName,
                                  @Size(max = 20) String cin, @Size(max = 20) String cnssNumber,
                                  @Size(max = 120) String jobTitle, @Size(max = 80) String department,
                                  String contractType, LocalDate hireDate, LocalDate exitDate, BigDecimal monthlyGross,
                                  UUID costCenterId, @Size(max = 255) String email, @Size(max = 40) String phone,
                                  @Size(max = 2000) String notes, Integer dependents, String maritalStatus,
                                  LocalDate seniorityDate, @Valid List<AllowanceDto> allowances,
                                  @Size(max = 30) String cimrNumber, BigDecimal cimrEmployeeRate, BigDecimal cimrEmployerRate,
                                  BigDecimal irHomeLoanInterest, BigDecimal irVoluntaryPension,
                                  @Valid HrDtos.ProfileRequest profile) {

        /** Without the HR profile (kept as it is on an update). */
        public EmployeeRequest(String firstName, String lastName, String cin, String cnssNumber, String jobTitle, String department,
                               String contractType, LocalDate hireDate, LocalDate exitDate, BigDecimal monthlyGross,
                               UUID costCenterId, String email, String phone, String notes, Integer dependents, String maritalStatus,
                               LocalDate seniorityDate, List<AllowanceDto> allowances, String cimrNumber, BigDecimal cimrEmployeeRate,
                               BigDecimal cimrEmployerRate, BigDecimal irHomeLoanInterest, BigDecimal irVoluntaryPension) {
            this(firstName, lastName, cin, cnssNumber, jobTitle, department, contractType, hireDate, exitDate, monthlyGross, costCenterId,
                    email, phone, notes, dependents, maritalStatus, seniorityDate, allowances, cimrNumber, cimrEmployeeRate,
                    cimrEmployerRate, irHomeLoanInterest, irVoluntaryPension, null);
        }

        /** Without CIMR and IR deductions (kept as they are on an update). */
        public EmployeeRequest(String firstName, String lastName, String cin, String cnssNumber, String jobTitle, String department,
                               String contractType, LocalDate hireDate, LocalDate exitDate, BigDecimal monthlyGross,
                               UUID costCenterId, String email, String phone, String notes, Integer dependents, String maritalStatus,
                               LocalDate seniorityDate, List<AllowanceDto> allowances) {
            this(firstName, lastName, cin, cnssNumber, jobTitle, department, contractType, hireDate, exitDate, monthlyGross, costCenterId,
                    email, phone, notes, dependents, maritalStatus, seniorityDate, allowances, null, null, null, null, null, null);
        }
    }

    /**
     * active: no exit date, or one still ahead. dependentsFromFamily / maritalFromFamily: worked out from the family records
     * (V77), not typed; a request's own value is then ignored.
     */
    public record Employee(UUID id, String firstName, String lastName, String cin, String cnssNumber, String jobTitle,
                           String department, String contractType, LocalDate hireDate, LocalDate exitDate,
                           BigDecimal monthlyGross, UUID costCenterId, String costCenterCode, String costCenterName,
                           String email, String phone, String notes, boolean active, int dependents,
                           String maritalStatus, LocalDate seniorityDate, List<AllowanceDto> allowances,
                           String cimrNumber, BigDecimal cimrEmployeeRate, BigDecimal cimrEmployerRate,
                           BigDecimal irHomeLoanInterest, BigDecimal irVoluntaryPension, HrDtos.Profile profile,
                           boolean dependentsFromFamily, boolean maritalFromFamily) {}

    public static final Set<String> MARITAL_STATUSES = Set.of("SINGLE", "MARRIED", "DIVORCED", "WIDOWED");

    /** A recurring monthly allowance of an employee (V61). In a request, allowances replace the list; null keeps it. */
    /** inSeniorityBase / inOvertimeBase (art. 353 / art. 202): null takes the default, which follows taxable. */
    public record AllowanceDto(UUID id, @Size(max = 120) String label, BigDecimal amount, boolean taxable, boolean cnssSubject,
                               Boolean inSeniorityBase, Boolean inOvertimeBase) {

        public AllowanceDto(UUID id, String label, BigDecimal amount, boolean taxable, boolean cnssSubject) {
            this(id, label, amount, taxable, cnssSubject, null, null);
        }
    }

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

    // ── Payroll engine (V61): parameters, settings, calculated runs and payslips ──

    /**
     * A parameter in force. When the organization changed it, value and status ("ORGANIZATION") are the organization's,
     * legalValue and legalStatus Bento's legal default, and override says who changed it, when and from which date.
     */
    public record Parameter(String code, BigDecimal value, String unit, LocalDate effectiveFrom, LocalDate effectiveTo,
                            String sourceRef, String sourceUrl, String status, String notes, BigDecimal legalValue,
                            String legalStatus, OverrideInfo override) {

        public Parameter(String code, BigDecimal value, String unit, LocalDate effectiveFrom, LocalDate effectiveTo,
                         String sourceRef, String sourceUrl, String status, String notes) {
            this(code, value, unit, effectiveFrom, effectiveTo, sourceRef, sourceUrl, status, notes, value, status, null);
        }
    }

    public record ScaleRow(String scale, int position, BigDecimal lowerBound, BigDecimal upperBound, BigDecimal rate,
                           LocalDate effectiveFrom, String sourceRef, String sourceUrl, String status, String notes,
                           OverrideInfo override) {

        public ScaleRow(String scale, int position, BigDecimal lowerBound, BigDecimal upperBound, BigDecimal rate,
                        LocalDate effectiveFrom, String sourceRef, String sourceUrl, String status, String notes) {
            this(scale, position, lowerBound, upperBound, rate, effectiveFrom, sourceRef, sourceUrl, status, notes, null);
        }
    }

    /** Who changed a parameter or scale for the organization, from which date, and why. */
    public record OverrideInfo(LocalDate effectiveFrom, String reason, String byName, Instant at) {}

    /** PUT /payroll-settings/parameters/{code}: value null goes back to Bento's legal default from effectiveFrom. */
    public record ParameterOverrideRequest(BigDecimal value, @NotNull LocalDate effectiveFrom, @Size(max = 500) String reason) {}

    public record StepDto(BigDecimal lowerBound, BigDecimal upperBound, BigDecimal rate) {}

    /** PUT /payroll-settings/scales/{scale}: rows null goes back to Bento's legal default from effectiveFrom. */
    public record ScaleOverrideRequest(@Valid List<StepDto> rows, @NotNull LocalDate effectiveFrom, @Size(max = 500) String reason) {}

    /** One change in the audit: kind PARAMETER or SCALE; for a scale the values are the rows. */
    public record OverrideAudit(UUID id, String kind, String code, BigDecimal oldValue, BigDecimal newValue, List<StepDto> oldRows,
                                List<StepDto> newRows, LocalDate effectiveFrom, String reason, String byName, Instant at) {}

    /** GET /payroll-parameters: what is in force on the date, NULL values being [À VÉRIFIER]. */
    public record ParameterSheet(LocalDate date, List<Parameter> parameters, List<ScaleRow> scales) {}

    public static final Set<String> MODES = Set.of("MANUAL", "CALCULATED");

    /** GET / PUT /payroll-settings. MANUAL: totals typed from a provider (as before); CALCULATED: Bento calculates. */
    public record Settings(String mode) {}

    /** POST /payroll-calcs. paymentDate defaults to the period's last day. */
    public record CalcRunRequest(String period, LocalDate paymentDate) {}

    /** A one-off input of the month for an employee: quantity for hours and leave days, amount otherwise. */
    public record Item(UUID employeeId, String kind, @Size(max = 120) String label, BigDecimal quantity, BigDecimal amount) {}

    /** group: ADD_TO_NET, GROSS, CONTRIBUTION or DEDUCT_FROM_NET (null for the subtotals and months before V63). */
    public record PayslipLine(int position, String code, String label, String section, BigDecimal base, BigDecimal rate,
                              BigDecimal quantity, BigDecimal amount, String parameterCode, String group) {}

    /** One employee's calculated month; the employee fields are as they were when it was calculated. */
    public record CalcPayslip(UUID id, UUID employeeId, String employeeName, String cin, String cnssNumber, String jobTitle,
                              String maritalStatus, int dependents, LocalDate hireDate, String contractType, UUID costCenterId,
                              BigDecimal baseSalary, int daysWorked, int daysInMonth, int seniorityYears, BigDecimal seniorityRate,
                              BigDecimal gross, BigDecimal grossCnss, BigDecimal cnssEmployee, BigDecimal amoEmployee,
                              BigDecimal proExpenses, BigDecimal netTaxable, BigDecimal irBeforeFamily, BigDecimal familyDeduction,
                              BigDecimal ir, BigDecimal nonTaxable, BigDecimal advances, BigDecimal netPay, BigDecimal cnssEmployer,
                              BigDecimal amoEmployer, BigDecimal familyAllowance, BigDecimal trainingTax, BigDecimal employerTotal,
                              List<String> warnings, List<PayslipLine> lines, String department, String cimrNumber,
                              BigDecimal cimrEmployee, BigDecimal cimrEmployer, BigDecimal irDeductions,
                              // HR step 3 (null on months calculated before): days present, paid leave taken and left, sick days.
                              Integer daysPresent, BigDecimal paidLeaveDays, BigDecimal paidLeaveBalance, Integer sickDaysEmployer,
                              Integer sickDaysCnss, Integer sickDaysUnpaid, BigDecimal otherAbsenceDays,
                              // Audit (V72): the seniority base of the month (art. 353) and the leave days paid to a leaver.
                              BigDecimal seniorityBase, BigDecimal leavePayoutDays) {}

    /**
     * A month calculated in Bento. grossSalaries: taxable gross plus non-taxable allowances (6171); the totals are
     * those the payroll run takes on validation. payrollRunId / entryId: the run and the entry it posted.
     */
    public record CalcRun(UUID id, String period, String status, LocalDate paymentDate, java.time.Instant calculatedAt,
                          java.time.Instant validatedAt, UUID payrollRunId, UUID entryId, int employees, BigDecimal grossSalaries,
                          BigDecimal employeeSocial, BigDecimal incomeTax, BigDecimal advances, BigDecimal netPay,
                          BigDecimal employerSocial, List<CalcPayslip> payslips, List<Item> items) {}
}
