package com.bento.crm.payroll;

import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** The payroll engine: settings, parameters, months calculated in Bento and their payslips (ledger rights, as payroll). */
@RestController
@RequiredArgsConstructor
@Tag(name = "Payroll engine")
public class PayrollEngineController {

    private static final String READ = "hasAuthority('LEDGER_READ')";
    private static final String WRITE = "hasAuthority('LEDGER_WRITE')";

    private final PayrollCalcService calcs;
    private final PayrollParameterService parameters;
    private final PayslipPdfService pdfs;

    @GetMapping("/payroll-settings")
    @PreAuthorize(READ)
    public PayrollDtos.Settings settings() {
        return calcs.settings();
    }

    @PutMapping("/payroll-settings")
    @PreAuthorize(WRITE)
    public PayrollDtos.Settings saveSettings(@RequestBody PayrollDtos.Settings s) {
        return calcs.saveSettings(s);
    }

    /** The parameters in force on the date (default today), with their source; NULL values are [À VÉRIFIER]. */
    @GetMapping("/payroll-parameters")
    @PreAuthorize(READ)
    public PayrollDtos.ParameterSheet parameters(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return parameters.sheet(date != null ? date : LocalDate.now());
    }

    @GetMapping("/payroll-calcs")
    @PreAuthorize(READ)
    public List<PayrollDtos.CalcRun> list(@RequestParam(required = false) Integer year) {
        return calcs.list(year);
    }

    @GetMapping("/payroll-calcs/{id}")
    @PreAuthorize(READ)
    public PayrollDtos.CalcRun get(@PathVariable UUID id) {
        return calcs.get(id);
    }

    /** Calculates the month: a draft with a payslip per employee employed that month. */
    @PostMapping("/payroll-calcs")
    @PreAuthorize(WRITE)
    @ResponseStatus(HttpStatus.CREATED)
    public PayrollDtos.CalcRun calculate(@RequestBody PayrollDtos.CalcRunRequest r) {
        return calcs.calculate(r);
    }

    /** Replaces the month's one-off items (bonuses, overtime, unpaid leave, advances) and recalculates. */
    @PutMapping("/payroll-calcs/{id}/items")
    @PreAuthorize(WRITE)
    public PayrollDtos.CalcRun items(@PathVariable UUID id, @Valid @RequestBody List<PayrollDtos.Item> items) {
        return calcs.saveItems(id, items);
    }

    @PostMapping("/payroll-calcs/{id}/recalculate")
    @PreAuthorize(WRITE)
    public PayrollDtos.CalcRun recalculate(@PathVariable UUID id, @RequestBody(required = false) PayrollDtos.CalcRunRequest r) {
        return calcs.recalculate(id, r == null ? null : r.paymentDate());
    }

    /** Locks the month and posts its payroll entry. */
    @PostMapping("/payroll-calcs/{id}/validate")
    @PreAuthorize(WRITE)
    public PayrollDtos.CalcRun validate(@PathVariable UUID id) {
        return calcs.validate(id);
    }

    /** Reverses the entry and returns the month to draft. */
    @PostMapping("/payroll-calcs/{id}/reopen")
    @PreAuthorize(WRITE)
    public PayrollDtos.CalcRun reopen(@PathVariable UUID id) {
        return calcs.reopen(id);
    }

    @DeleteMapping("/payroll-calcs/{id}")
    @PreAuthorize(WRITE)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable UUID id) {
        calcs.delete(id);
    }

    @GetMapping(value = "/payroll-calcs/{id}/payslips/{payslipId}/pdf", produces = MediaType.APPLICATION_PDF_VALUE)
    @PreAuthorize(READ)
    public ResponseEntity<byte[]> pdf(@PathVariable UUID id, @PathVariable UUID payslipId) {
        PayslipPdfService.File f = pdfs.payslip(id, payslipId);
        return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename=\"" + f.name() + "\"")
                .contentType(MediaType.APPLICATION_PDF).body(f.content());
    }

    @GetMapping(value = "/payroll-calcs/{id}/payslips.zip", produces = "application/zip")
    @PreAuthorize(READ)
    public ResponseEntity<byte[]> zip(@PathVariable UUID id) {
        PayslipPdfService.File f = pdfs.zip(id);
        return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + f.name() + "\"")
                .contentType(MediaType.parseMediaType("application/zip")).body(f.content());
    }
}
