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
import java.util.List;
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

    private static UUID org() {
        return TenantContext.getCurrentOrganizationId();
    }

    public List<PayrollDtos.Employee> list() {
        return jdbc.query(SELECT + " WHERE e.organization_id = ? AND e.deleted_at IS NULL ORDER BY e.last_name, e.first_name",
                (rs, i) -> map(rs, LocalDate.now()), org());
    }

    public PayrollDtos.Employee get(UUID id) {
        List<PayrollDtos.Employee> found = jdbc.query(SELECT + " WHERE e.organization_id = ? AND e.id = ? AND e.deleted_at IS NULL",
                (rs, i) -> map(rs, LocalDate.now()), org(), id);
        if (found.isEmpty()) throw new ResourceNotFoundException("Employee not found");
        return found.get(0);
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
        if (r.costCenterId() != null) {
            costCenters.findByOrganizationIdAndId(orgId, r.costCenterId())
                    .orElseThrow(() -> new ResourceNotFoundException("Cost center not found"));
        }
        Object[] values = {first, last, blank(r.cin()) == null ? null : blank(r.cin()).toUpperCase(Locale.ROOT), blank(r.cnssNumber()),
                blank(r.jobTitle()), blank(r.department()), contract, r.hireDate(), r.exitDate(), gross, r.costCenterId(),
                blank(r.email()), blank(r.phone()), blank(r.notes()), dependents};
        try {
            if (id == null) {
                id = jdbc.queryForObject("""
                        INSERT INTO employee (first_name, last_name, cin, cnss_number, job_title, department, contract_type, hire_date,
                                              exit_date, monthly_gross, cost_center_id, email, phone, notes, dependents, organization_id)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id
                        """, UUID.class, append(values, orgId));
            } else {
                int n = jdbc.update("""
                        UPDATE employee SET first_name = ?, last_name = ?, cin = ?, cnss_number = ?, job_title = ?, department = ?,
                            contract_type = ?, hire_date = ?, exit_date = ?, monthly_gross = ?, cost_center_id = ?, email = ?,
                            phone = ?, notes = ?, dependents = ?, updated_at = now(), version = version + 1
                        WHERE organization_id = ? AND id = ? AND deleted_at IS NULL
                        """, append(append(values, orgId), id));
                if (n == 0) throw new ResourceNotFoundException("Employee not found");
            }
        } catch (DuplicateKeyException e) {
            throw new IllegalArgumentException("Another employee already has this CIN");
        }
        return get(id);
    }

    @Transactional
    public void delete(UUID id) {
        int n = jdbc.update("UPDATE employee SET deleted_at = now() WHERE organization_id = ? AND id = ? AND deleted_at IS NULL", org(), id);
        if (n == 0) throw new ResourceNotFoundException("Employee not found");
    }

    static PayrollDtos.Employee map(ResultSet rs, LocalDate today) throws SQLException {
        LocalDate exit = rs.getObject("exit_date", LocalDate.class);
        return new PayrollDtos.Employee(rs.getObject("id", UUID.class), rs.getString("first_name"), rs.getString("last_name"),
                rs.getString("cin"), rs.getString("cnss_number"), rs.getString("job_title"), rs.getString("department"),
                rs.getString("contract_type"), rs.getObject("hire_date", LocalDate.class), exit, rs.getBigDecimal("monthly_gross"),
                rs.getObject("cost_center_id", UUID.class), rs.getString("cc_code"), rs.getString("cc_name"), rs.getString("email"),
                rs.getString("phone"), rs.getString("notes"), exit == null || exit.isAfter(today),
                rs.getInt("dependents"));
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
}
