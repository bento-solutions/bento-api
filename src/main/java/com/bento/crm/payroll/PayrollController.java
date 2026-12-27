package com.bento.crm.payroll;

import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

/** Payroll: employees, payroll runs and the payroll calculation, under the general ledger's rights. */
@RestController
@RequiredArgsConstructor
@Tag(name = "Payroll")
public class PayrollController {

    private static final String READ = "hasAuthority('PAYROLL_READ')";
    private static final String WRITE = "hasAuthority('PAYROLL_WRITE')";
    /** Employee records belong to HR; payroll reads them. */
    private static final String EMPLOYEE_READ = "hasAnyAuthority('HR_READ', 'PAYROLL_READ')";
    private static final String EMPLOYEE_WRITE = "hasAuthority('HR_WRITE')";

    private final EmployeeService employees;
    private final PayrollRunService runs;
    private final PayrollCalculator calculator;
    private final PayrollExcelService excel;

    @GetMapping("/employees")
    @PreAuthorize(EMPLOYEE_READ)
    public List<PayrollDtos.Employee> employees() {
        return employees.list();
    }

    @GetMapping("/employees/{id}")
    @PreAuthorize(EMPLOYEE_READ)
    public PayrollDtos.Employee employee(@PathVariable UUID id) {
        return employees.get(id);
    }

    /**
     * The employees in Excel with their family and qualifications, in the order given (a POST: the choice made on screen,
     * by id). The amounts of the payroll elements need the payroll rights, as on screen.
     */
    @PostMapping("/employees/export.xlsx")
    @PreAuthorize(EMPLOYEE_READ)
    public ResponseEntity<byte[]> exportEmployees(@Valid @RequestBody PayrollDtos.EmployeeExport r, Authentication auth) {
        boolean payroll = auth.getAuthorities().stream().anyMatch(a -> "PAYROLL_READ".equals(a.getAuthority()));
        return PayrollExcelService.response(excel.employees(r.employeeIds(), r.lang(), payroll));
    }

    @PostMapping("/employees")
    @PreAuthorize(EMPLOYEE_WRITE)
    @ResponseStatus(HttpStatus.CREATED)
    public PayrollDtos.Employee createEmployee(@Valid @RequestBody PayrollDtos.EmployeeRequest r) {
        return employees.save(null, r);
    }

    @PutMapping("/employees/{id}")
    @PreAuthorize(EMPLOYEE_WRITE)
    public PayrollDtos.Employee updateEmployee(@PathVariable UUID id, @Valid @RequestBody PayrollDtos.EmployeeRequest r) {
        return employees.save(id, r);
    }

    @DeleteMapping("/employees/{id}")
    @PreAuthorize(EMPLOYEE_WRITE)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteEmployee(@PathVariable UUID id) {
        employees.delete(id);
    }

    @GetMapping("/payroll-runs")
    @PreAuthorize(READ)
    public List<PayrollDtos.Run> runs(@RequestParam(required = false) Integer year) {
        return runs.list(year);
    }

    /** The month's payroll computed from the employees; saves nothing. */
    @GetMapping("/payroll-runs/compute")
    @PreAuthorize(READ)
    public PayrollDtos.Computation compute(@RequestParam String period) {
        return calculator.compute(period);
    }

    @PostMapping("/payroll-runs")
    @PreAuthorize(WRITE)
    @ResponseStatus(HttpStatus.CREATED)
    public PayrollDtos.Run createRun(@Valid @RequestBody PayrollDtos.RunRequest r) {
        return runs.save(null, r);
    }

    @PutMapping("/payroll-runs/{id}")
    @PreAuthorize(WRITE)
    public PayrollDtos.Run updateRun(@PathVariable UUID id, @Valid @RequestBody PayrollDtos.RunRequest r) {
        return runs.save(id, r);
    }

    /** Reverses the run's entry. */
    @DeleteMapping("/payroll-runs/{id}")
    @PreAuthorize(WRITE)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteRun(@PathVariable UUID id) {
        runs.delete(id);
    }
}
