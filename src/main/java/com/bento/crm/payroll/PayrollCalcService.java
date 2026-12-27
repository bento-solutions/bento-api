package com.bento.crm.payroll;

import com.bento.crm.common.context.TenantContext;
import com.bento.crm.common.exception.ResourceNotFoundException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Months calculated in Bento (CALCULATED mode). "Calculate the month" makes a DRAFT with a payslip per employee
 * employed that month; one-off items and variables can be added and the month recalculated; validation locks it
 * and posts its entry from the breakdown (one line per element and cost center) through {@link PayrollRunService},
 * keeping a payroll run with the totals so the bank clearing works as before.
 * Reopening reverses that entry and returns the month to DRAFT.
 */
@Service
@RequiredArgsConstructor
public class PayrollCalcService {

    private static final BigDecimal ZERO = BigDecimal.ZERO.setScale(2);

    private final JdbcTemplate jdbc;
    private final PayrollParameterService parameters;
    private final PayrollRunService runs;
    private final ObjectMapper objectMapper;
    private final PayrollElementService elements;
    private final HrTimeService time;
    private final PayrollAccountService accounts;
    private final HrService hr;
    private final HrLeaveService leave;
    private final FamilyService families;

    private static UUID org() {
        return TenantContext.getCurrentOrganizationId();
    }

    // ── Settings ──

    public PayrollDtos.Settings settings() {
        List<String> mode = jdbc.queryForList("SELECT mode FROM payroll_settings WHERE organization_id = ?", String.class, org());
        return new PayrollDtos.Settings(mode.isEmpty() ? "MANUAL" : mode.get(0));
    }

    @Transactional
    public PayrollDtos.Settings saveSettings(PayrollDtos.Settings s) {
        String mode = s == null || s.mode() == null ? "" : s.mode().trim().toUpperCase(Locale.ROOT);
        if (!PayrollDtos.MODES.contains(mode)) throw new IllegalArgumentException("The payroll mode is MANUAL or CALCULATED");
        jdbc.update("""
                INSERT INTO payroll_settings (organization_id, mode, updated_at, updated_by) VALUES (?, ?, now(), ?)
                ON CONFLICT (organization_id) DO UPDATE SET mode = EXCLUDED.mode, updated_at = now(), updated_by = EXCLUDED.updated_by
                """, org(), mode, currentUser());
        return settings();
    }

    // ── Runs ──

    public List<PayrollDtos.CalcRun> list(Integer year) {
        UUID orgId = org();
        String sql = "SELECT * FROM payroll_calc_run WHERE organization_id = ? AND deleted_at IS NULL"
                + (year == null ? "" : " AND period LIKE ?") + " ORDER BY period";
        Object[] args = year == null ? new Object[]{orgId} : new Object[]{orgId, year + "-%"};
        return jdbc.query(sql, (rs, i) -> rs.getObject("id", UUID.class), args).stream().map(id -> load(orgId, id, false)).toList();
    }

    public PayrollDtos.CalcRun get(UUID id) {
        return load(org(), id, true);
    }

