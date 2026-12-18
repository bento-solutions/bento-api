package com.bento.crm.payroll;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** HR plan step 6: openings, their candidates, and Hire. */
public final class RecruitmentDtos {

    private RecruitmentDtos() {}

    public static final List<String> OPENING_STATUSES = List.of("DRAFT", "OPEN", "ON_HOLD", "FILLED", "CLOSED");
    /** In pipeline order; HIRED is reached only through Hire. */
    public static final List<String> STAGES = List.of("RECEIVED", "SCREENING", "INTERVIEW", "OFFER", "HIRED", "REJECTED");
    public static final Set<String> TIME_BASES = Set.of("FULL_TIME", "PART_TIME");
    public static final Set<String> SCHEDULES = Set.of("DAY", "SHIFT", "NIGHT");

    public record OpeningRequest(@Size(max = 160) String title, UUID orgUnitId, UUID hiringManagerId, UUID gradeId,
                                 String contractType, @Min(1) @Max(500) Integer positions,
                                 @Size(max = 300) String education, @Size(max = 300) String experience,
                                 @Size(max = 1000) String skills, @Size(max = 300) String languages,
                                 @Size(max = 20000) String description, BigDecimal weeklyHours, String timeBasis, String schedule,
                                 String workMode, Integer remoteDays, LocalDate openedOn, LocalDate targetStart,
                                 BigDecimal plannedSalary, UUID simulationId) {}

    public record StatusRequest(String status) {}

    /** The planned salary at the organization's payroll rates: what it costs the company. missing: rates to verify. */
    public record Cost(BigDecimal netPay, BigDecimal employerContributions, BigDecimal monthlyCost, BigDecimal annualCost,
                       List<String> missing) {}

    /**
     * An opening as read. bracket: the grade's bracket in force; bracketStatus: where the planned salary sits (INSIDE,
     * BELOW, ABOVE, NO_BRACKET). counts: candidates per stage. canEdit: the reader may change the opening (HR).
     */
    public record Opening(UUID id, String title, UUID orgUnitId, String orgUnitName, List<String> orgUnitPath,
                          UUID hiringManagerId, String hiringManagerName, UUID unitManagerId, String unitManagerName,
                          UUID gradeId, String gradeCode, String gradeName, HrDtos.Bracket bracket, String bracketStatus,
                          String contractType, int positions, int hired, String education, String experience, String skills,
                          String languages, String description, UUID descriptionFileId, String descriptionFileName,
                          BigDecimal weeklyHours, String timeBasis, String schedule, String workMode, Integer remoteDays,
                          String status, LocalDate openedOn, LocalDate targetStart, BigDecimal plannedSalary, UUID simulationId,
                          String simulationName, Cost cost, LocalDate closedOn, java.util.Map<String, Integer> counts,
                          boolean canEdit, Instant createdAt) {}

    public record CandidateRequest(@Size(max = 80) String firstName, @Size(max = 80) String lastName,
                                   @Email @Size(max = 255) String email, @Size(max = 40) String phone,
                                   @Size(max = 120) String source, BigDecimal expectedSalary, BigDecimal offeredSalary,
                                   Instant interviewAt) {}

    public record StageRequest(String stage, @Size(max = 500) String reason) {}

    public record NoteRequest(@Size(max = 2000) String note) {}

    public record Event(UUID id, String kind, String fromStage, String toStage, String note, String byName, Instant at) {}

    public record Candidate(UUID id, UUID openingId, String openingTitle, String firstName, String lastName, String email,
                            String phone, String source, UUID cvFileId, String cvFileName, Long cvSize, String stage,
                            Instant stageChangedAt, BigDecimal expectedSalary, BigDecimal offeredSalary, Instant interviewAt,
                            String rejectionReason, UUID employeeId, Instant hiredAt, int notes, Instant createdAt,
                            List<Event> events) {}

    /**
     * Hire: what the opening does not know. salary: defaults to the offer, then the planned salary.
     * bracketReason: needed when the salary is outside the grade's bracket. invite: also send a Bento account invitation
     * to the candidate's email.
     */
    public record HireRequest(LocalDate hireDate, @Size(max = 20) String cin, BigDecimal salary,
                              @Size(max = 500) String bracketReason, Boolean invite, String language) {}

    public record HireResult(Candidate candidate, UUID employeeId, String employeeName, String openingStatus, boolean invited,
                             String inviteError) {}

    /** HR sees every opening; a hiring manager only theirs. */
    public record Overview(int openOpenings, int activeCandidates, int interviews, int offers, int hiredThisYear,
                           boolean hr, boolean canWrite) {}

    // ── Step 7: candidates' data is not kept longer than needed (loi 09-08) ──

    /** A candidate who was not hired and whose last activity is older than the retention period. */
    public record RetentionCandidate(UUID id, String name, String openingTitle, String stage, boolean deleted, boolean hasCv,
                                     LocalDate lastActivity) {}

    /**
     * months: the organization's retention period (CANDIDATE_RETENTION_MONTHS), null while it has none: nothing is
     * purged then. status: CONFIRMED, A_VERIFIER or ORGANIZATION. cutoff: last activity before this date is due.
     */
    public record Retention(BigDecimal months, String status, String sourceRef, String sourceUrl, LocalDate cutoff, int purged,
                            List<RetentionCandidate> due) {}

    public record PurgeResult(int purged, int files, Retention retention) {}
}
