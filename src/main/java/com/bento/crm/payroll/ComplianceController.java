package com.bento.crm.payroll;

import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** HR step 7: the month's compliance report (SMIG, overtime, leave, payslip mentions), for HR and for payroll. */
@RestController
@RequiredArgsConstructor
@Tag(name = "HR")
public class ComplianceController {

    private final ComplianceService compliance;

    /** period: YYYY-MM, this month when absent. */
    @GetMapping("/hr/compliance")
    @PreAuthorize("hasAnyAuthority('HR_READ', 'PAYROLL_READ')")
    public ComplianceDtos.Report report(@RequestParam(required = false) String period) {
        return compliance.report(period);
    }
}
