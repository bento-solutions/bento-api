package com.bento.crm.payroll;

import jakarta.validation.constraints.Size;

import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** An employee's diplomas and certifications, and the organization's lists of schools, levels and specialties. */
public final class QualificationDtos {

    private QualificationDtos() {}

    /** RECRUITMENT: the reason for recruitment; PERSONAL; COMPANY: financed by the company. */
    public static final Set<String> CATEGORIES = Set.of("RECRUITMENT", "PERSONAL", "COMPANY");
    public static final Set<String> LISTS = Set.of("SCHOOL", "LEVEL", "SPECIALTY");

    /** obtainedYear: when only the year is known; ignored when obtainedOn is given. documentId: a proof in the employee's documents. */
    public record QualificationRequest(@Size(max = 200) String title, @Size(max = 200) String school, @Size(max = 200) String level,
                                       @Size(max = 200) String specialty, LocalDate obtainedOn, Integer obtainedYear,
                                       @Size(max = 80) String mention, @Size(max = 1000) String comment, String category,
                                       UUID documentId) {}

    public record Qualification(UUID id, String title, String school, String level, String specialty, LocalDate obtainedOn,
                                Integer obtainedYear, String mention, String comment, String category, UUID documentId,
                                String documentTitle) {}

    public record Reference(UUID id, String label) {}

    public record Lists(List<Reference> schools, List<Reference> levels, List<Reference> specialties) {}

    /** kind is read on creation only. */
    public record ReferenceRequest(String kind, @Size(max = 200) String label) {}
}
