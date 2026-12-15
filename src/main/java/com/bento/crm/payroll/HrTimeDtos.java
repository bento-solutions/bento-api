package com.bento.crm.payroll;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** HR plan step 4: Pointage, Validation, the HR time confirmation and the employees' Bento accounts. */
public final class HrTimeDtos {

    private HrTimeDtos() {}

    // ── Timesheets ──

    public record DayEntry(@NotNull LocalDate date, BigDecimal hours, BigDecimal overtime25, BigDecimal overtime50,
                           BigDecimal overtime100, @Size(max = 300) String overtimeReason, @Size(max = 300) String note) {}

    /** What the day already is: a rest day, a public holiday, a leave or a sick leave, a day of a confirmed month. */
    public record DayInfo(LocalDate date, boolean working, String holiday, String leave, boolean sick, boolean locked) {}

    /**
     * A week. id null: nothing saved yet. editable: the viewer may change it now (their own DRAFT or RETURNED week, no
     * day in a confirmed month). expectedHours: the employee's weekly hours from their profile.
     */
    /*
     * Hours typed on a day of approved leave or sick leave stay on the timesheet but are not worked time: they count in
     * no total and no overtime (HR month, payroll). notCountedHours: those hours (normal and overtime) of the week.
     */
    public record Timesheet(UUID id, UUID employeeId, String employeeName, LocalDate weekStart, String status, List<DayEntry> days,
                            List<DayInfo> calendar, BigDecimal hours, BigDecimal overtime25, BigDecimal overtime50,
                            BigDecimal overtime100, BigDecimal expectedHours, Instant submittedAt, String decidedByName,
                            Instant decidedAt, String decisionNote, boolean editable, BigDecimal notCountedHours) {}

    public record WeekRequest(@NotNull @Size(max = 7) List<@Valid DayEntry> days) {}

    public record Decision(@Size(max = 500) String note) {}

    // ── Pointage: the employee's own space ──

    /** manager: someone in Hierarchies reports to them (they get Validation). */
    public record Me(UUID employeeId, String name, String jobTitle, String unitName, String gradeCode, String gradeName,
                     String managerName, BigDecimal weeklyHours, LocalDate hireDate, boolean manager, int teamSize,
                     List<HrDtos.CareerEvent> career) {}

    public record MyLeave(HrLeaveDtos.BalanceDetail balance, List<HrLeaveDtos.LeaveType> types) {}

    public record MyLeaveRequest(@NotNull UUID typeId, @NotNull LocalDate startDate, @NotNull LocalDate endDate,
                                 @Size(max = 500) String reason) {}

    /** A payslip of a month whose payroll HR has confirmed. */
    public record MyPayslip(UUID runId, UUID payslipId, String period, BigDecimal gross, BigDecimal netPay, Instant validatedAt) {}

    // ── Validation: the manager's team ──

    public record TeamMember(UUID employeeId, String name, String jobTitle, String unitName, boolean hasAccount) {}

    /** status MISSING: nothing saved for the week. */
    public record TeamRow(UUID employeeId, String name, UUID timesheetId, String status, BigDecimal hours, BigDecimal overtime25,
                          BigDecimal overtime50, BigDecimal overtime100, BigDecimal expectedHours, Instant submittedAt,
                          BigDecimal notCountedHours) {}

    public record TeamWeek(LocalDate weekStart, List<TeamRow> rows) {}

    public record TeamLeave(List<HrLeaveDtos.LeaveRequest> pending, HrLeaveDtos.Calendar calendar) {}

    public record TeamAbsence(@NotNull UUID employeeId, @NotNull UUID typeId, @NotNull LocalDate startDate, @NotNull LocalDate endDate,
                              @Size(max = 500) String reason, @Size(max = 500) String overrideReason) {}

    // ── HR: the month's time ──

    /**
     * weeks*: the employee's weeks touching the month by status. overtime*: validated hours of the month (what payroll
     * takes once confirmed). pendingOvertime: overtime in weeks not validated (not paid). yearOvertime: validated hours
     * of the year to the month's end; overLimit when the annual limit is known and passed.
     */
    public record MonthRow(UUID employeeId, String name, String managerName, int weeksValidated, int weeksSubmitted, int weeksOpen,
                           int weeksMissing, BigDecimal overtime25, BigDecimal overtime50, BigDecimal overtime100,
                           BigDecimal pendingOvertime, BigDecimal yearOvertime, boolean overLimit) {}

    /** annualLimit: null while the limit is not confirmed from an official text. */
    public record TimeMonth(String period, boolean confirmed, String confirmedByName, Instant confirmedAt, boolean payrollValidated,
                            BigDecimal annualLimit, List<MonthRow> rows) {}

    // ── Accounts ──

    /** status: NONE, INVITED (invitation sent, not accepted yet), ACTIVE (signs in with userId). */
    public record Account(UUID employeeId, String name, String email, String status, UUID userId, String userName, String userEmail,
                          UUID invitationId, String invitationEmail, String jobRole) {}

    public record InviteRequest(@Email @Size(max = 255) String email, String language) {}

    public record LinkRequest(UUID userId) {}
}
