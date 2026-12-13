package com.bento.crm.payroll;

import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** HR plan step 2: org chart, grades and brackets, promotion grid, careers and payroll history (ledger rights, as payroll). */
@RestController
@RequiredArgsConstructor
@Tag(name = "HR")
public class HrController {

    private static final String READ = "hasAuthority('LEDGER_READ')";
    private static final String WRITE = "hasAuthority('LEDGER_WRITE')";

    private final HrService hr;

    // ── Org chart ──

    @GetMapping("/hr/org-units")
    @PreAuthorize(READ)
    public List<HrDtos.OrgUnit> units() {
        return hr.units();
    }

    @PostMapping("/hr/org-units")
    @PreAuthorize(WRITE)
    @ResponseStatus(HttpStatus.CREATED)
    public HrDtos.OrgUnit createUnit(@Valid @RequestBody HrDtos.OrgUnitRequest r) {
        return hr.saveUnit(null, r);
    }

    @PutMapping("/hr/org-units/{id}")
    @PreAuthorize(WRITE)
    public HrDtos.OrgUnit updateUnit(@PathVariable UUID id, @Valid @RequestBody HrDtos.OrgUnitRequest r) {
        return hr.saveUnit(id, r);
    }

    @DeleteMapping("/hr/org-units/{id}")
    @PreAuthorize(WRITE)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteUnit(@PathVariable UUID id) {
        hr.deleteUnit(id);
    }

    // ── Grades ──

    @GetMapping("/hr/grades")
    @PreAuthorize(READ)
    public List<HrDtos.Grade> grades() {
        return hr.grades();
    }

    @PostMapping("/hr/grades")
    @PreAuthorize(WRITE)
    @ResponseStatus(HttpStatus.CREATED)
    public HrDtos.Grade createGrade(@Valid @RequestBody HrDtos.GradeRequest r) {
        return hr.saveGrade(null, r);
    }

    @PutMapping("/hr/grades/{id}")
    @PreAuthorize(WRITE)
    public HrDtos.Grade updateGrade(@PathVariable UUID id, @Valid @RequestBody HrDtos.GradeRequest r) {
        return hr.saveGrade(id, r);
    }

    /** Deleted when never used; otherwise deactivated and kept for the history. */
    @DeleteMapping("/hr/grades/{id}")
    @PreAuthorize(WRITE)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteGrade(@PathVariable UUID id) {
        hr.deleteGrade(id);
    }

    @PutMapping("/hr/grades/{id}/brackets")
    @PreAuthorize(WRITE)
    public HrDtos.Grade saveBracket(@PathVariable UUID id, @RequestBody HrDtos.BracketRequest r) {
        return hr.saveBracket(id, r);
    }

    @DeleteMapping("/hr/grades/{id}/brackets/{bracketId}")
    @PreAuthorize(WRITE)
    public HrDtos.Grade deleteBracket(@PathVariable UUID id, @PathVariable UUID bracketId) {
        return hr.deleteBracket(id, bracketId);
    }

    @GetMapping("/hr/brackets/report")
    @PreAuthorize(READ)
    public List<HrDtos.BracketRow> bracketReport() {
        return hr.bracketReport();
    }

    // ── Promotion grid ──

    @GetMapping("/hr/promotion-rules")
    @PreAuthorize(READ)
    public List<HrDtos.Rule> rules() {
        return hr.rules();
    }

    @PostMapping("/hr/promotion-rules")
    @PreAuthorize(WRITE)
    @ResponseStatus(HttpStatus.CREATED)
    public HrDtos.Rule createRule(@RequestBody HrDtos.RuleRequest r) {
        return hr.saveRule(null, r);
    }

    @PutMapping("/hr/promotion-rules/{id}")
    @PreAuthorize(WRITE)
    public HrDtos.Rule updateRule(@PathVariable UUID id, @RequestBody HrDtos.RuleRequest r) {
        return hr.saveRule(id, r);
    }

    @DeleteMapping("/hr/promotion-rules/{id}")
    @PreAuthorize(WRITE)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteRule(@PathVariable UUID id) {
        hr.deleteRule(id);
    }

    // ── Promotions and careers ──

    @GetMapping("/hr/promotions")
    @PreAuthorize(READ)
    public List<HrDtos.CareerEvent> promotions(@RequestParam(required = false) String status) {
        return hr.promotions(status);
    }

    /** The promotion as it would be saved (new salary, date, what needs a reason); nothing is saved. */
    @PostMapping("/hr/promotions/preview")
    @PreAuthorize(READ)
    public HrDtos.CareerEvent preview(@Valid @RequestBody HrDtos.PromotionRequest r) {
        return hr.previewPromotion(r);
    }

    @PostMapping("/hr/promotions")
    @PreAuthorize(WRITE)
    @ResponseStatus(HttpStatus.CREATED)
    public HrDtos.CareerEvent promote(@Valid @RequestBody HrDtos.PromotionRequest r) {
        return hr.promote(r);
    }

    @PostMapping("/hr/promotions/{id}/cancel")
    @PreAuthorize(WRITE)
    public HrDtos.CareerEvent cancel(@PathVariable UUID id) {
        return hr.cancel(id);
    }

    @GetMapping("/employees/{id}/career")
    @PreAuthorize(READ)
    public List<HrDtos.CareerEvent> career(@PathVariable UUID id) {
        return hr.career(id);
    }

    @GetMapping("/employees/{id}/payroll-history")
    @PreAuthorize(READ)
    public HrDtos.PayrollHistory history(@PathVariable UUID id, @RequestParam(required = false) Integer year) {
        return hr.history(id, year == null ? LocalDate.now().getYear() : year);
    }
}
