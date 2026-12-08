package com.bento.crm.payroll;

import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Payroll, step 1: employees and the month's payroll totals (no payroll calculation). */
public final class PayrollDtos {

    private PayrollDtos() {}

    public static final Set<String> CONTRACT_TYPES = Set.of("CDI", "CDD", "ANAPEC", "INTERN", "OTHER");

    public record EmployeeRequest(@Size(max = 80) String firstName, @Size(max = 80) String lastName,
                                  @Size(max = 20) String cin, @Size(max = 20) String cnssNumber,
                                  @Size(max = 120) String jobTitle, @Size(max = 80) String department,
                                  String contractType, LocalDate hireDate, LocalDate exitDate, BigDecimal monthlyGross,
                                  UUID costCenterId, @Size(max = 255) String email, @Size(max = 40) String phone,
                                  @Size(max = 2000) String notes) {}

    /** active: no exit date, or one still ahead. */
    public record Employee(UUID id, String firstName, String lastName, String cin, String cnssNumber, String jobTitle,
                           String department, String contractType, LocalDate hireDate, LocalDate exitDate,
                           BigDecimal monthlyGross, UUID costCenterId, String costCenterCode, String costCenterName,
                           String email, String phone, String notes, boolean active) {}

    public record Allocation(UUID costCenterId, BigDecimal percent) {}

    /** POST / PUT /payroll-runs. date defaults to the period's last day; amounts default to 0 except gross. */
    public record RunRequest(String period, LocalDate date, BigDecimal grossSalaries, BigDecimal employeeSocial,
                             BigDecimal incomeTax, BigDecimal otherDeductions, BigDecimal employerSocial,
                             List<Allocation> costCenterAllocations, @Size(max = 2000) String notes) {}

    /** netPay = gross - employee social - income tax - other deductions. entryId is the OD entry it posted. */
    public record Run(UUID id, String period, LocalDate date, BigDecimal grossSalaries, BigDecimal employeeSocial,
                      BigDecimal incomeTax, BigDecimal otherDeductions, BigDecimal netPay, BigDecimal employerSocial,
                      List<Allocation> costCenterAllocations, String notes, UUID entryId) {}
}
