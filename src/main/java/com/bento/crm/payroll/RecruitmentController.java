package com.bento.crm.payroll;

import com.bento.crm.drive.controller.FileResponses;
import com.bento.crm.file.model.StoredFile;
import com.bento.crm.payroll.RecruitmentDtos.*;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * HR plan step 6: Recruitment. FOLLOW: HR, or a signed-in employee (the service lets a hiring manager see only their own
 * openings, add notes and move stages). WRITE: openings, candidates, files and Hire, for HR.
 */
@RestController
@RequestMapping("/recruitment")
@RequiredArgsConstructor
@Tag(name = "HR")
public class RecruitmentController {

    private static final String FOLLOW = "hasAnyAuthority('HR_READ', 'SELF_SERVICE')";
    private static final String WRITE = "hasAuthority('HR_WRITE')";

    private final RecruitmentService recruitment;
    private final HrTimeService time;
    private final RecruitmentIntakeService intake;

    @GetMapping
    @PreAuthorize(FOLLOW)
    public Overview overview() { return recruitment.overview(); }

    // ── Openings ──

    @GetMapping("/openings")
    @PreAuthorize(FOLLOW)
    public List<Opening> openings(@RequestParam(required = false) String status) { return recruitment.openings(status); }

    @GetMapping("/openings/{id}")
    @PreAuthorize(FOLLOW)
    public Opening opening(@PathVariable UUID id) { return recruitment.opening(id); }

    @PostMapping("/openings")
    @PreAuthorize(WRITE)
    @ResponseStatus(HttpStatus.CREATED)
    public Opening create(@Valid @RequestBody OpeningRequest r) { return recruitment.saveOpening(null, r); }

    @PutMapping("/openings/{id}")
    @PreAuthorize(WRITE)
    public Opening update(@PathVariable UUID id, @Valid @RequestBody OpeningRequest r) { return recruitment.saveOpening(id, r); }

    @PutMapping("/openings/{id}/status")
    @PreAuthorize(WRITE)
    public Opening status(@PathVariable UUID id, @Valid @RequestBody StatusRequest r) { return recruitment.setStatus(id, r); }

