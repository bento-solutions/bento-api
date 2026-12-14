package com.bento.crm.payroll;

import com.bento.crm.drive.controller.FileResponses;
import com.bento.crm.file.model.StoredFile;
import com.bento.crm.payroll.HrLeaveDtos.*;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.Resource;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** HR plan step 3: documents, leave, balances, sick leave and holidays (ledger rights, as payroll and step 2). */
@RestController
@RequiredArgsConstructor
@Tag(name = "HR")
public class HrLeaveController {

    private static final String READ = "hasAuthority('LEDGER_READ')";
    private static final String WRITE = "hasAuthority('LEDGER_WRITE')";

    private final HrLeaveService leave;
    private final HrDocumentService documents;

    // ── Settings, holidays, types ──

    @GetMapping("/hr/leave/settings")
    @PreAuthorize(READ)
    public Settings settings() {
        return leave.settings();
    }

    @PutMapping("/hr/leave/settings")
    @PreAuthorize(WRITE)
    public Settings saveSettings(@Valid @RequestBody SettingsRequest r) {
        return leave.saveSettings(r);
    }

    @PostMapping("/hr/holidays")
    @PreAuthorize(WRITE)
    @ResponseStatus(HttpStatus.CREATED)
    public Holiday addHoliday(@Valid @RequestBody HolidayRequest r) {
        return leave.addHoliday(r);
    }

    @DeleteMapping("/hr/holidays/{id}")
    @PreAuthorize(WRITE)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteHoliday(@PathVariable UUID id) {
        leave.deleteHoliday(id);
    }

    @GetMapping("/hr/leave-types")
    @PreAuthorize(READ)
    public List<LeaveType> types() {
        return leave.types();
    }

    @PostMapping("/hr/leave-types")
    @PreAuthorize(WRITE)
    @ResponseStatus(HttpStatus.CREATED)
    public LeaveType createType(@Valid @RequestBody LeaveTypeRequest r) {
        return leave.saveType(null, r);
    }

    @PutMapping("/hr/leave-types/{id}")
    @PreAuthorize(WRITE)
    public LeaveType updateType(@PathVariable UUID id, @Valid @RequestBody LeaveTypeRequest r) {
        return leave.saveType(id, r);
    }

    @DeleteMapping("/hr/leave-types/{id}")
    @PreAuthorize(WRITE)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteType(@PathVariable UUID id) {
        leave.deleteType(id);
    }

    // ── Requests ──

    @GetMapping("/hr/leave-requests")
    @PreAuthorize(READ)
    public List<LeaveRequest> requests(@RequestParam(required = false) String status, @RequestParam(required = false) UUID employeeId,
                                       @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                                       @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return leave.requests(status, employeeId, from, to);
    }

    @PostMapping("/hr/leave-requests/preview")
    @PreAuthorize(READ)
    public Preview preview(@Valid @RequestBody LeaveRequestBody b) {
        return leave.preview(b);
    }

    @PostMapping("/hr/leave-requests")
    @PreAuthorize(WRITE)
    @ResponseStatus(HttpStatus.CREATED)
    public LeaveRequest create(@Valid @RequestBody LeaveRequestBody b) {
        return leave.create(b);
    }

    @PostMapping("/hr/leave-requests/{id}/approve")
    @PreAuthorize(WRITE)
    public LeaveRequest approve(@PathVariable UUID id, @Valid @RequestBody(required = false) Decision d) {
        return leave.approve(id, d);
    }

    @PostMapping("/hr/leave-requests/{id}/refuse")
    @PreAuthorize(WRITE)
    public LeaveRequest refuse(@PathVariable UUID id, @Valid @RequestBody(required = false) Decision d) {
        return leave.refuse(id, d);
    }

    @PostMapping("/hr/leave-requests/{id}/cancel")
    @PreAuthorize(WRITE)
    public LeaveRequest cancel(@PathVariable UUID id) {
        return leave.cancel(id);
    }

    // ── Balances ──

