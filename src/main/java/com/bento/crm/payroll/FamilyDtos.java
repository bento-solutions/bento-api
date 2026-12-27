package com.bento.crm.payroll;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** An employee's family: relatives, marriages, custody, and what follows from them. */
public final class FamilyDtos {

    private FamilyDtos() {}

    public static final Set<String> RELATIONSHIPS = Set.of("SPOUSE", "CHILD", "ADOPTED_CHILD", "OTHER");
    public static final Set<String> WORK_STATUSES = Set.of("WORKING", "NOT_WORKING", "RETIRED");
    public static final Set<String> END_REASONS = Set.of("DIVORCE", "DEATH");
    public static final Set<String> CUSTODY_HOLDERS = Set.of("EMPLOYEE", "OTHER_PARENT", "OTHER");

    /** endedOn and endReason go together; both null while the marriage lasts. */
    public record Marriage(LocalDate startedOn, LocalDate endedOn, String endReason) {}

    /**
     * marriages, workStatus and socialCover: a spouse only. otherParentId, disabled, disabilityApprovedOn and custody*: a
     * child only. atCharge defaults to true for a spouse or child.
     */
    public record RelativeRequest(String relationship, @Size(max = 160) String name, @Size(max = 20) String cin, LocalDate birthDate,
                                  @Size(max = 500) String note, Boolean atCharge, @Valid @Size(max = 10) List<Marriage> marriages,
                                  String workStatus, Boolean socialCover, UUID otherParentId, Boolean disabled,
                                  LocalDate disabilityApprovedOn, String custodyHolder, LocalDate custodyDecidedOn,
                                  Boolean custodyFinal) {}

    /** A relative as recorded. */
    public record Record(UUID id, String relationship, String name, String cin, LocalDate birthDate, String note, boolean atCharge,
                         List<Marriage> marriages, String workStatus, Boolean socialCover, UUID otherParentId, boolean disabled,
                         LocalDate disabilityApprovedOn, String custodyHolder, LocalDate custodyDecidedOn, boolean custodyFinal) {

        boolean spouse() { return "SPOUSE".equals(relationship); }

        boolean child() { return "CHILD".equals(relationship) || "ADOPTED_CHILD".equals(relationship); }

        boolean disabledApproved() { return child() && disabled && disabilityApprovedOn != null; }
    }

    /**
     * Whether someone counts as a dependant for the income tax this month. reason: COUNTED, NEXT_MONTH, NOT_AT_CHARGE,
     * MARRIAGE_ENDED, AGE_LIMIT, LIMIT_UNKNOWN or NOT_COVERED (relatives other than spouse and children).
     */
    public record TaxStatus(boolean counted, String reason) {}

    /**
     * The CNSS family allowance of a child, as information. status: ELIGIBLE; HELD (divorced, no final custody decision:
     * it accumulates); STOPPED (age limit passed); TO_CONFIRM (the age rule has no confirmed value). payee: who receives it
     * once nothing holds it. heldMonths / heldAmount: accumulated since the divorce; released once the decision is final.
     * endsOn: the day the age limit is reached. An amount is null while the monthly figure is not set for every month.
     */
    public record Allowance(String status, String payee, LocalDate endsOn, boolean forLife, LocalDate heldSince, int heldMonths,
                            BigDecimal heldAmount, boolean released, BigDecimal monthly) {}

    /** insurance (a current spouse): DECLARE, COVERED_ELSEWHERE (not to declare) or TO_CHECK. */
    public record Relative(UUID id, String relationship, String name, String cin, LocalDate birthDate, Integer age, String note,
                           boolean atCharge, List<Marriage> marriages, String workStatus, Boolean socialCover, boolean currentSpouse,
                           String insurance, UUID otherParentId, String otherParentName, boolean disabled,
                           LocalDate disabilityApprovedOn, String custodyHolder, LocalDate custodyDecidedOn, boolean custodyFinal,
                           TaxStatus tax, Allowance allowance) {}

    /**
     * dependents and maritalStatus: what the employee record and the payroll use this month. *FromFamily: worked out from
     * the records; otherwise the typed value. counted: before the maximum of 6. toConfirm: parameters without a value that
     * the family allowance information needs.
     */
    public record Family(UUID employeeId, String month, String maritalStatus, boolean maritalFromFamily, String typedMaritalStatus,
                         int dependents, boolean dependentsFromFamily, int typedDependents, int counted, int children,
                         int dependentChildren, List<Relative> relatives, List<String> toConfirm) {}
}