    @DeleteMapping("/openings/{id}")
    @PreAuthorize(WRITE)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable UUID id) { recruitment.deleteOpening(id); }

    @PostMapping(value = "/openings/{id}/description-file", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize(WRITE)
    public Opening uploadDescription(@PathVariable UUID id, @RequestParam("file") MultipartFile file) {
        return recruitment.uploadDescription(id, file);
    }

    @DeleteMapping("/openings/{id}/description-file")
    @PreAuthorize(WRITE)
    public Opening deleteDescription(@PathVariable UUID id) { return recruitment.deleteDescription(id); }

    @GetMapping("/openings/{id}/description-file")
    @PreAuthorize(FOLLOW)
    public ResponseEntity<Resource> description(@PathVariable UUID id, @RequestParam(defaultValue = "false") boolean download) {
        Map.Entry<StoredFile, Resource> f = recruitment.description(id);
        return FileResponses.of(f.getKey(), f.getValue(), download);
    }

    // ── Candidates ──

    @GetMapping("/openings/{id}/candidates")
    @PreAuthorize(FOLLOW)
    public List<Candidate> candidates(@PathVariable UUID id) { return recruitment.candidates(id); }

    @PostMapping("/openings/{id}/candidates")
    @PreAuthorize(WRITE)
    @ResponseStatus(HttpStatus.CREATED)
    public Candidate addCandidate(@PathVariable UUID id, @Valid @RequestBody CandidateRequest r) { return recruitment.addCandidate(id, r); }

    @GetMapping("/candidates/{id}")
    @PreAuthorize(FOLLOW)
    public Candidate candidate(@PathVariable UUID id) { return recruitment.candidate(id); }

    @PutMapping("/candidates/{id}")
    @PreAuthorize(WRITE)
    public Candidate updateCandidate(@PathVariable UUID id, @Valid @RequestBody CandidateRequest r) { return recruitment.updateCandidate(id, r); }

    @DeleteMapping("/candidates/{id}")
    @PreAuthorize(WRITE)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteCandidate(@PathVariable UUID id) { recruitment.deleteCandidate(id); }

    @PutMapping("/candidates/{id}/stage")
    @PreAuthorize(FOLLOW)
    public Candidate stage(@PathVariable UUID id, @Valid @RequestBody StageRequest r) { return recruitment.setStage(id, r); }

    @PostMapping("/candidates/{id}/notes")
    @PreAuthorize(FOLLOW)
    public Candidate note(@PathVariable UUID id, @Valid @RequestBody NoteRequest r) { return recruitment.addNote(id, r); }

    @PostMapping(value = "/candidates/{id}/cv", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize(WRITE)
    public Candidate uploadCv(@PathVariable UUID id, @RequestParam("file") MultipartFile file) { return recruitment.uploadCv(id, file); }

    @GetMapping("/candidates/{id}/cv")
    @PreAuthorize(FOLLOW)
    public ResponseEntity<Resource> cv(@PathVariable UUID id, @RequestParam(defaultValue = "false") boolean download) {
        Map.Entry<StoredFile, Resource> f = recruitment.cv(id);
        return FileResponses.of(f.getKey(), f.getValue(), download);
    }

    /** Proposes what a CV says (also LinkedIn's "Save to PDF"): nothing is stored until HR saves the candidate. */
    @PostMapping(value = "/cv/read", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize(WRITE)
    public CvReading readCv(@RequestParam("file") MultipartFile file) { return intake.readCv(file); }

    @PostMapping("/candidates/{id}/cv/read")
    @PreAuthorize(WRITE)
    public CvReading readAttachedCv(@PathVariable UUID id) { return intake.readCv(id); }

    // ── The public application form, and what candidates sent through it ──

    @GetMapping("/openings/{id}/application")
    @PreAuthorize("hasAuthority('HR_READ')")
    public ApplicationForm applicationForm(@PathVariable UUID id) { return intake.form(id); }

    @PutMapping("/openings/{id}/application")
    @PreAuthorize(WRITE)
    public ApplicationForm saveApplicationForm(@PathVariable UUID id, @Valid @RequestBody ApplicationFormRequest r) { return intake.saveForm(id, r); }

    @PostMapping("/openings/{id}/application/link")
    @PreAuthorize(WRITE)
    public ApplicationForm newApplicationLink(@PathVariable UUID id) { return intake.newLink(id); }

    @DeleteMapping("/openings/{id}/application/link")
    @PreAuthorize(WRITE)
    public ApplicationForm closeApplicationLink(@PathVariable UUID id) { return intake.closeLink(id); }

    @GetMapping("/consent")
    @PreAuthorize("hasAuthority('HR_READ')")
    public Consent consent() { return intake.consent(); }

    @PutMapping("/consent")
    @PreAuthorize(WRITE)
    public Consent saveConsent(@Valid @RequestBody ConsentRequest r) { return intake.saveConsent(r); }

    @GetMapping("/candidates/{id}/documents/{documentId}")
    @PreAuthorize("hasAuthority('HR_READ')")
    public ResponseEntity<Resource> document(@PathVariable UUID id, @PathVariable UUID documentId,
                                             @RequestParam(defaultValue = "false") boolean download) {
        Map.Entry<StoredFile, Resource> f = intake.document(id, documentId);
        return FileResponses.of(f.getKey(), f.getValue(), download);
    }

    @PutMapping("/candidates/{id}/documents/{documentId}/checked")
    @PreAuthorize(WRITE)
    public Candidate check(@PathVariable UUID id, @PathVariable UUID documentId, @RequestBody CheckRequest r) {
        return intake.check(id, documentId, r.checked());
    }

    /**
     * Hire, then (if asked) the account invitation. The invitation runs after the hire is committed: if it fails (no
     * email, already a user), the employee stays created and the answer says why, so HR can invite from the profile.
     */
    @PostMapping("/candidates/{id}/hire")
    @PreAuthorize(WRITE)
    public HireResult hire(@PathVariable UUID id, @Valid @RequestBody HireRequest r) {
        HireResult done = recruitment.hire(id, r);
        if (!Boolean.TRUE.equals(r.invite())) return done;
        try {
            time.invite(done.employeeId(), new HrTimeDtos.InviteRequest(null, r.language()));
            return new HireResult(done.candidate(), done.employeeId(), done.employeeName(), done.openingStatus(), true, null);
        } catch (RuntimeException e) {
            return new HireResult(done.candidate(), done.employeeId(), done.employeeName(), done.openingStatus(), false, e.getMessage());
        }
    }

    // ── Step 7: candidates' data retention (loi 09-08) ──

    @GetMapping("/retention")
    @PreAuthorize("hasAuthority('HR_READ')")
    public RecruitmentDtos.Retention retention() {
        return recruitment.retention();
    }

    @PostMapping("/retention/purge")
    @PreAuthorize(WRITE)
    public RecruitmentDtos.PurgeResult purge() {
        return recruitment.purge();
    }
}
