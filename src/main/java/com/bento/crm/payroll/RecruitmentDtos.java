package com.bento.crm.payroll;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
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
     * applicationUrl: the public form's address while it takes applications. toReview: applications nobody has moved yet.
     */
    public record Opening(UUID id, String title, UUID orgUnitId, String orgUnitName, List<String> orgUnitPath,
                          UUID hiringManagerId, String hiringManagerName, UUID unitManagerId, String unitManagerName,
                          UUID gradeId, String gradeCode, String gradeName, HrDtos.Bracket bracket, String bracketStatus,
                          String contractType, int positions, int hired, String education, String experience, String skills,
                          String languages, String description, UUID descriptionFileId, String descriptionFileName,
                          BigDecimal weeklyHours, String timeBasis, String schedule, String workMode, Integer remoteDays,
                          String status, LocalDate openedOn, LocalDate targetStart, BigDecimal plannedSalary, UUID simulationId,
                          String simulationName, Cost cost, LocalDate closedOn, java.util.Map<String, Integer> counts,
                          boolean canEdit, Instant createdAt, String applicationUrl, int toReview) {}

    public record CandidateRequest(@Size(max = 80) String firstName, @Size(max = 80) String lastName,
                                   @Email @Size(max = 255) String email, @Size(max = 40) String phone,
                                   @Size(max = 120) String source, BigDecimal expectedSalary, BigDecimal offeredSalary,
                                   Instant interviewAt, @Valid Profile profile) {}

    // ── What a CV says ──

    public record Experience(@Size(max = 160) String title, @Size(max = 160) String company, @Size(max = 40) String start,
                             @Size(max = 40) String end, @Size(max = 1000) String description) {}

    public record Education(@Size(max = 200) String degree, @Size(max = 200) String school, @Size(max = 40) String year) {}

    /** Null on an update: kept as it is. */
    public record Profile(@Size(max = 120) String city, @Size(max = 160) String currentTitle,
                          @Valid @Size(max = 40) List<Experience> experience, @Valid @Size(max = 20) List<Education> education,
                          @Size(max = 20) List<@Size(max = 80) String> languages,
                          @Size(max = 60) List<@Size(max = 80) String> skills) {}

    /**
     * What was read in a CV, for a person to correct and save: nothing here is stored. status: READ; NOT_SET_UP (no AI on
     * this server); OVER_BUDGET (this month's AI budget is spent); NOT_READABLE (not a PDF, or a scan); FAILED.
     */
    public record CvReading(String status, String firstName, String lastName, String email, String phone, Profile profile) {}

    // ── The public application form ──

    public static final Set<String> QUESTION_KINDS = Set.of("TEXT", "LONG_TEXT", "YES_NO", "NUMBER", "DATE", "CHOICE");
    /** Those of the employee's documents a candidate can be asked for. */
    public static final Set<String> PROOF_KINDS = Set.of("CIN", "RIB", "DIPLOMA", "CERTIFICATE", "OTHER");

    public record Question(UUID id, @Size(max = 300) String label, String kind,
                           @Size(max = 20) List<@Size(max = 160) String> options, boolean required) {}

    public record ProofDocument(UUID id, @Size(max = 160) String label, String kind, boolean required) {}

    /** url: null while the form takes no applications. closed: HR closed the link by hand. */
    public record ApplicationForm(String url, boolean closed, List<Question> questions, List<ProofDocument> documents) {}

    public record ApplicationFormRequest(@Valid @Size(max = 30) List<Question> questions,
                                         @Valid @Size(max = 9) List<ProofDocument> documents) {}

    /** One text per language; a blank one goes back to Bento's default. */
    public record ConsentRequest(@Size(max = 5000) String en, @Size(max = 5000) String fr, @Size(max = 5000) String ar) {}

    /** The texts shown. custom: the languages the organization wrote its own text in. */
    public record Consent(String en, String fr, String ar, List<String> custom) {}

    /** What anyone with the link sees: the post itself, and nothing about the organization, its people or the pay. */
    public record PublicOpening(String title, String description, String education, String experience, String skills,
                                String languages, String contractType, String timeBasis, String workMode,
                                List<Question> questions, List<ProofDocument> documents, Consent consent, int maxFileMb,
                                int maxTotalMb) {}

    public record Application(@NotBlank @Size(max = 80) String firstName, @NotBlank @Size(max = 80) String lastName,
                              @NotBlank @Email @Size(max = 255) String email, @NotBlank @Size(max = 40) String phone,
                              @Size(max = 120) String city, boolean consent, String language, Map<UUID, String> answers) {}

    public record Answer(String label, String kind, String answer) {}

    public record CandidateDocument(UUID id, String label, String kind, String fileName, Long size, Instant checkedAt,
                                    String checkedBy) {}

    public record CheckRequest(boolean checked) {}

    public record StageRequest(String stage, @Size(max = 500) String reason) {}

    public record NoteRequest(@Size(max = 2000) String note) {}

    public record Event(UUID id, String kind, String fromStage, String toStage, String note, String byName, Instant at) {}

    /**
     * appliedAt, consentAt: sent through the public form. toReview: such an application nobody has moved yet. duplicate:
     * someone with the same email is already on this opening. answers, documents and events: only on a single candidate,
     * and documents only for HR.
     */
    public record Candidate(UUID id, UUID openingId, String openingTitle, String firstName, String lastName, String email,
                            String phone, String source, UUID cvFileId, String cvFileName, Long cvSize, String stage,
                            Instant stageChangedAt, BigDecimal expectedSalary, BigDecimal offeredSalary, Instant interviewAt,
                            String rejectionReason, UUID employeeId, Instant hiredAt, int notes, Instant createdAt,
                            Profile profile, Instant appliedAt, Instant consentAt, boolean toReview, boolean duplicate,
                            int documentCount, int documentsChecked, List<Answer> answers, List<CandidateDocument> documents,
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
