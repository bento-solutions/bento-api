package com.bento.crm.payroll;

import com.bento.crm.common.context.TenantContext;
import com.bento.crm.common.exception.ResourceNotFoundException;
import com.bento.crm.ledger.repository.LedgerCostCenterRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.UUID;

/** The organization's employees: who they are, their contract and their monthly gross salary. */
@Service
@RequiredArgsConstructor
public class EmployeeService {

    private static final String SELECT = """
            SELECT e.*, c.code AS cc_code, c.name AS cc_name FROM employee e
            LEFT JOIN ledger_cost_center c ON c.id = e.cost_center_id
            """;

    private final JdbcTemplate jdbc;
    private final LedgerCostCenterRepository costCenters;
    private final HrService hr;
    private final FamilyService families;

    private static UUID org() {
        return TenantContext.getCurrentOrganizationId();
    }

    /** Every employee, for lists and pickers (REST and MCP). Bank details, address and insurance number: only on {@link #get}. */
    public List<PayrollDtos.Employee> list() {
        return list(false);
    }

    /** privateDetails: with the bank details, address and insurance number (the Excel export, for whoever can open the records). */
    List<PayrollDtos.Employee> list(boolean privateDetails) {
        Map<UUID, List<PayrollDtos.AllowanceDto>> allowances = allowances(org(), null);
        Map<UUID, HrDtos.Profile> profiles = new HashMap<>(hr.profiles(org(), null));
        if (!privateDetails) profiles.replaceAll((id, p) -> p.withoutPrivateDetails());
        Map<UUID, FamilyRules.Situation> family = families.current(org(), null);
        return jdbc.query(SELECT + " WHERE e.organization_id = ? AND e.deleted_at IS NULL ORDER BY e.last_name, e.first_name",
                (rs, i) -> map(rs, LocalDate.now(), allowances, profiles, family), org());
    }

    public PayrollDtos.Employee get(UUID id) {
        Map<UUID, List<PayrollDtos.AllowanceDto>> allowances = allowances(org(), id);
        Map<UUID, HrDtos.Profile> profiles = hr.profiles(org(), id);
        Map<UUID, FamilyRules.Situation> family = families.current(org(), id);
        List<PayrollDtos.Employee> found = jdbc.query(SELECT + " WHERE e.organization_id = ? AND e.id = ? AND e.deleted_at IS NULL",
                (rs, i) -> map(rs, LocalDate.now(), allowances, profiles, family), org(), id);
        if (found.isEmpty()) throw new ResourceNotFoundException("Employee not found");
        return found.get(0);
    }

    /** The recurring allowances of the organization's employees (or of one), by employee, in order. */
    Map<UUID, List<PayrollDtos.AllowanceDto>> allowances(UUID orgId, UUID employeeId) {
        Map<UUID, List<PayrollDtos.AllowanceDto>> out = new HashMap<>();
        jdbc.query("SELECT * FROM employee_allowance WHERE organization_id = ? AND deleted_at IS NULL"
                        + (employeeId == null ? "" : " AND employee_id = ?") + " ORDER BY position, created_at",
                rs -> {
                    out.computeIfAbsent(rs.getObject("employee_id", UUID.class), k -> new ArrayList<>()).add(new PayrollDtos.AllowanceDto(
                            rs.getObject("id", UUID.class), rs.getString("label"), rs.getBigDecimal("amount"), rs.getBoolean("taxable"),
                            rs.getBoolean("cnss_subject"), flag(rs, "in_seniority_base", rs.getBoolean("taxable")),
                            flag(rs, "in_overtime_base", rs.getBoolean("taxable"))));
                }, employeeId == null ? new Object[]{orgId} : new Object[]{orgId, employeeId});
        return out;
    }

