package com.bento.crm.payroll;

import com.bento.crm.common.context.TenantContext;
import com.bento.crm.payroll.ComplianceDtos.Check;
import com.bento.crm.payroll.ComplianceDtos.Reference;
import com.bento.crm.payroll.ComplianceDtos.Report;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * HR step 7: the month's compliance checks (HR plan, section 6), read-only.
 * <ul>
 *   <li>SMIG: the monthly base against the hourly SMIG × the legal monthly hours, prorated to the employee's weekly hours
 *       (a part-time employee is owed the SMIG per hour worked).</li>
 *   <li>Overtime: the year's validated overtime against the annual quota (80 h, up to 100 h after consulting the staff
 *       representatives); a day worked beyond the daily maximum.</li>
 *   <li>Paid leave: a balance below zero at the end of the month.</li>
 *   <li>Payslip mentions: the data the payslip must show and the company or the employee does not have yet.</li>
 *   <li>Parameters: a reference these checks need that no official source has confirmed: the check is not done.</li>
 * </ul>
 * Each value comes from the payroll parameters (Bento's legal defaults, or the organization's override), never from the
 * code; a parameter still [À VÉRIFIER] turns its check into an INFO line instead of guessing.
 */
@Service
@RequiredArgsConstructor
public class ComplianceService {

    static final String SMIG_HOURLY = PayrollParameters.SMIG_HOURLY;
    static final String LEGAL_HOURS_YEAR = "LEGAL_HOURS_YEAR";
    static final String LEGAL_HOURS_WEEK = "LEGAL_HOURS_WEEK";
    static final String WORK_DAY_MAX_HOURS = "WORK_DAY_MAX_HOURS";
    static final String OVERTIME_ANNUAL_HOURS = PayrollParameters.OVERTIME_ANNUAL_HOURS;
    static final String OVERTIME_ANNUAL_HOURS_MAX = "OVERTIME_ANNUAL_HOURS_MAX";
    /** The references the checks read, in the order the screen lists them. */
    static final List<String> REFERENCES = List.of(SMIG_HOURLY, LEGAL_HOURS_YEAR, LEGAL_HOURS_WEEK, WORK_DAY_MAX_HOURS,
            OVERTIME_ANNUAL_HOURS, OVERTIME_ANNUAL_HOURS_MAX);
    static final BigDecimal TWELVE = BigDecimal.valueOf(12);
    /** Share of the annual overtime quota from which Bento warns. */
    static final BigDecimal QUOTA_WARNING = new BigDecimal("0.8");

    static final String REF_SMIG = "Code du travail, art. 356 ; décret fixant le SMIG";
    static final String REF_DAY = "Code du travail, art. 184";
    static final String REF_QUOTA = "Code du travail, art. 196 ; décret n° 2-04-570";
    static final String REF_LEAVE = "Code du travail, art. 231";
    /** The arrêté's own list of mentions was not found: Bento checks the data its payslip prints, the list stays to verify. */
    static final String REF_PAYSLIP = "Code du travail, art. 370 ; arrêté n° 346-05 (BO n° 5540, p. 900) [À VÉRIFIER : liste des mentions]";

    private final JdbcTemplate jdbc;
    private final PayrollParameterService parameters;
    private final HrLeaveService leave;
    private final RecruitmentService recruitment;

    record Emp(UUID id, String name, LocalDate hire, LocalDate exit, BigDecimal gross, BigDecimal weekly, String cin, String cnss,
               String jobTitle, String contract) {}

    // Not read-only: the leave balances create the default leave types on first use.
    @Transactional
    public Report report(String period) {
        YearMonth month = period == null || period.isBlank() ? YearMonth.now(HrLeaveService.ZONE) : PayrollCalcService.period(period);
        UUID orgId = TenantContext.getCurrentOrganizationId();
        LocalDate first = month.atDay(1);
        LocalDate last = month.atEndOfMonth();
        Map<String, Reference> refs = references(last);
        Map<String, BigDecimal> v = new HashMap<>();
        refs.forEach((k, r) -> v.put(k, r.value()));

        List<Emp> staff = jdbc.query("""
                SELECT id, first_name || ' ' || last_name AS name, hire_date, exit_date, monthly_gross, weekly_hours, cin, cnss_number,
                       job_title, contract_type
                FROM employee WHERE organization_id = ? AND deleted_at IS NULL AND hire_date <= ? AND (exit_date IS NULL OR exit_date >= ?)
                ORDER BY last_name, first_name
                """, (rs, i) -> new Emp(rs.getObject("id", UUID.class), rs.getString("name"), rs.getObject("hire_date", LocalDate.class),
                rs.getObject("exit_date", LocalDate.class), rs.getBigDecimal("monthly_gross"), rs.getBigDecimal("weekly_hours"),
                rs.getString("cin"), rs.getString("cnss_number"), rs.getString("job_title"), rs.getString("contract_type")),
                orgId, last, first);

        List<Check> out = new ArrayList<>();
        smig(staff, v, out);
        overtime(orgId, staff, month, v, out);
        leaveBalances(staff, last, out);
        payslipMentions(orgId, staff, out);
        candidateRetention(orgId, out);
        for (String code : REFERENCES) {
            if (v.get(code) == null) out.add(new Check("PARAMETER", "NOT_CONFIRMED", "INFO", null, null, null, null, List.of(code), null,
                    refs.containsKey(code) ? refs.get(code).sourceRef() : null));
        }
        out.sort(Comparator.comparingInt((Check c) -> ComplianceDtos.KINDS.indexOf(c.kind()))
                .thenComparingInt(c -> List.of("ERROR", "WARNING", "INFO").indexOf(c.severity()))
                .thenComparing(c -> c.employeeName() == null ? "" : c.employeeName()));
        int errors = (int) out.stream().filter(c -> c.severity().equals("ERROR")).count();
        int warnings = (int) out.stream().filter(c -> c.severity().equals("WARNING")).count();
        return new Report(month.toString(), last, errors, warnings, out.size() - errors - warnings, staff.size(), out,
                REFERENCES.stream().map(refs::get).filter(r -> r != null).toList());
    }

