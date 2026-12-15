package com.bento.crm.payroll;

import com.bento.crm.payroll.HrTimeDtos.*;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * HR plan step 4. /self: Pointage, the signed-in employee's own data (SELF_SERVICE). /team: Validation, for whoever
 * Hierarchies makes a manager (SELF_SERVICE; the service checks the team, and HR_WRITE may decide for anyone).
 * /hr/time and the employee accounts: HR.
 */
@RestController
@RequiredArgsConstructor
@Tag(name = "HR")
public class HrTimeController {

    private static final String SELF = "hasAuthority('SELF_SERVICE')";
    private static final String DECIDE = "hasAnyAuthority('SELF_SERVICE', 'HR_WRITE')";
    private static final String READ = "hasAuthority('HR_READ')";
    private static final String WRITE = "hasAuthority('HR_WRITE')";

    private final HrTimeService time;

    // ── Pointage ──

    @GetMapping("/self")
    @PreAuthorize(SELF)
    public Me me() { return time.me(); }

    @GetMapping("/self/timesheets/{date}")
    @PreAuthorize(SELF)
    public Timesheet myWeek(@PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) { return time.myWeek(date); }

    @PutMapping("/self/timesheets/{date}")
    @PreAuthorize(SELF)
    public Timesheet saveMyWeek(@PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date, @Valid @RequestBody WeekRequest r) {
        return time.saveMyWeek(date, r);
    }

    @PostMapping("/self/timesheets/{date}/submit")
    @PreAuthorize(SELF)
    public Timesheet submitMyWeek(@PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) { return time.submitMyWeek(date); }

    @GetMapping("/self/leave")
    @PreAuthorize(SELF)
    public MyLeave myLeave() { return time.myLeave(); }

    @PostMapping("/self/leave-requests/preview")
    @PreAuthorize(SELF)
    public HrLeaveDtos.Preview previewMyLeave(@Valid @RequestBody MyLeaveRequest r) { return time.previewMyLeave(r); }

    @PostMapping("/self/leave-requests")
    @PreAuthorize(SELF)
    public HrLeaveDtos.LeaveRequest requestLeave(@Valid @RequestBody MyLeaveRequest r) { return time.requestLeave(r); }

    @PostMapping("/self/leave-requests/{id}/cancel")
    @PreAuthorize(SELF)
    public HrLeaveDtos.LeaveRequest cancelMyLeave(@PathVariable UUID id) { return time.cancelMyLeave(id); }

    @GetMapping("/self/payslips")
    @PreAuthorize(SELF)
    public List<MyPayslip> myPayslips() { return time.myPayslips(); }

    @GetMapping(value = "/self/payslips/{id}/pdf", produces = MediaType.APPLICATION_PDF_VALUE)
    @PreAuthorize(SELF)
    public ResponseEntity<byte[]> myPayslipPdf(@PathVariable UUID id) {
        PayslipPdfService.File f = time.myPayslipPdf(id);
        return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename=\"" + f.name() + "\"")
                .contentType(MediaType.APPLICATION_PDF).body(f.content());
    }

    // ── Validation ──

    @GetMapping("/team")
    @PreAuthorize(SELF)
    public List<TeamMember> team() { return time.team(); }

    @GetMapping("/team/timesheets")
    @PreAuthorize(SELF)
    public TeamWeek teamWeek(@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate week) { return time.teamWeek(week); }

    @GetMapping("/timesheets/{id}")
    @PreAuthorize("hasAnyAuthority('SELF_SERVICE', 'HR_READ')")
    public Timesheet timesheet(@PathVariable UUID id) { return time.timesheet(id); }

    @PostMapping("/timesheets/{id}/validate")
    @PreAuthorize(DECIDE)
    public Timesheet validate(@PathVariable UUID id) { return time.validate(id); }

    @PostMapping("/timesheets/{id}/send-back")
    @PreAuthorize(DECIDE)
    public Timesheet sendBack(@PathVariable UUID id, @Valid @RequestBody Decision d) { return time.sendBack(id, d); }

    @GetMapping("/team/leave")
    @PreAuthorize(SELF)
    public TeamLeave teamLeave(@RequestParam String period) { return time.teamLeave(period); }

    @PostMapping("/team/leave-requests/{id}/approve")
    @PreAuthorize(DECIDE)
    public HrLeaveDtos.LeaveRequest approveLeave(@PathVariable UUID id, @Valid @RequestBody(required = false) HrLeaveDtos.Decision d) {
        return time.decideLeave(id, true, d);
    }

    @PostMapping("/team/leave-requests/{id}/refuse")
    @PreAuthorize(DECIDE)
    public HrLeaveDtos.LeaveRequest refuseLeave(@PathVariable UUID id, @Valid @RequestBody(required = false) HrLeaveDtos.Decision d) {
        return time.decideLeave(id, false, d);
    }

    @PostMapping("/team/absences")
    @PreAuthorize(DECIDE)
    public HrLeaveDtos.LeaveRequest recordAbsence(@Valid @RequestBody TeamAbsence a) { return time.recordAbsence(a); }

    // ── HR ──

    @GetMapping("/hr/time/{period}")
    @PreAuthorize(READ)
    public TimeMonth month(@PathVariable String period) { return time.month(period); }

    @GetMapping("/hr/time/employees/{employeeId}/weeks/{date}")
    @PreAuthorize(READ)
    public Timesheet employeeWeek(@PathVariable UUID employeeId, @PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return time.employeeWeek(employeeId, date);
    }

    @PostMapping("/hr/time/{period}/confirm")
    @PreAuthorize(WRITE)
    public TimeMonth confirm(@PathVariable String period) { return time.confirm(period); }

    @PostMapping("/hr/time/{period}/reopen")
    @PreAuthorize(WRITE)
    public TimeMonth reopen(@PathVariable String period) { return time.reopen(period); }

    @GetMapping("/hr/accounts")
    @PreAuthorize(READ)
    public List<Account> accounts() { return time.accounts(); }

    @PostMapping("/employees/{id}/invite")
    @PreAuthorize(WRITE)
    public Account invite(@PathVariable UUID id, @Valid @RequestBody(required = false) InviteRequest r) { return time.invite(id, r); }

    @PutMapping("/employees/{id}/account")
    @PreAuthorize(WRITE)
    public Account link(@PathVariable UUID id, @Valid @RequestBody LinkRequest r) { return time.link(id, r); }
}
