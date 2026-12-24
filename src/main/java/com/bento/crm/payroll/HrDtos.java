package com.bento.crm.payroll;

import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** HR plan step 2: the full employee profile, the org chart, grades and brackets, the promotion grid, careers. */
public final class HrDtos {

    private HrDtos() {}

    public static final Set<String> WORK_MODES = Set.of("ONSITE", "REMOTE", "HYBRID");
    public static final Set<String> HOUSING = Set.of("NONE", "FREE", "BENEFIT", "ALLOWANCE");
    public static final Set<String> RAISE_TYPES = Set.of("AMOUNT", "PERCENT");

    // ── Profile ──

    /**
     * The profile part of an employee request; null keeps it as it is. bracketOverrideReason: why a salary outside the
     * grade's bracket is kept. changeNote: a note for the career history when the grade or salary changes.
     */
    public record ProfileRequest(@Size(max = 300) String address, @Size(max = 24) String rib, @Size(max = 80) String bankName,
                                 BigDecimal weeklyHours, @Size(max = 120) String insuranceProvider,
                                 @Size(max = 60) String insuranceNumber, UUID gradeId, UUID orgUnitId, String workMode,
                                 Integer remoteDays, String housing, BigDecimal housingAmount,
                                 @Size(max = 500) String bracketOverrideReason, @Size(max = 500) String changeNote,
                                 String timeBasis, String schedule) {}

    /**
     * The profile as read. manager: the unit's manager (the parent unit's when the employee manages their own unit).
     * bracketPosition: where the salary sits in the grade's bracket, 0 at the minimum and 100 at the maximum.
     * bracketStatus: INSIDE, BELOW, ABOVE or NO_BRACKET. plannedPromotion: a promotion not applied yet.
     */
    public record Profile(String address, String rib, String bankName, BigDecimal weeklyHours, String insuranceProvider,
                          String insuranceNumber, UUID gradeId, String gradeCode, String gradeName, UUID orgUnitId,
                          String orgUnitName, List<String> orgUnitPath, UUID managerId, String managerName, String workMode,
                          Integer remoteDays, String housing, BigDecimal housingAmount, Bracket bracket,
                          BigDecimal bracketPosition, String bracketStatus, CareerEvent plannedPromotion,
                          String timeBasis, String schedule) {

        /** For the employee list: no bank details, home address or insurance number (only the single employee has them). */
        public Profile withoutPrivateDetails() {
            return new Profile(null, null, null, weeklyHours, insuranceProvider, null, gradeId, gradeCode, gradeName, orgUnitId,
                    orgUnitName, orgUnitPath, managerId, managerName, workMode, remoteDays, housing, housingAmount, bracket,
                    bracketPosition, bracketStatus, plannedPromotion, timeBasis, schedule);
        }
    }

    // ── Org chart ──

    public record OrgUnitRequest(UUID parentId, @Size(max = 120) String name, UUID costCenterId, UUID managerEmployeeId,
                                 Integer position) {}

    /** costCenter*: the unit's own; postsTo*: where its payroll posts (its own or the nearest parent's). */
    public record OrgUnit(UUID id, UUID parentId, int level, String name, UUID costCenterId, String costCenterCode,
                          String costCenterName, String postsToCode, String postsToName, UUID managerEmployeeId,
                          String managerName, int headcount, int position) {}

    // ── Grades ──

    public record GradeRequest(@Size(max = 20) String code, @Size(max = 120) String name, Integer rank, Boolean active) {}

    /** mid defaults to halfway between min and max. */
    public record BracketRequest(LocalDate effectiveFrom, BigDecimal min, BigDecimal mid, BigDecimal max) {}

    public record Bracket(UUID id, LocalDate effectiveFrom, BigDecimal min, BigDecimal mid, BigDecimal max) {}

    /** bracket: the one in force today; brackets: every dated bracket, newest first. */
    public record Grade(UUID id, String code, String name, int rank, boolean active, Bracket bracket, List<Bracket> brackets,
                        int headcount) {}

    // ── Promotion grid ──

    /** raiseValue: an amount in MAD, or a rate (0.08 for 8 %). */
    public record RuleRequest(UUID fromGradeId, UUID toGradeId, String raiseType, BigDecimal raiseValue, Integer minMonthsInGrade,
                              Boolean active) {}

    public record Rule(UUID id, UUID fromGradeId, String fromGradeCode, String fromGradeName, UUID toGradeId, String toGradeCode,
                       String toGradeName, String raiseType, BigDecimal raiseValue, int minMonthsInGrade, boolean active) {}

    // ── Careers ──

    /** decidedOn defaults to today. overrideReason: required when the grid's condition or the new bracket is not met. */
    public record PromotionRequest(UUID employeeId, UUID toGradeId, LocalDate decidedOn, @Size(max = 500) String overrideReason,
                                   @Size(max = 500) String note) {}

    /**
     * A step of an employee's career. warnings (a preview only): CONDITION (time in grade below the grid's minimum),
     * ABOVE_BRACKET, BELOW_BRACKET. cancellable: a promotion whose month's payroll is not validated yet.
     */
    public record CareerEvent(UUID id, UUID employeeId, String employeeName, String kind, String status, UUID gradeBeforeId,
                              String gradeBeforeCode, UUID gradeAfterId, String gradeAfterCode, String gradeAfterName,
                              BigDecimal salaryBefore, BigDecimal salaryAfter, LocalDate decidedOn, LocalDate effectiveDate,
                              boolean raisedToMinimum, String overrideReason, String note, String decidedByName,
                              boolean cancellable, Integer monthsInGrade, List<String> warnings) {}

    /** The pay-bracket report: one row per employee with a grade. position: 0 at the minimum, 100 at the maximum. */
    public record BracketRow(UUID employeeId, String name, String jobTitle, UUID gradeId, String gradeCode, String gradeName,
                             int gradeRank, String orgUnitName, BigDecimal salary, BigDecimal min, BigDecimal mid, BigDecimal max,
                             BigDecimal position, BigDecimal compaRatio, String status) {}

    // ── Payroll history ──

    public record HistoryLine(String code, String label, String group, BigDecimal amount) {}

    public record HistoryMonth(String period, String status, BigDecimal gross, BigDecimal employeeContributions, BigDecimal incomeTax,
                               BigDecimal netPay, BigDecimal employerTotal, List<HistoryLine> lines) {}

    /** ytd: the year's totals of the months listed; ytdLines: per element. */
    public record PayrollHistory(int year, List<HistoryMonth> months, HistoryMonth ytd, List<HistoryLine> ytdLines) {}
}