    @Transactional
    public PayrollDtos.Employee save(UUID id, PayrollDtos.EmployeeRequest r) {
        UUID orgId = org();
        String first = required(r.firstName(), "First name is required");
        String last = required(r.lastName(), "Last name is required");
        if (r.hireDate() == null) throw new IllegalArgumentException("Hire date is required");
        if (r.exitDate() != null && r.exitDate().isBefore(r.hireDate())) {
            throw new IllegalArgumentException("The exit date cannot be before the hire date");
        }
        String contract = r.contractType() == null || r.contractType().isBlank() ? "CDI" : r.contractType().trim().toUpperCase(Locale.ROOT);
        if (!PayrollDtos.CONTRACT_TYPES.contains(contract)) throw new IllegalArgumentException("Unknown contract type: " + contract);
        BigDecimal gross = r.monthlyGross() == null ? BigDecimal.ZERO : r.monthlyGross().setScale(2, RoundingMode.HALF_UP);
        if (gross.signum() < 0) throw new IllegalArgumentException("The monthly gross salary cannot be negative");
        int dependents = r.dependents() == null ? 0 : r.dependents();
        if (dependents < 0 || dependents > PayrollRules.MAX_DEPENDENTS) {
            throw new IllegalArgumentException("Dependents are between 0 and " + PayrollRules.MAX_DEPENDENTS);
        }
        String marital = blank(r.maritalStatus()) == null ? null : r.maritalStatus().trim().toUpperCase(Locale.ROOT);
        if (marital != null && !PayrollDtos.MARITAL_STATUSES.contains(marital)) {
            throw new IllegalArgumentException("Unknown marital status: " + marital);
        }
        if (r.seniorityDate() != null && r.seniorityDate().isAfter(r.hireDate())) {
            throw new IllegalArgumentException("The seniority date cannot be after the hire date");
        }
        List<PayrollDtos.AllowanceDto> allowances = r.allowances() == null ? null : validAllowances(r.allowances());
        BigDecimal cimrEmployee = rate(r.cimrEmployeeRate(), "CIMR employee rate");
        BigDecimal cimrEmployer = rate(r.cimrEmployerRate(), "CIMR employer rate");
        BigDecimal homeLoan = amount(r.irHomeLoanInterest(), "home-loan interest");
        BigDecimal pension = amount(r.irVoluntaryPension(), "voluntary pension contribution");
        if (r.costCenterId() != null) {
            costCenters.findByOrganizationIdAndId(orgId, r.costCenterId())
                    .orElseThrow(() -> new ResourceNotFoundException("Cost center not found"));
        }
        // Before the change: the career history records grade and salary changes.
        boolean isNew = id == null;
        UUID gradeBefore = null;
        BigDecimal salaryBefore = null;
        if (!isNew) {
            List<Object[]> old = jdbc.query("SELECT grade_id, monthly_gross, dependents, marital_status FROM employee WHERE organization_id = ? AND id = ? AND deleted_at IS NULL",
                    (rs, i) -> new Object[]{rs.getObject(1, UUID.class), rs.getBigDecimal(2), rs.getInt(3), rs.getString(4)}, orgId, id);
            if (old.isEmpty()) throw new ResourceNotFoundException("Employee not found");
            gradeBefore = (UUID) old.get(0)[0];
            salaryBefore = (BigDecimal) old.get(0)[1];
            // Worked out from the family records: a form sends the worked-out values back, the typed ones stay as they were.
            FamilyRules.Situation family = families.current(orgId, id).getOrDefault(id, FamilyRules.Situation.TYPED);
            if (family.dependents() != null) dependents = (Integer) old.get(0)[2];
            if (family.maritalStatus() != null) marital = (String) old.get(0)[3];
        }
        Object[] values = {first, last, blank(r.cin()) == null ? null : blank(r.cin()).toUpperCase(Locale.ROOT), blank(r.cnssNumber()),
                blank(r.jobTitle()), blank(r.department()), contract, r.hireDate(), r.exitDate(), gross, r.costCenterId(),
                blank(r.email()), blank(r.phone()), blank(r.notes()), dependents, marital, r.seniorityDate()};
        try {
            if (id == null) {
                id = jdbc.queryForObject("""
                        INSERT INTO employee (first_name, last_name, cin, cnss_number, job_title, department, contract_type, hire_date,
                                              exit_date, monthly_gross, cost_center_id, email, phone, notes, dependents, marital_status,
                                              seniority_date, organization_id)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id
                        """, UUID.class, append(values, orgId));
            } else {
                int n = jdbc.update("""
                        UPDATE employee SET first_name = ?, last_name = ?, cin = ?, cnss_number = ?, job_title = ?, department = ?,
                            contract_type = ?, hire_date = ?, exit_date = ?, monthly_gross = ?, cost_center_id = ?, email = ?,
                            phone = ?, notes = ?, dependents = ?, marital_status = ?, seniority_date = ?, updated_at = now(), version = version + 1
                        WHERE organization_id = ? AND id = ? AND deleted_at IS NULL
                        """, append(append(values, orgId), id));
                if (n == 0) throw new ResourceNotFoundException("Employee not found");
            }
        } catch (DuplicateKeyException e) {
            throw new IllegalArgumentException("Another employee already has this CIN");
        }
        // CIMR and IR deductions (V63): a request without any of them (older clients) keeps them as they are.
        if (r.cimrNumber() != null || r.cimrEmployeeRate() != null || r.cimrEmployerRate() != null || r.irHomeLoanInterest() != null
                || r.irVoluntaryPension() != null) {
            jdbc.update("""
                    UPDATE employee SET cimr_number = ?, cimr_employee_rate = ?, cimr_employer_rate = ?, ir_home_loan_interest = ?,
                        ir_voluntary_pension = ? WHERE organization_id = ? AND id = ?
                    """, blank(r.cimrNumber()), cimrEmployee, cimrEmployer, homeLoan, pension, orgId, id);
        }
        HrDtos.ProfileRequest profile = r.profile();
        if (profile != null) hr.saveProfile(orgId, id, profile);
        UUID gradeAfter = profile != null ? profile.gradeId() : gradeBefore;
        if (!isNew || gradeAfter != null || gross.signum() > 0) {
            hr.recordChange(orgId, id, isNew, r.hireDate(), gradeBefore, salaryBefore, gradeAfter, gross,
                    profile == null ? null : profile.bracketOverrideReason(), profile == null ? null : profile.changeNote());
        }
        hr.syncCostCenters(orgId); // an employee in a unit posts to the unit's cost centre
        if (allowances != null) {
            jdbc.update("UPDATE employee_allowance SET deleted_at = now() WHERE organization_id = ? AND employee_id = ? AND deleted_at IS NULL",
                    orgId, id);
            int pos = 0;
            for (PayrollDtos.AllowanceDto a : allowances) {
                jdbc.update("INSERT INTO employee_allowance (organization_id, employee_id, label, amount, taxable, cnss_subject, position,"
                        + " in_seniority_base, in_overtime_base) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)", orgId, id, a.label(), a.amount(),
                        a.taxable(), a.cnssSubject(), pos++, a.inSeniorityBase() == null ? a.taxable() : a.inSeniorityBase(),
                        a.inOvertimeBase() == null ? a.taxable() : a.inOvertimeBase());
            }
        }
        return get(id);
    }

