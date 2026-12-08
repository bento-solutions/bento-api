package com.bento.crm.payroll;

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
                                  @Size(max = 2000) String notes, Integer dependents) {}

    /** active: no exit date, or one still ahead. */
    public record Employee(UUID id, String firstName, String lastName, String cin, String cnssNumber, String jobTitle,
                           String department, String contractType, LocalDate hireDate, LocalDate exitDate,
                           BigDecimal monthlyGross, UUID costCenterId, String costCenterCode, String costCenterName,
                           String email, String phone, String notes, boolean active, int dependents) {}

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
}