    /** The references in force at the date: Bento's legal default, or the organization's override. */
    private Map<String, Reference> references(LocalDate on) {
        Map<String, Reference> out = new LinkedHashMap<>();
        for (PayrollDtos.Parameter p : parameters.sheet(on).parameters()) {
            if (!REFERENCES.contains(p.code())) continue;
            String status = p.override() != null ? "OVERRIDE" : p.status();
            out.put(p.code(), new Reference(p.code(), p.value(), p.unit(), status, p.sourceRef(), p.sourceUrl()));
        }
        return out;
    }

    /**
     * The SMIG owed for a month: hourly SMIG × the legal annual hours / 12 (art. 184: 2 288 h, so 190,67 h a month), ×
     * weekly hours / legal weekly hours when the employee works less (never more: overtime is paid apart). Null when a
     * reference is missing.
     */
    static BigDecimal smigFor(BigDecimal hourly, BigDecimal yearHours, BigDecimal weekHours, BigDecimal employeeWeekly) {
        if (hourly == null || yearHours == null) return null;
        BigDecimal full = hourly.multiply(yearHours).divide(TWELVE, 6, RoundingMode.HALF_UP);
        if (employeeWeekly != null && employeeWeekly.signum() > 0 && weekHours != null && weekHours.signum() > 0
                && employeeWeekly.compareTo(weekHours) < 0) {
            full = full.multiply(employeeWeekly).divide(weekHours, 6, RoundingMode.HALF_UP);
        }
        return full.setScale(2, RoundingMode.HALF_UP);
    }

    private void smig(List<Emp> staff, Map<String, BigDecimal> v, List<Check> out) {
        for (Emp e : staff) {
            BigDecimal owed = smigFor(v.get(SMIG_HOURLY), v.get(LEGAL_HOURS_YEAR), v.get(LEGAL_HOURS_WEEK), e.weekly());
            if (owed == null || e.gross() == null) continue;
            if (e.gross().compareTo(owed) < 0) {
                out.add(new Check("SMIG", "BELOW", "ERROR", e.id(), e.name(), e.gross(), owed, List.of(), null, REF_SMIG));
            }
        }
    }

    private void overtime(UUID orgId, List<Emp> staff, YearMonth month, Map<String, BigDecimal> v, List<Check> out) {
        Set<UUID> ids = new HashSet<>();
        staff.forEach(e -> ids.add(e.id()));
        Map<UUID, String> names = new HashMap<>();
        staff.forEach(e -> names.put(e.id(), e.name()));
        BigDecimal quota = v.get(OVERTIME_ANNUAL_HOURS);
        BigDecimal max = v.get(OVERTIME_ANNUAL_HOURS_MAX);
        if (quota != null) {
            // The year's overtime up to the end of the month, from the timesheets managers validated.
            Map<UUID, BigDecimal> year = new HashMap<>();
            jdbc.query("""
                    SELECT t.employee_id, SUM(d.overtime_25 + d.overtime_50 + d.overtime_100) AS h
                    FROM hr_timesheet t JOIN hr_timesheet_day d ON d.timesheet_id = t.id
                    WHERE t.organization_id = ? AND t.status = 'VALIDATED' AND d.work_date BETWEEN ? AND ?
                    GROUP BY t.employee_id
                    """, rs -> { year.put(rs.getObject("employee_id", UUID.class), rs.getBigDecimal("h")); },
                    orgId, LocalDate.of(month.getYear(), 1, 1), month.atEndOfMonth());
            year.forEach((id, h) -> {
                if (!ids.contains(id) || h == null || h.signum() == 0) return;
                // Décret 2-04-570, art. 2: 80 h a year; 20 more after consulting the staff representatives; never past 100 h.
                if (max != null && h.compareTo(max) > 0) {
                    out.add(new Check("OVERTIME_YEAR", "ABOVE_MAX", "ERROR", id, names.get(id), h, max, List.of(), null, REF_QUOTA));
                } else if (h.compareTo(quota) > 0) {
                    out.add(new Check("OVERTIME_YEAR", "NEEDS_CONSULTATION", "WARNING", id, names.get(id), h, quota, List.of(), null, REF_QUOTA));
                } else if (h.compareTo(quota.multiply(QUOTA_WARNING)) >= 0) {
                    out.add(new Check("OVERTIME_YEAR", "NEAR_QUOTA", "WARNING", id, names.get(id), h, quota, List.of(), null, REF_QUOTA));
                }
            });
        }
        BigDecimal dayMax = v.get(WORK_DAY_MAX_HOURS);
        if (dayMax != null) {
            // Each day of the month, sent or validated, whose hours (normal and overtime) pass the daily maximum.
            jdbc.query("""
                    SELECT t.employee_id, d.work_date, d.hours + d.overtime_25 + d.overtime_50 + d.overtime_100 AS h
                    FROM hr_timesheet t JOIN hr_timesheet_day d ON d.timesheet_id = t.id
                    WHERE t.organization_id = ? AND t.status IN ('SUBMITTED', 'VALIDATED') AND d.work_date BETWEEN ? AND ?
                      AND d.hours + d.overtime_25 + d.overtime_50 + d.overtime_100 > ?
                    ORDER BY d.work_date
                    """, rs -> {
                UUID id = rs.getObject("employee_id", UUID.class);
                if (ids.contains(id)) out.add(new Check("WORK_DAY", "OVER_DAY_MAX", "WARNING", id, names.get(id), rs.getBigDecimal("h"), dayMax,
                        List.of(), rs.getObject("work_date", LocalDate.class), REF_DAY));
            }, orgId, month.atDay(1), month.atEndOfMonth(), dayMax);
        }
    }