    /** Calculates the month: a DRAFT with every employee employed that month. Refused if a parameter is not confirmed. */
    @Transactional
    public PayrollDtos.CalcRun calculate(PayrollDtos.CalcRunRequest r) {
        UUID orgId = org();
        if (!"CALCULATED".equals(settings().mode())) {
            throw new IllegalArgumentException("Switch the payroll to \"calculated in Bento\" in the payroll settings first");
        }
        YearMonth month = period(r == null ? null : r.period());
        if (Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM payroll_run WHERE organization_id = ? AND period = ? AND deleted_at IS NULL)",
                Boolean.class, orgId, month.toString()))) {
            throw new IllegalArgumentException("A payroll run already exists for " + month + ": delete it before calculating the month");
        }
        LocalDate payment = r.paymentDate() != null ? r.paymentDate() : month.atEndOfMonth();
        UUID id;
        try {
            id = jdbc.queryForObject("""
                    INSERT INTO payroll_calc_run (organization_id, period, payment_date, created_by) VALUES (?, ?, ?, ?) RETURNING id
                    """, UUID.class, orgId, month.toString(), payment, currentUser());
        } catch (DuplicateKeyException e) {
            throw new IllegalArgumentException(month + " is already calculated: open it and recalculate");
        }
        compute(orgId, id, month);
        return get(id);
    }

    /** Recalculates a DRAFT from the employees and parameters as they are now, keeping its items. */
    @Transactional
    public PayrollDtos.CalcRun recalculate(UUID id, LocalDate paymentDate) {
        UUID orgId = org();
        Row run = draft(orgId, id);
        if (paymentDate != null) jdbc.update("UPDATE payroll_calc_run SET payment_date = ? WHERE id = ?", paymentDate, id);
        compute(orgId, id, YearMonth.parse(run.period()));
        return get(id);
    }

    /** Replaces the DRAFT's one-off items and recalculates it. */
    @Transactional
    public PayrollDtos.CalcRun saveItems(UUID id, List<PayrollDtos.Item> items) {
        UUID orgId = org();
        Row run = draft(orgId, id);
        List<PayrollDtos.Item> valid = new ArrayList<>();
        for (PayrollDtos.Item i : items == null ? List.<PayrollDtos.Item>of() : items) {
            if (i == null) continue;
            String kind = i.kind() == null ? "" : i.kind().trim().toUpperCase(Locale.ROOT);
            if (!PayrollEngine.ITEM_KINDS.contains(kind)) throw new IllegalArgumentException("Unknown item: " + i.kind());
            if (i.employeeId() == null || !Boolean.TRUE.equals(jdbc.queryForObject(
                    "SELECT EXISTS (SELECT 1 FROM employee WHERE organization_id = ? AND id = ? AND deleted_at IS NULL)",
                    Boolean.class, orgId, i.employeeId()))) {
                throw new ResourceNotFoundException("Employee not found");
            }
            boolean byQuantity = kind.startsWith("OVERTIME_") || kind.equals("UNPAID_LEAVE_DAYS") || kind.equals(PayrollEngine.LEAVE_PAYOUT_DAYS);
            BigDecimal q;
            if (kind.equals(PayrollEngine.LEAVE_PAYOUT_DAYS)) {
                // HR's review of a leaver's paid leave: 0 is allowed (nothing owed).
                if (i.quantity() == null || i.quantity().signum() < 0) throw new IllegalArgumentException("The days of leave paid cannot be negative");
                q = i.quantity().setScale(2, RoundingMode.HALF_UP);
            } else {
                q = byQuantity ? positive(i.quantity(), "hours or days") : null;
            }
            BigDecimal a = byQuantity ? null : positive(i.amount(), "amount").setScale(2, RoundingMode.HALF_UP);
            String label = i.label() == null || i.label().isBlank() ? null : i.label().trim();
            valid.add(new PayrollDtos.Item(i.employeeId(), kind, label, q, a));
        }
        jdbc.update("DELETE FROM payslip_item WHERE organization_id = ? AND calc_run_id = ?", orgId, id);
        jdbc.update("DELETE FROM payroll_leave_payout WHERE organization_id = ? AND calc_run_id = ?", orgId, id);
        int pos = 0;
        java.util.Set<UUID> payouts = new java.util.HashSet<>();
        for (PayrollDtos.Item i : valid) {
            if (i.kind().equals(PayrollEngine.LEAVE_PAYOUT_DAYS)) {
                if (!payouts.add(i.employeeId())) throw new IllegalArgumentException("One figure of leave paid per employee");
                jdbc.update("INSERT INTO payroll_leave_payout (organization_id, calc_run_id, employee_id, days, note) VALUES (?, ?, ?, ?, ?)",
                        orgId, id, i.employeeId(), i.quantity(), i.label());
                continue;
            }
            jdbc.update("""
                    INSERT INTO payslip_item (organization_id, calc_run_id, employee_id, kind, label, quantity, amount, position)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """, orgId, id, i.employeeId(), i.kind(), i.label(), i.quantity(), i.amount(), pos++);
        }
        compute(orgId, id, YearMonth.parse(run.period()));
        return get(id);
    }

    /** Replaces the DRAFT's variables (elements and product commissions) and recalculates it. */
    @Transactional
    public PayrollDtos.CalcRun saveVariables(UUID id, List<PayrollCoreDtos.Variable> variables) {
        UUID orgId = org();
        Row run = draft(orgId, id);
        elements.replaceVariables(orgId, id, variables);
        compute(orgId, id, YearMonth.parse(run.period()));
        return get(id);
    }

    /** Adds a spreadsheet's variables to the DRAFT and recalculates it; nothing is added when a row is wrong. */
    @Transactional
    public PayrollCoreDtos.ImportResult importVariables(UUID id, String filename, byte[] bytes) {
        UUID orgId = org();
        Row run = draft(orgId, id);
        PayrollCoreDtos.ImportResult r = elements.importVariables(orgId, id, filename, bytes);
        if (r.added() > 0) compute(orgId, id, YearMonth.parse(run.period()));
        return r;
    }

    /** The calculated month whose validation posted this payroll run (from its journal entry), if any. */
    public PayrollDtos.CalcRun byPayrollRun(UUID payrollRunId) {
        UUID orgId = org();
        List<UUID> found = jdbc.queryForList("SELECT id FROM payroll_calc_run WHERE organization_id = ? AND payroll_run_id = ? AND deleted_at IS NULL",
                UUID.class, orgId, payrollRunId);
        if (found.isEmpty()) throw new ResourceNotFoundException("No calculated month posted this payroll run");
        return load(orgId, found.get(0), false);
    }

    /**
     * Locks the month and posts its payroll entry: one line per element and cost center, from the breakdown.
     * The month is recalculated first: time confirmed, leave approved or a salary changed since the last calculation would
     * otherwise be left out. When the figures change, the new draft is kept and validation is refused so HR reviews them.
     */
    @Transactional(noRollbackFor = DraftChangedException.class)
    public PayrollDtos.CalcRun validate(UUID id) {
        UUID orgId = org();
        Row run = draft(orgId, id);
        time.requireConfirmed(orgId, YearMonth.parse(run.period()));
        String before = fingerprint(orgId, id);
        compute(orgId, id, YearMonth.parse(run.period()));
        if (!before.equals(fingerprint(orgId, id))) {
            throw new DraftChangedException("The payslips changed since the last calculation (time, leave, salaries or settings): "
                    + "review the recalculated month, then validate again");
        }
        PayrollDtos.CalcRun c = load(orgId, id, true);
        if (c.payslips().isEmpty()) throw new IllegalArgumentException("No payslip to validate: no employee was employed in " + run.period());
        PayrollDtos.Run posted = runs.postCalculated(new PayrollDtos.RunRequest(run.period(), YearMonth.parse(run.period()).atEndOfMonth(),
                c.grossSalaries(), c.employeeSocial(), c.incomeTax(), c.advances(), c.employerSocial(), List.of(),
                "Paie calculée dans Bento (" + c.employees() + " bulletins)"), accounts.entryLines(orgId, id, run.period()));
        jdbc.update("""
                UPDATE payroll_calc_run SET status = 'VALIDATED', payroll_run_id = ?, validated_at = now(), validated_by = ?,
                    updated_at = now(), version = version + 1 WHERE id = ?
                """, posted.id(), currentUser(), id);
        return get(id);
    }

    /** Reverses the entry (refused when its period is locked) and returns the month to DRAFT. */
    @Transactional
    public PayrollDtos.CalcRun reopen(UUID id) {
        UUID orgId = org();
        Row run = lock(orgId, id);
        if (!"VALIDATED".equals(run.status())) throw new IllegalArgumentException("Only a validated month can be reopened");
        // The CNSS bordereau, the IR payment and the annual DTS were made from these payslips: changing them now would leave
        // the filed declarations wrong.
        List<String> filed = jdbc.queryForList("""
                SELECT kind FROM payroll_declaration WHERE organization_id = ? AND status IN ('FILED', 'PAID')
                    AND (period = ? OR (kind = 'DTS_ANNUAL' AND period = ?)) ORDER BY kind
                """, String.class, orgId, run.period(), run.period().substring(0, 4));
        if (!filed.isEmpty()) {
            throw new IllegalStateException("This month's declarations are already filed or paid (" + String.join(", ", filed)
                    + "): it cannot be reopened. Record the correction in a later month");
        }
        jdbc.update("""
                UPDATE payroll_calc_run SET status = 'DRAFT', payroll_run_id = NULL, validated_at = NULL, validated_by = NULL,
                    updated_at = now(), version = version + 1 WHERE id = ?
                """, id);
        if (run.payrollRunId() != null) runs.reverseAndDelete(run.payrollRunId());
        return get(id);
    }

    @Transactional
    public void delete(UUID id) {
        UUID orgId = org();
        draft(orgId, id);
        jdbc.update("UPDATE payroll_calc_run SET deleted_at = now() WHERE id = ?", id);
    }

    /** Validation found different figures after recalculating: the new draft is kept (no rollback), the 409 asks for a review. */
    static class DraftChangedException extends IllegalStateException {
        DraftChangedException(String message) { super(message); }
    }

    /** What each payslip of the run pays and costs, to tell whether a recalculation changed anything. */
    private String fingerprint(UUID orgId, UUID runId) {
        return jdbc.queryForObject("""
                SELECT coalesce(string_agg(employee_id::text || ':' || gross || ':' || net_pay || ':' || ir || ':' || employer_total
                    || ':' || coalesce(days_worked::text, ''), ',' ORDER BY employee_id), '')
                FROM payslip WHERE organization_id = ? AND calc_run_id = ?
                """, String.class, orgId, runId);
    }

    // ── Calculation ──

    /** Recalculates every payslip of the run; refused (and nothing saved) when a parameter is missing. */
    private void compute(UUID orgId, UUID runId, YearMonth month) {
        PayrollParameters p = parameters.at(orgId, month.atEndOfMonth());
        Map<UUID, List<PayrollEngine.Item>> items = new HashMap<>();
        jdbc.query("SELECT * FROM payslip_item WHERE organization_id = ? AND calc_run_id = ? ORDER BY position", rs -> {
            items.computeIfAbsent(rs.getObject("employee_id", UUID.class), k -> new ArrayList<>()).add(new PayrollEngine.Item(
                    rs.getString("kind"), rs.getString("label"), rs.getBigDecimal("quantity"), rs.getBigDecimal("amount")));
        }, orgId, runId);
        jdbc.query("SELECT * FROM payroll_leave_payout WHERE organization_id = ? AND calc_run_id = ?", rs -> {
            items.computeIfAbsent(rs.getObject("employee_id", UUID.class), k -> new ArrayList<>()).add(new PayrollEngine.Item(
                    PayrollEngine.LEAVE_PAYOUT_DAYS, rs.getString("note"), rs.getBigDecimal("days"), null));
        }, orgId, runId);
        // HR step 2: the salary in force at the month's end and the cost centre of the employee's unit.
        List<PayrollEngine.EmployeeInput> staff = hr.forPayroll(orgId, month, employees(orgId, month));
        // HR step 3: approved leave and sick leave give the days off the gross and what the payslip shows.
        Map<UUID, HrLeaveDtos.PayrollMonth> absences = leave.forPayroll(orgId, month, staff);
        // HR step 4: the validated overtime of a month whose time HR has confirmed.
        Map<UUID, List<PayrollEngine.Item>> overtime = time.forPayroll(orgId, month);
        Map<String, PayrollElementService.Def> defs = elements.definitions(orgId);
        Map<UUID, List<PayrollEngine.Element>> els = elements.resolve(orgId, runId, staff, defs, p, hr.departments(orgId), hr.housing(orgId));
        Map<String, String[]> accountOf = accounts.accounts(orgId, defs);
        String[] back = accountOf.get(PayrollElementService.HOUSING_BENEFIT_BACK);
        if ((back == null || back[1] == null) && els.values().stream().flatMap(List::stream)
                .anyMatch(x -> PayrollElementService.HOUSING_BENEFIT_BACK.equals(x.code()))) {
            throw new IllegalArgumentException("Choose the account credited for housing benefits in kind (Payroll settings, Accounts) "
                    + "before calculating the month");
        }
        List<PayrollEngine.Result> results = new ArrayList<>();
        java.util.Set<UUID> proposedPayout = new java.util.HashSet<>();
        for (PayrollEngine.EmployeeInput e : staff) {
            List<PayrollEngine.Item> own = new ArrayList<>(items.getOrDefault(e.id(), List.of()));
            HrLeaveDtos.PayrollMonth away = absences.get(e.id());
            if (away != null) own.addAll(away.items());
            own.addAll(overtime.getOrDefault(e.id(), List.of()));
            // A leaver's paid leave (art. 251-252): HR's own figure wins (0 included); else Bento proposes the balance.
            boolean typed = own.stream().anyMatch(i -> PayrollEngine.LEAVE_PAYOUT_DAYS.equals(i.kind()));
            if (!typed && away != null && away.payoutDays() != null && away.payoutDays().signum() > 0) {
                own.add(new PayrollEngine.Item(PayrollEngine.LEAVE_PAYOUT_DAYS, "Proposé d'après le solde de congés", away.payoutDays(), null));
                proposedPayout.add(e.id());
            }
            // Paid partly by commission or piece rate: the seniority base of the three previous months (art. 354).
            if (els.getOrDefault(e.id(), List.of()).stream().anyMatch(x -> x.variablePay() && x.amount() != null && x.amount().signum() > 0)) {
                BigDecimal average = seniorityAverage(orgId, e.id(), month);
                if (average != null) own.add(new PayrollEngine.Item(PayrollEngine.SENIORITY_AVERAGE, null, null, average));
            }
            PayrollEngine.Result r = PayrollEngine.calculate(e, own, els.getOrDefault(e.id(), List.of()), p, month);
            if (r != null) results.add(r);
        }
        p.check();

        jdbc.update("DELETE FROM payslip WHERE organization_id = ? AND calc_run_id = ?", orgId, runId);
        for (PayrollEngine.Result r : results) {
            PayrollEngine.EmployeeInput e = r.employee();
            HrLeaveDtos.PayrollMonth away = absences.get(e.id());
            UUID slip = jdbc.queryForObject("""
                    INSERT INTO payslip (organization_id, calc_run_id, employee_id, employee_name, cin, cnss_number, job_title,
                        marital_status, dependents, hire_date, contract_type, cost_center_id, base_salary, days_worked, days_in_month,
                        seniority_years, seniority_rate, gross, gross_cnss, cnss_employee, amo_employee, pro_expenses, net_taxable,
                        ir_before_family, family_deduction, ir, non_taxable, advances, net_pay, cnss_employer, amo_employer,
                        family_allowance, training_tax, employer_total, warnings, cimr_employee, cimr_employer, ir_deductions, department,
                        cimr_number, days_present, paid_leave_days, paid_leave_balance, sick_days_employer, sick_days_cnss,
                        sick_days_unpaid, other_absence_days, seniority_base, leave_payout_days)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?,
                            ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    RETURNING id
                    """, UUID.class, orgId, runId, e.id(), e.name(), e.cin(), e.cnssNumber(), e.jobTitle(), e.maritalStatus(),
                    e.dependents(), e.hireDate(), e.contractType(), e.costCenterId(), e.baseSalary(), r.daysWorked(), r.daysInMonth(),
                    r.seniorityYears(), r.seniorityRate(), r.gross(), r.grossCnss(), r.cnssEmployee(), r.amoEmployee(), r.proExpenses(),
                    r.netTaxable(), r.irBeforeFamily(), r.familyDeduction(), r.ir(), r.nonTaxable(), r.advances(), r.netPay(),
                    r.cnssEmployer(), r.amoEmployer(), r.familyAllowance(), r.trainingTax(), r.employerTotal(),
                    warnings(r, proposedPayout.contains(e.id())), r.cimrEmployee(), r.cimrEmployer(), r.irDeductions(),
                    e.department(), e.cimrNumber(), away == null ? null : away.daysPresent(), away == null ? null : away.paidLeaveDays(),
                    away == null ? null : away.paidLeaveBalance(), away == null ? null : away.sickDaysEmployer(),
                    away == null ? null : away.sickDaysCnss(), away == null ? null : away.sickDaysUnpaid(),
                    away == null ? null : away.otherAbsenceDays(), r.seniorityBase(), r.leavePayoutDays());
            List<Object[]> lines = new ArrayList<>();
            for (PayrollEngine.Line l : r.lines()) {
                lines.add(new Object[]{slip, l.position(), l.code(), l.label(), l.section(), l.base(), l.rate(), l.quantity(), l.amount(),
                        l.parameterCode(), l.group()});
            }
            jdbc.batchUpdate("""
                    INSERT INTO payslip_line (payslip_id, position, code, label, section, base, rate, quantity, amount, parameter_code, grp)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, lines);
            accounts.saveBreakdown(orgId, runId, slip, e, PayrollAccountService.breakdown(r, defs, accountOf));
        }
        jdbc.update("UPDATE payroll_calc_run SET parameters_snapshot = ?::jsonb, calculated_at = now(), updated_at = now(), "
                + "version = version + 1 WHERE id = ?", snapshot(p), runId);
    }

    /** The payslip's warnings; a leave payout Bento proposed asks HR to check its days. */
    private static String warnings(PayrollEngine.Result r, boolean proposedPayout) {
        List<String> w = new ArrayList<>(r.warnings());
        if (proposedPayout) w.add("LEAVE_PAYOUT_TO_REVIEW");
        return w.isEmpty() ? null : String.join(",", w);
    }

    /**
     * The average seniority base of the employee's three previous validated months (art. 354), or null when Bento has none.
     * Months calculated before V72 have no stored base: their taxable gross less the bonus stands for it.
     */
    private BigDecimal seniorityAverage(UUID orgId, UUID employeeId, YearMonth month) {
        List<BigDecimal> bases = jdbc.queryForList("""
                SELECT coalesce(s.seniority_base, s.gross - coalesce((SELECT sum(l.amount) FROM payslip_line l
                    WHERE l.payslip_id = s.id AND l.code = 'SENIORITY'), 0))
                FROM payslip s JOIN payroll_calc_run r ON r.id = s.calc_run_id
                WHERE s.organization_id = ? AND s.employee_id = ? AND r.status = 'VALIDATED' AND r.deleted_at IS NULL
                    AND r.period >= ? AND r.period < ?
                ORDER BY r.period DESC LIMIT 3
                """, BigDecimal.class, orgId, employeeId, month.minusMonths(3).toString(), month.toString());
        if (bases.isEmpty()) return null;
        return bases.stream().reduce(BigDecimal.ZERO, BigDecimal::add)
                .divide(BigDecimal.valueOf(bases.size()), 2, java.math.RoundingMode.HALF_UP);
    }

    /** An allowance flag from V72; a row from before it (null) follows taxable. */
    private static boolean orTaxable(java.sql.ResultSet rs, String column) throws java.sql.SQLException {
        boolean v = rs.getBoolean(column);
        return rs.wasNull() ? rs.getBoolean("taxable") : v;
    }

    /** The employees employed some day of the month, with their recurring allowances. */
    List<PayrollEngine.EmployeeInput> employees(UUID orgId, YearMonth month) {
        Map<UUID, List<PayrollEngine.Allowance>> allowances = new HashMap<>();
        jdbc.query("SELECT * FROM employee_allowance WHERE organization_id = ? AND deleted_at IS NULL ORDER BY position", rs -> {
            allowances.computeIfAbsent(rs.getObject("employee_id", UUID.class), k -> new ArrayList<>()).add(new PayrollEngine.Allowance(
                    rs.getString("label"), rs.getBigDecimal("amount"), rs.getBoolean("taxable"), rs.getBoolean("cnss_subject"),
                    orTaxable(rs, "in_seniority_base"), orTaxable(rs, "in_overtime_base")));
        }, orgId);
        Map<UUID, FamilyRules.Situation> families = this.families.situations(orgId, null, month, month.atEndOfMonth());
        return jdbc.query("""
                SELECT * FROM employee WHERE organization_id = ? AND deleted_at IS NULL AND monthly_gross > 0
                    AND hire_date <= ? AND (exit_date IS NULL OR exit_date >= ?) ORDER BY last_name, first_name
                """, (rs, i) -> {
            UUID id = rs.getObject("id", UUID.class);
            // From the family records when there are some, as typed otherwise.
            FamilyRules.Situation family = families.getOrDefault(id, FamilyRules.Situation.TYPED);
            return new PayrollEngine.EmployeeInput(id, rs.getString("first_name") + " " + rs.getString("last_name"), rs.getString("cin"),
                    rs.getString("cnss_number"), rs.getString("job_title"),
                    family.maritalStatus() == null ? rs.getString("marital_status") : family.maritalStatus(),
                    family.dependents() == null ? rs.getInt("dependents") : family.dependents(),
                    rs.getObject("hire_date", LocalDate.class), rs.getObject("exit_date", LocalDate.class),
                    rs.getObject("seniority_date", LocalDate.class), rs.getString("contract_type"),
                    rs.getObject("cost_center_id", UUID.class), rs.getBigDecimal("monthly_gross"), allowances.getOrDefault(id, List.of()),
                    rs.getString("department"), rs.getString("cimr_number"), rs.getBigDecimal("cimr_employee_rate"),
                    rs.getBigDecimal("cimr_employer_rate"), rs.getBigDecimal("ir_home_loan_interest"), rs.getBigDecimal("ir_voluntary_pension"),
                    rs.getBigDecimal("weekly_hours"));
        }, orgId, month.atEndOfMonth(), month.atDay(1));
    }

    private String snapshot(PayrollParameters p) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("date", p.date().toString());
        s.put("values", p.values());
        s.put("scales", p.scales());
        try {
            return objectMapper.writeValueAsString(s);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("The parameters could not be recorded", e);
        }
    }

    // ── Loading ──

    record Row(UUID id, String period, String status, UUID payrollRunId) {}

    private Row lock(UUID orgId, UUID id) {
        List<Row> found = jdbc.query("""
                SELECT id, period, status, payroll_run_id FROM payroll_calc_run
                WHERE organization_id = ? AND id = ? AND deleted_at IS NULL FOR UPDATE
                """, (rs, i) -> new Row(rs.getObject("id", UUID.class), rs.getString("period"), rs.getString("status"),
                rs.getObject("payroll_run_id", UUID.class)), orgId, id);
        if (found.isEmpty()) throw new ResourceNotFoundException("Calculated payroll not found");
        return found.get(0);
    }

    private Row draft(UUID orgId, UUID id) {
        Row r = lock(orgId, id);
        if (!"DRAFT".equals(r.status())) throw new IllegalArgumentException("This month is validated: reopen it to change it");
        return r;
    }

    private PayrollDtos.CalcRun load(UUID orgId, UUID id, boolean details) {
        List<PayrollDtos.CalcRun> found = jdbc.query("""
                SELECT c.*, r.entry_id FROM payroll_calc_run c LEFT JOIN payroll_run r ON r.id = c.payroll_run_id
                WHERE c.organization_id = ? AND c.id = ? AND c.deleted_at IS NULL
                """, (rs, i) -> new PayrollDtos.CalcRun(rs.getObject("id", UUID.class), rs.getString("period"), rs.getString("status"),
                rs.getObject("payment_date", LocalDate.class), instant(rs.getTimestamp("calculated_at")),
                instant(rs.getTimestamp("validated_at")), rs.getObject("payroll_run_id", UUID.class), rs.getObject("entry_id", UUID.class),
                0, null, null, null, null, null, null, List.of(), List.of()), orgId, id);
        if (found.isEmpty()) throw new ResourceNotFoundException("Calculated payroll not found");
        PayrollDtos.CalcRun c = found.get(0);
        List<PayrollDtos.CalcPayslip> slips = payslips(orgId, id, details);
        BigDecimal gross = ZERO, social = ZERO, ir = ZERO, adv = ZERO, net = ZERO, employer = ZERO;
        for (PayrollDtos.CalcPayslip s : slips) {
            gross = gross.add(s.gross()).add(s.nonTaxable());
            social = social.add(s.cnssEmployee()).add(s.amoEmployee()).add(s.cimrEmployee());
            ir = ir.add(s.ir());
            adv = adv.add(s.advances());
            net = net.add(s.netPay());
            employer = employer.add(s.employerTotal());
        }
        List<PayrollDtos.Item> items = details ? new ArrayList<>(jdbc.query(
                "SELECT * FROM payslip_item WHERE organization_id = ? AND calc_run_id = ? ORDER BY position",
                (rs, i) -> new PayrollDtos.Item(rs.getObject("employee_id", UUID.class), rs.getString("kind"), rs.getString("label"),
                        rs.getBigDecimal("quantity"), rs.getBigDecimal("amount")), orgId, id)) : List.of();
        if (details) {
            items.addAll(jdbc.query("SELECT * FROM payroll_leave_payout WHERE organization_id = ? AND calc_run_id = ?",
                    (rs, i) -> new PayrollDtos.Item(rs.getObject("employee_id", UUID.class), PayrollEngine.LEAVE_PAYOUT_DAYS,
                            rs.getString("note"), rs.getBigDecimal("days"), null), orgId, id));
        }
        return new PayrollDtos.CalcRun(c.id(), c.period(), c.status(), c.paymentDate(), c.calculatedAt(), c.validatedAt(),
                c.payrollRunId(), c.entryId(), slips.size(), gross, social, ir, adv, net, employer, details ? slips : List.of(), items);
    }

    List<PayrollDtos.CalcPayslip> payslips(UUID orgId, UUID runId, boolean withLines) {
        Map<UUID, List<PayrollDtos.PayslipLine>> lines = new HashMap<>();
        if (withLines) {
            jdbc.query("""
                    SELECT l.* FROM payslip_line l JOIN payslip p ON p.id = l.payslip_id
                    WHERE p.organization_id = ? AND p.calc_run_id = ? ORDER BY l.position
                    """, rs -> {
                lines.computeIfAbsent(rs.getObject("payslip_id", UUID.class), k -> new ArrayList<>()).add(new PayrollDtos.PayslipLine(
                        rs.getInt("position"), rs.getString("code"), rs.getString("label"), rs.getString("section"),
                        rs.getBigDecimal("base"), rs.getBigDecimal("rate"), rs.getBigDecimal("quantity"), rs.getBigDecimal("amount"),
                        rs.getString("parameter_code"), rs.getString("grp")));
            }, orgId, runId);
        }
        return jdbc.query("SELECT * FROM payslip WHERE organization_id = ? AND calc_run_id = ? ORDER BY employee_name", (rs, i) -> {
            UUID id = rs.getObject("id", UUID.class);
            String w = rs.getString("warnings");
            return new PayrollDtos.CalcPayslip(id, rs.getObject("employee_id", UUID.class), rs.getString("employee_name"),
                    rs.getString("cin"), rs.getString("cnss_number"), rs.getString("job_title"), rs.getString("marital_status"),
                    rs.getInt("dependents"), rs.getObject("hire_date", LocalDate.class), rs.getString("contract_type"),
                    rs.getObject("cost_center_id", UUID.class), rs.getBigDecimal("base_salary"), rs.getInt("days_worked"),
                    rs.getInt("days_in_month"), rs.getInt("seniority_years"), rs.getBigDecimal("seniority_rate"), rs.getBigDecimal("gross"),
                    rs.getBigDecimal("gross_cnss"), rs.getBigDecimal("cnss_employee"), rs.getBigDecimal("amo_employee"),
                    rs.getBigDecimal("pro_expenses"), rs.getBigDecimal("net_taxable"), rs.getBigDecimal("ir_before_family"),
                    rs.getBigDecimal("family_deduction"), rs.getBigDecimal("ir"), rs.getBigDecimal("non_taxable"),
                    rs.getBigDecimal("advances"), rs.getBigDecimal("net_pay"), rs.getBigDecimal("cnss_employer"),
                    rs.getBigDecimal("amo_employer"), rs.getBigDecimal("family_allowance"), rs.getBigDecimal("training_tax"),
                    rs.getBigDecimal("employer_total"), w == null ? List.of() : Arrays.asList(w.split(",")),
                    lines.getOrDefault(id, List.of()), rs.getString("department"), rs.getString("cimr_number"),
                    rs.getBigDecimal("cimr_employee"), rs.getBigDecimal("cimr_employer"), rs.getBigDecimal("ir_deductions"),
                    (Integer) rs.getObject("days_present"), rs.getBigDecimal("paid_leave_days"), rs.getBigDecimal("paid_leave_balance"),
                    (Integer) rs.getObject("sick_days_employer"), (Integer) rs.getObject("sick_days_cnss"),
                    (Integer) rs.getObject("sick_days_unpaid"), rs.getBigDecimal("other_absence_days"),
                    rs.getBigDecimal("seniority_base"), rs.getBigDecimal("leave_payout_days"));
        }, orgId, runId);
    }

    // ── Helpers ──

    static YearMonth period(String period) {
        try {
            return YearMonth.parse(period == null ? "" : period.trim());
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("The period must be YYYY-MM");
        }
    }

    private static BigDecimal positive(BigDecimal v, String what) {
        if (v == null || v.signum() <= 0) throw new IllegalArgumentException("Each item needs " + what + " above zero");
        return v;
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    private static UUID currentUser() {
        Authentication a = SecurityContextHolder.getContext().getAuthentication();
        if (a == null || !(a.getPrincipal() instanceof String s)) return null;
        try {
            return UUID.fromString(s);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
