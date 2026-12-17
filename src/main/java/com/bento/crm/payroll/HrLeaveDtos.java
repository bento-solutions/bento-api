package com.bento.crm.payroll;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** HR plan step 3: documents, leave, balances and sick leave. */
public final class HrLeaveDtos {

    private HrLeaveDtos() {}

    // ── Settings ──

    /** rules: the leave values in force (payroll parameters), null when not confirmed. */
    public record Settings(List<String> workingDays, boolean waitingDaysPaid, boolean sickSalaryMaintained, List<Holiday> holidays,
                           Rules rules) {}

    public record Rules(BigDecimal daysPerMonth, BigDecimal eligibilityMonths, BigDecimal seniorityDays, BigDecimal seniorityYears,
                        BigDecimal annualMax, BigDecimal sickWaitingDays, BigDecimal cnssNoticeDays, BigDecimal certificateAfterDays) {}

    public record SettingsRequest(@NotEmpty List<String> workingDays, boolean waitingDaysPaid, boolean sickSalaryMaintained) {}

    public record Holiday(UUID id, LocalDate day, String name) {}

    public record HolidayRequest(@NotNull LocalDate day, @NotBlank @Size(max = 120) String name) {}

    // ── Leave types ──

    public record LeaveType(UUID id, String code, String name, String kind, String paidBy, boolean usesBalance, BigDecimal maxDays,
                            String sourceRef, boolean system, boolean active, int position) {}

    public record LeaveTypeRequest(@NotBlank @Size(max = 30) String code, @NotBlank @Size(max = 120) String name,
                                   @NotBlank String kind, @NotBlank String paidBy, boolean usesBalance, BigDecimal maxDays,
                                   Boolean active) {}

    // ── Requests ──

    /** approve: HR records an approved leave at once. overrideReason: to go beyond the balance or the type's days. */
    public record LeaveRequestBody(@NotNull UUID employeeId, @NotNull UUID typeId, @NotNull LocalDate startDate,
                                   @NotNull LocalDate endDate, @Size(max = 500) String reason, Boolean approve,
                                   @Size(max = 500) String overrideReason) {}

    /**
     * What a request would count and do. warnings: BALANCE (more than the balance), NOT_ELIGIBLE (right not open yet),
     * MAX_DAYS (beyond the days the type allows); each needs a reason to approve. NO_DAYS: no working day in it.
     */
    public record Preview(int days, int calendarDays, BigDecimal balanceBefore, BigDecimal balanceAfter, List<String> warnings,
                          String managerName) {}

    public record LeaveRequest(UUID id, UUID employeeId, String employeeName, String unitName, String managerName, UUID typeId,
                               String typeCode, String typeName, String typeKind, String paidBy, boolean usesBalance,
                               LocalDate startDate, LocalDate endDate, BigDecimal days, String status, String reason,
                               String overrideReason, Instant requestedAt, String requestedByName, String decidedByName,
                               Instant decidedAt, String decisionNote, boolean locked) {}

    public record Decision(@Size(max = 500) String note, @Size(max = 500) String overrideReason) {}

    // ── Balances ──

    /**
     * Paid leave on a date: opening + accrued + adjustments − taken − planned. accrualFrom: the hire date, or the
     * opening balance's date. taken: approved days up to the date; planned: approved days after it.
     */
    public record Balance(UUID employeeId, String employeeName, LocalDate hireDate, LocalDate accrualFrom, BigDecimal opening,
                         BigDecimal accrued, BigDecimal adjustments, BigDecimal taken, BigDecimal planned, BigDecimal balance,
                         BigDecimal annualRight, boolean eligible, int pendingDays) {}

    public record Adjustment(UUID id, UUID employeeId, String kind, LocalDate onDate, BigDecimal days, String reason,
                             String createdByName, Instant createdAt) {}

    public record AdjustmentRequest(@NotNull UUID employeeId, @NotBlank String kind, @NotNull LocalDate onDate,
                                    @NotNull BigDecimal days, @NotBlank @Size(max = 500) String reason) {}

    public record BalanceDetail(Balance balance, List<Adjustment> adjustments, List<LeaveRequest> requests) {}

    // ── Sick leave ──

    public record SickLeaveRequest(@NotNull UUID employeeId, @NotNull LocalDate startDate, @NotNull LocalDate endDate,
                                   UUID extendsId, @Size(max = 160) String doctor, LocalDate certificateReceivedOn,
                                   LocalDate cnssFiledOn, UUID documentId, @Size(max = 500) String note) {}

    /**
     * A sick leave. sicknessStart: the first day of the sickness (an extension's chain). waitingDays and cnssDays split
     * its days. warnings: CERTIFICATE_MISSING (more than 4 days, no certificate), CNSS_TO_FILE, CNSS_LATE, OVER_52_WEEKS.
     */
    public record SickLeave(UUID id, UUID employeeId, String employeeName, LocalDate startDate, LocalDate endDate, UUID extendsId,
                            LocalDate sicknessStart, int days, int waitingDays, int cnssDays, boolean waitingDaysPaid,
                            boolean salaryMaintained, String doctor, LocalDate certificateReceivedOn, LocalDate cnssFiledOn,
                            LocalDate cnssDeadline, UUID documentId, String documentTitle, String status, String note,
                            boolean locked, List<String> warnings) {}

    // ── Calendar ──

    public record Calendar(String month, List<CalendarDay> days, List<CalendarRow> rows) {}

    public record CalendarDay(LocalDate date, boolean working, String holiday) {}

    public record CalendarRow(UUID employeeId, String name, String unitName, List<CalendarEntry> entries) {}

    /** kind LEAVE or SICK; code: the leave type's code (SICK for sick leave). */
    public record CalendarEntry(UUID id, String kind, String code, String label, String status, LocalDate from, LocalDate to) {}

    // ── Documents ──

    /** expiry: EXPIRED, SOON (within 30 days) or null. */
    public record Document(UUID id, UUID employeeId, String employeeName, UUID fileId, String fileName, Long sizeBytes,
                           String contentType, String kind, String title, LocalDate issuedOn, LocalDate expiresOn, String note,
                           String uploadedByName, Instant createdAt, String expiry) {}

    public record DocumentUpdate(@NotBlank String kind, @NotBlank @Size(max = 160) String title, LocalDate issuedOn,
                                 LocalDate expiresOn, @Size(max = 500) String note) {}

    // ── Summary ──

    public record Summary(int pending, int absentToday, int sickActive, int documentsExpiring, int cnssToFile) {}

    /**
     * What the payroll month reads for one employee: the days to take off the gross and what the payslip shows. The sick
     * days split into waiting days the employer pays, waiting days not paid, and days from the 4th the CNSS indemnifies
     * (the employer may keep paying the salary on those too).
     */
    /** payoutDays: for an employee leaving this month, the paid leave owed (art. 251-252), proposed for HR to review; else null. */
    public record PayrollMonth(List<PayrollEngine.Item> items, int daysPresent, BigDecimal paidLeaveDays, BigDecimal paidLeaveBalance,
                               int sickDaysEmployer, int sickDaysCnss, int sickDaysUnpaid, BigDecimal otherAbsenceDays,
                               BigDecimal payoutDays) {}
}