    @GetMapping("/hr/leave-balances")
    @PreAuthorize(READ)
    public List<Balance> balances(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOf) {
        return leave.balances(asOf);
    }

    @GetMapping("/hr/leave-balances/{employeeId}")
    @PreAuthorize(READ)
    public BalanceDetail balance(@PathVariable UUID employeeId,
                                 @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOf) {
        return leave.balanceDetail(employeeId, asOf);
    }

    @PostMapping("/hr/leave-adjustments")
    @PreAuthorize(WRITE)
    @ResponseStatus(HttpStatus.CREATED)
    public Adjustment adjust(@Valid @RequestBody AdjustmentRequest r) {
        return leave.adjust(r);
    }

    @DeleteMapping("/hr/leave-adjustments/{id}")
    @PreAuthorize(WRITE)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteAdjustment(@PathVariable UUID id) {
        leave.deleteAdjustment(id);
    }

    // ── Sick leave ──

    @GetMapping("/hr/sick-leaves")
    @PreAuthorize(READ)
    public List<SickLeave> sickLeaves(@RequestParam(required = false) String status, @RequestParam(required = false) UUID employeeId) {
        return leave.sickLeaves(status, employeeId);
    }

    @PostMapping("/hr/sick-leaves")
    @PreAuthorize(WRITE)
    @ResponseStatus(HttpStatus.CREATED)
    public SickLeave createSick(@Valid @RequestBody SickLeaveRequest r) {
        return leave.createSick(r);
    }

    @PutMapping("/hr/sick-leaves/{id}")
    @PreAuthorize(WRITE)
    public SickLeave updateSick(@PathVariable UUID id, @Valid @RequestBody SickLeaveRequest r) {
        return leave.updateSick(id, r);
    }

    @PostMapping("/hr/sick-leaves/{id}/cancel")
    @PreAuthorize(WRITE)
    public SickLeave cancelSick(@PathVariable UUID id) {
        return leave.cancelSick(id);
    }

    // ── Calendar and summary ──

    @GetMapping("/hr/leave/calendar")
    @PreAuthorize(READ)
    public Calendar calendar(@RequestParam String month) {
        return leave.calendar(month);
    }

    @GetMapping("/hr/leave/summary")
    @PreAuthorize(READ)
    public Summary summary() {
        return leave.summary();
    }

    // ── Documents ──

    @GetMapping("/hr/documents")
    @PreAuthorize(READ)
    public List<Document> documents(@RequestParam(required = false) UUID employeeId, @RequestParam(required = false) String kind,
                                    @RequestParam(defaultValue = "false") boolean expiring) {
        return documents.list(employeeId, kind, expiring);
    }

    @PostMapping(value = "/hr/documents", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize(WRITE)
    @ResponseStatus(HttpStatus.CREATED)
    public Document upload(@RequestParam UUID employeeId, @RequestParam("file") MultipartFile file, @RequestParam String kind,
                           @RequestParam(required = false) String title,
                           @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate issuedOn,
                           @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate expiresOn,
                           @RequestParam(required = false) String note) {
        return documents.upload(employeeId, file, kind, title, issuedOn, expiresOn, note);
    }

    @PutMapping("/hr/documents/{id}")
    @PreAuthorize(WRITE)
    public Document updateDocument(@PathVariable UUID id, @Valid @RequestBody DocumentUpdate r) {
        return documents.update(id, r);
    }

    @DeleteMapping("/hr/documents/{id}")
    @PreAuthorize(WRITE)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteDocument(@PathVariable UUID id) {
        documents.delete(id);
    }

    @GetMapping("/hr/documents/{id}/content")
    @PreAuthorize(READ)
    public ResponseEntity<Resource> content(@PathVariable UUID id, @RequestParam(defaultValue = "false") boolean download) {
        Map.Entry<StoredFile, Resource> f = documents.content(id);
        return FileResponses.of(f.getKey(), f.getValue(), download);
    }
}