    static final String REF_RETENTION = "Loi n° 09-08, art. 3 ; délibération CNDP n° 298-AU-2014, art. 6 (durée nécessaire à la finalité)";

    /**
     * Candidates not hired whose data is kept past the organization's retention period (warning, with how many); when the
     * organization has candidates but no period, an information that none is set.
     */
    private void candidateRetention(UUID orgId, List<Check> out) {
        Integer kept = jdbc.queryForObject("SELECT count(*) FROM hr_candidate WHERE organization_id = ? AND purged_at IS NULL AND stage <> 'HIRED'",
                Integer.class, orgId);
        if (kept == null || kept == 0) return;
        BigDecimal months = recruitment.retentionMonths(orgId);
        if (months == null) {
            out.add(new Check("CANDIDATE_RETENTION", "NOT_SET", "INFO", null, null, null, null, List.of(RecruitmentService.RETENTION), null, REF_RETENTION));
            return;
        }
        int due = recruitment.due(orgId, months).size();
        if (due > 0) out.add(new Check("CANDIDATE_RETENTION", "DUE", "WARNING", null, null, BigDecimal.valueOf(due), months, List.of(), null, REF_RETENTION));
    }

    private void leaveBalances(List<Emp> staff, LocalDate last, List<Check> out) {
        Set<UUID> ids = new HashSet<>();
        staff.forEach(e -> ids.add(e.id()));
        for (HrLeaveDtos.Balance b : leave.balances(last)) {
            if (!ids.contains(b.employeeId()) || b.balance() == null || b.balance().signum() >= 0) continue;
            out.add(new Check("LEAVE_BALANCE", "NEGATIVE", "WARNING", b.employeeId(), b.employeeName(), b.balance(), BigDecimal.ZERO, List.of(),
                    null, REF_LEAVE));
        }
    }

    /**
     * What the payslip has to show and Bento does not have: the employer's name, address and CNSS affiliation number
     * (Settings → invoice template), and each employee's CIN, CNSS number, job and hire date.
     */
    private void payslipMentions(UUID orgId, List<Emp> staff, List<Check> out) {
        List<Map<String, Object>> t = jdbc.queryForList("""
                SELECT COALESCE(NULLIF(t.legal_name, ''), o.name) AS name, t.address, t.cnss
                FROM organization o LEFT JOIN invoice_template t ON t.organization_id = o.id AND t.deleted_at IS NULL
                WHERE o.id = ?
                """, orgId);
        Map<String, Object> er = t.isEmpty() ? Map.of() : t.get(0);
        List<String> missing = new ArrayList<>();
        if (blank(er.get("name"))) missing.add("employerName");
        if (blank(er.get("address"))) missing.add("employerAddress");
        if (blank(er.get("cnss"))) missing.add("employerCnss");
        if (!missing.isEmpty()) out.add(new Check("PAYSLIP_EMPLOYER", "MISSING", "WARNING", null, null, null, null, missing, null, REF_PAYSLIP));
        for (Emp e : staff) {
            List<String> m = new ArrayList<>();
            if (blank(e.cin())) m.add("cin");
            if (blank(e.cnss())) m.add("cnssNumber");
            if (blank(e.jobTitle())) m.add("jobTitle");
            if (e.hire() == null) m.add("hireDate");
            if (!m.isEmpty()) out.add(new Check("PAYSLIP_EMPLOYEE", "MISSING", "WARNING", e.id(), e.name(), null, null, m, null, REF_PAYSLIP));
        }
    }

    private static boolean blank(Object o) {
        return o == null || o.toString().isBlank();
    }
}
