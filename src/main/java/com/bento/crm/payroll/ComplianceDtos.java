package com.bento.crm.payroll;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * HR step 7: the month's compliance report. Bento never blocks on these: it lists what the law asks and what the
 * company's data says, with the legal reference, so HR can correct before the payroll is validated.
 */
public final class ComplianceDtos {

    private ComplianceDtos() {
    }

    /** The kinds of check, in the order the screen shows them. */
    public static final List<String> KINDS = List.of("SMIG", "OVERTIME_YEAR", "WORK_DAY", "LEAVE_BALANCE", "PAYSLIP_EMPLOYER",
            "PAYSLIP_EMPLOYEE", "CANDIDATE_RETENTION", "PARAMETER");

    /**
     * One finding. severity: ERROR (against the law as Bento reads it), WARNING (close to a limit, or to look at),
     * INFO (a reference Bento cannot check yet). code: the finding within its kind (BELOW, ABOVE_MAX, NEEDS_CONSULTATION,
     * NEAR_QUOTA, OVER_DAY_MAX, NEGATIVE, MISSING, NOT_CONFIRMED). value and limit: the figures compared (MAD or hours), when there are any.
     * fields: the missing pieces of a mandatory mention. ref: the legal reference.
     */
    public record Check(String kind, String code, String severity, UUID employeeId, String employeeName, BigDecimal value,
                        BigDecimal limit, List<String> fields, LocalDate date, String ref) {}

    /** A reference value the checks use, with where it comes from. status: CONFIRMED, A_VERIFIER, CONVENTION, OVERRIDE. */
    public record Reference(String code, BigDecimal value, String unit, String status, String sourceRef, String sourceUrl) {}

    public record Report(String period, LocalDate asOf, int errors, int warnings, int infos, int employees, List<Check> checks,
                         List<Reference> references) {}
}