    @Transactional
    public void delete(UUID id) {
        int n = jdbc.update("UPDATE employee SET deleted_at = now() WHERE organization_id = ? AND id = ? AND deleted_at IS NULL", org(), id);
        if (n == 0) throw new ResourceNotFoundException("Employee not found");
    }

    /** A rate between 0 and 1 (0.06 for 6 %), or null. */
    private static BigDecimal rate(BigDecimal v, String what) {
        if (v == null || v.signum() == 0) return null;
        if (v.signum() < 0 || v.compareTo(BigDecimal.ONE) >= 0) {
            throw new IllegalArgumentException("The " + what + " is between 0 and 1 (0.06 for 6 %)");
        }
        return v;
    }

    private static BigDecimal amount(BigDecimal v, String what) {
        if (v == null || v.signum() == 0) return null;
        if (v.signum() < 0) throw new IllegalArgumentException("The monthly " + what + " cannot be negative");
        return v.setScale(2, RoundingMode.HALF_UP);
    }

    private static List<PayrollDtos.AllowanceDto> validAllowances(List<PayrollDtos.AllowanceDto> in) {
        List<PayrollDtos.AllowanceDto> out = new ArrayList<>();
        for (PayrollDtos.AllowanceDto a : in) {
            if (a == null) continue;
            String label = required(a.label(), "Each allowance needs a label");
            BigDecimal amount = a.amount() == null ? BigDecimal.ZERO : a.amount().setScale(2, RoundingMode.HALF_UP);
            if (amount.signum() <= 0) throw new IllegalArgumentException("An allowance's amount must be above zero");
            out.add(new PayrollDtos.AllowanceDto(null, label, amount, a.taxable(), a.cnssSubject()));
        }
        return out;
    }

    static PayrollDtos.Employee map(ResultSet rs, LocalDate today, Map<UUID, List<PayrollDtos.AllowanceDto>> allowances,
                                    Map<UUID, HrDtos.Profile> profiles, Map<UUID, FamilyRules.Situation> families) throws SQLException {
        LocalDate exit = rs.getObject("exit_date", LocalDate.class);
        UUID id = rs.getObject("id", UUID.class);
        FamilyRules.Situation family = families.getOrDefault(id, FamilyRules.Situation.TYPED);
        return new PayrollDtos.Employee(id, rs.getString("first_name"), rs.getString("last_name"),
                rs.getString("cin"), rs.getString("cnss_number"), rs.getString("job_title"), rs.getString("department"),
                rs.getString("contract_type"), rs.getObject("hire_date", LocalDate.class), exit, rs.getBigDecimal("monthly_gross"),
                rs.getObject("cost_center_id", UUID.class), rs.getString("cc_code"), rs.getString("cc_name"), rs.getString("email"),
                rs.getString("phone"), rs.getString("notes"), exit == null || exit.isAfter(today),
                family.dependents() == null ? rs.getInt("dependents") : family.dependents(),
                family.maritalStatus() == null ? rs.getString("marital_status") : family.maritalStatus(), rs.getObject("seniority_date", LocalDate.class),
                allowances.getOrDefault(id, List.of()), rs.getString("cimr_number"), rs.getBigDecimal("cimr_employee_rate"),
                rs.getBigDecimal("cimr_employer_rate"), rs.getBigDecimal("ir_home_loan_interest"), rs.getBigDecimal("ir_voluntary_pension"),
                profiles.get(id), family.dependents() != null, family.maritalStatus() != null);
    }

    private static String required(String s, String message) {
        String v = blank(s);
        if (v == null) throw new IllegalArgumentException(message);
        return v;
    }

    private static String blank(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    private static Object[] append(Object[] a, Object v) {
        Object[] out = java.util.Arrays.copyOf(a, a.length + 1);
        out[a.length] = v;
        return out;
    }

    /** A V72 flag of an allowance; a row from before it (null) follows taxable. */
    private static boolean flag(java.sql.ResultSet rs, String column, boolean otherwise) throws java.sql.SQLException {
        boolean v = rs.getBoolean(column);
        return rs.wasNull() ? otherwise : v;
    }
}
