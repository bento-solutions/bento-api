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

    private static final String READ = "hasAuthority('PAYROLL_READ')";
    private static final String WRITE = "hasAuthority('PAYROLL_WRITE')";
    /** Changing the organization's payroll parameters, commission rates and accounts (each change kept with who and when). */
    private static final String SETTINGS = "hasAuthority('PAYROLL_SETTINGS_WRITE')";

    private final PayrollCalcService calcs;
    private final PayrollParameterService parameters;
    private final PayslipPdfService pdfs;
    private final PayrollExcelService excel;
    private final PayrollElementService elements;
    private final PayrollAccountService accounts;
    private final PayrollSimulationService simulations;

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

    /** Changes one parameter for the organization from a date (value null: back to Bento's legal value). */
    @PutMapping("/payroll-settings/parameters/{code}")
    @PreAuthorize(SETTINGS)
    public PayrollDtos.ParameterSheet overrideParameter(@PathVariable String code,
                                                        @Valid @RequestBody PayrollDtos.ParameterOverrideRequest r) {
        return parameters.overrideParameter(code, r);
    }

    /** Replaces a scale (IR, seniority, overtime) for the organization from a date (rows null: back to Bento's). */
    @PutMapping("/payroll-settings/scales/{scale}")
    @PreAuthorize(SETTINGS)
    public PayrollDtos.ParameterSheet overrideScale(@PathVariable String scale, @Valid @RequestBody PayrollDtos.ScaleOverrideRequest r) {
        return parameters.overrideScale(scale, r);
    }

    /** Every change of the organization's parameters: who, when, old and new value, from which date. */
    @GetMapping("/payroll-settings/audit")
    @PreAuthorize(READ)
    public List<PayrollDtos.OverrideAudit> audit() {
        return parameters.audit();
    }

    /** Whether the current user may change the payroll settings (the screen is read-only otherwise). */
    @GetMapping("/payroll-settings/access")
    @PreAuthorize(READ)
    public java.util.Map<String, Boolean> access(org.springframework.security.core.Authentication auth) {
        boolean write = auth != null && auth.getAuthorities().stream().anyMatch(a -> "PAYROLL_SETTINGS_WRITE".equals(a.getAuthority()));
        return java.util.Map.of("canWrite", write);
    }

    @GetMapping("/payroll-settings/commission-rates")
    @PreAuthorize(READ)
    public List<PayrollCoreDtos.CommissionRate> commissionRates() {
        return elements.commissionRates();
    }

    @PutMapping("/payroll-settings/commission-rates")
    @PreAuthorize(SETTINGS)
    public List<PayrollCoreDtos.CommissionRate> saveCommissionRates(@RequestBody List<PayrollCoreDtos.CommissionRate> rates) {
        return elements.saveCommissionRates(rates);
    }

    @GetMapping("/payroll-settings/accounts")
    @PreAuthorize(READ)
    public List<PayrollCoreDtos.AccountMapping> accounts() {
        return accounts.mapping();
    }

    @PutMapping("/payroll-settings/accounts")
    @PreAuthorize(SETTINGS)
    public List<PayrollCoreDtos.AccountMapping> saveAccounts(@Valid @RequestBody List<PayrollCoreDtos.AccountMappingRequest> rows) {
        return accounts.saveMapping(rows);
    }

    // ── Pay elements ──

    @GetMapping("/payroll-elements")
    @PreAuthorize(READ)
    public List<PayrollCoreDtos.Element> elements() {
        return elements.list();
    }

    @PostMapping("/payroll-elements")
    @PreAuthorize(WRITE)
    @ResponseStatus(HttpStatus.CREATED)
    public PayrollCoreDtos.Element createElement(@Valid @RequestBody PayrollCoreDtos.ElementRequest r) {
        return elements.save(null, r);
    }

    @PutMapping("/payroll-elements/{id}")
    @PreAuthorize(WRITE)
    public PayrollCoreDtos.Element updateElement(@PathVariable UUID id, @Valid @RequestBody PayrollCoreDtos.ElementRequest r) {
        return elements.save(id, r);
    }

    /** Deletes an unused custom element; one already used is deactivated and returned. */
    @DeleteMapping("/payroll-elements/{id}")
    @PreAuthorize(WRITE)
    public ResponseEntity<PayrollCoreDtos.Element> deleteElement(@PathVariable UUID id) {
        PayrollCoreDtos.Element e = elements.delete(id);
        return e == null ? ResponseEntity.noContent().build() : ResponseEntity.ok(e);
    }

    @PutMapping("/payroll-elements/{id}/assignments")
    @PreAuthorize(WRITE)
    public PayrollCoreDtos.Element assignments(@PathVariable UUID id, @Valid @RequestBody List<PayrollCoreDtos.Assignment> rows) {
        return elements.saveAssignments(id, rows);
    }

    // ── Simulations ──

    @PostMapping("/payroll-simulations/calculate")
    @PreAuthorize(READ)
    public PayrollCoreDtos.SimulationResult simulate(@Valid @RequestBody PayrollCoreDtos.SimulationInput in) {
        return simulations.calculate(in);
    }

    @GetMapping("/payroll-simulations")
    @PreAuthorize(READ)
    public List<PayrollCoreDtos.Simulation> simulations() {
        return simulations.list();
    }

    @PostMapping("/payroll-simulations")
    @PreAuthorize(WRITE)
    @ResponseStatus(HttpStatus.CREATED)
    public PayrollCoreDtos.Simulation saveSimulation(@Valid @RequestBody PayrollCoreDtos.SimulationRequest r) {
        return simulations.save(r);
    }

    @DeleteMapping("/payroll-simulations/{id}")
    @PreAuthorize(WRITE)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteSimulation(@PathVariable UUID id) {
        simulations.delete(id);
    }

    @GetMapping(value = "/payroll-simulations/{id}/pdf", produces = MediaType.APPLICATION_PDF_VALUE)
    @PreAuthorize(READ)
    public ResponseEntity<byte[]> simulationPdf(@PathVariable UUID id) {
        PayslipPdfService.File f = simulations.pdf(id);
        return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename=\"" + f.name() + "\"")
                .contentType(MediaType.APPLICATION_PDF).body(f.content());
    }

    // ── Calculated months ──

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

    @GetMapping("/payroll-calcs/{id}/variables")
    @PreAuthorize(READ)
    public List<PayrollCoreDtos.Variable> variables(@PathVariable UUID id) {
        calcs.get(id);
        return elements.variables(id);
    }

    /** Replaces the month's variables (elements, product commissions) and recalculates; refused once validated. */
    @PutMapping("/payroll-calcs/{id}/variables")
    @PreAuthorize(WRITE)
    public PayrollDtos.CalcRun saveVariables(@PathVariable UUID id, @Valid @RequestBody List<PayrollCoreDtos.Variable> rows) {
        return calcs.saveVariables(id, rows);
    }

    /** Adds the variables of a spreadsheet (.xlsx or .csv) and recalculates; nothing is added when a row is wrong. */
    @PostMapping(value = "/payroll-calcs/{id}/variables/import", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize(WRITE)
    public PayrollCoreDtos.ImportResult importVariables(@PathVariable UUID id,
                                                        @RequestPart("file") org.springframework.web.multipart.MultipartFile file)
            throws java.io.IOException {
        if (file.isEmpty()) throw new IllegalArgumentException("The file is empty");
        if (file.getSize() > 5_000_000) throw new IllegalArgumentException("The file is too large (5 MB at most)");
        return calcs.importVariables(id, file.getOriginalFilename(), file.getBytes());
    }

    /** The month by employee x element x cost center, with both shares and the accounts. */
    @GetMapping("/payroll-calcs/{id}/breakdown")
    @PreAuthorize(READ)
    public PayrollCoreDtos.Breakdown breakdown(@PathVariable UUID id) {
        return accounts.breakdown(id);
    }

    /** The calculated month that posted a payroll run (from its journal entry's origin). */
    @GetMapping("/payroll-calcs/by-payroll-run/{payrollRunId}")
    @PreAuthorize(READ)
    public PayrollDtos.CalcRun byPayrollRun(@PathVariable UUID payrollRunId) {
        return calcs.byPayrollRun(payrollRunId);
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

    /** The month in Excel: a row per employee, the payslip lines and the breakdown; lang: en, fr or ar for the headers. */
    @GetMapping("/payroll-calcs/{id}/export.xlsx")
    @PreAuthorize(READ)
    public ResponseEntity<byte[]> xlsx(@PathVariable UUID id, @RequestParam(required = false) String lang) {
        return PayrollExcelService.response(excel.month(id, lang));
    }

    @GetMapping(value = "/payroll-calcs/{id}/payslips.zip", produces = "application/zip")
    @PreAuthorize(READ)
    public ResponseEntity<byte[]> zip(@PathVariable UUID id) {
        PayslipPdfService.File f = pdfs.zip(id);
        return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + f.name() + "\"")
                .contentType(MediaType.parseMediaType("application/zip")).body(f.content());
    }
}
