package com.bento.crm.payroll;

import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * An employee's family and qualifications, under the employee record's own rights: whoever may read the record (HR or
 * payroll) reads them, only HR changes them. API tokens have no access (ApiTokenPaths lists what they may open).
 */
@RestController
@RequiredArgsConstructor
@Tag(name = "HR")
public class EmployeeRecordController {

    private static final String READ = "hasAnyAuthority('HR_READ', 'PAYROLL_READ')";
    private static final String WRITE = "hasAuthority('HR_WRITE')";

    private final FamilyService families;
    private final QualificationService qualifications;

    // ── Family ──

    @GetMapping("/employees/{id}/family")
    @PreAuthorize(READ)
    public FamilyDtos.Family family(@PathVariable UUID id) {
        return families.family(id);
    }

    @PostMapping("/employees/{id}/family")
    @PreAuthorize(WRITE)
    @ResponseStatus(HttpStatus.CREATED)
    public FamilyDtos.Family addRelative(@PathVariable UUID id, @Valid @RequestBody FamilyDtos.RelativeRequest r) {
        return families.save(id, null, r);
    }

    @PutMapping("/employees/{id}/family/{relativeId}")
    @PreAuthorize(WRITE)
    public FamilyDtos.Family updateRelative(@PathVariable UUID id, @PathVariable UUID relativeId,
                                            @Valid @RequestBody FamilyDtos.RelativeRequest r) {
        return families.save(id, relativeId, r);
    }

    /** Returns the family without the relative: the number of dependants may have changed. */
    @DeleteMapping("/employees/{id}/family/{relativeId}")
    @PreAuthorize(WRITE)
    public FamilyDtos.Family removeRelative(@PathVariable UUID id, @PathVariable UUID relativeId) {
        return families.delete(id, relativeId);
    }

    // ── Qualifications ──

    @GetMapping("/employees/{id}/qualifications")
    @PreAuthorize(READ)
    public List<QualificationDtos.Qualification> qualifications(@PathVariable UUID id) {
        return qualifications.list(id);
    }

    @PostMapping("/employees/{id}/qualifications")
    @PreAuthorize(WRITE)
    @ResponseStatus(HttpStatus.CREATED)
    public List<QualificationDtos.Qualification> addQualification(@PathVariable UUID id,
                                                                  @Valid @RequestBody QualificationDtos.QualificationRequest r) {
        return qualifications.save(id, null, r);
    }

    @PutMapping("/employees/{id}/qualifications/{qualificationId}")
    @PreAuthorize(WRITE)
    public List<QualificationDtos.Qualification> updateQualification(@PathVariable UUID id, @PathVariable UUID qualificationId,
                                                                     @Valid @RequestBody QualificationDtos.QualificationRequest r) {
        return qualifications.save(id, qualificationId, r);
    }

    @DeleteMapping("/employees/{id}/qualifications/{qualificationId}")
    @PreAuthorize(WRITE)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void removeQualification(@PathVariable UUID id, @PathVariable UUID qualificationId) {
        qualifications.delete(id, qualificationId);
    }

    @GetMapping("/hr/qualification-lists")
    @PreAuthorize(READ)
    public QualificationDtos.Lists lists() {
        return qualifications.lists();
    }

    @PostMapping("/hr/qualification-lists")
    @PreAuthorize(WRITE)
    @ResponseStatus(HttpStatus.CREATED)
    public QualificationDtos.Lists addReference(@Valid @RequestBody QualificationDtos.ReferenceRequest r) {
        return qualifications.saveReference(null, r);
    }

    @PutMapping("/hr/qualification-lists/{id}")
    @PreAuthorize(WRITE)
    public QualificationDtos.Lists renameReference(@PathVariable UUID id, @Valid @RequestBody QualificationDtos.ReferenceRequest r) {
        return qualifications.saveReference(id, r);
    }

    @DeleteMapping("/hr/qualification-lists/{id}")
    @PreAuthorize(WRITE)
    public QualificationDtos.Lists removeReference(@PathVariable UUID id) {
        return qualifications.deleteReference(id);
    }
}
