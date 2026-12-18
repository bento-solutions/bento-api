package com.bento.crm.payroll;

import com.bento.crm.common.context.TenantContext;
import com.bento.crm.common.exception.ResourceNotFoundException;
import com.bento.crm.ledger.repository.LedgerCostCenterRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.text.NumberFormat;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * HR plan step 2: the org chart (its units post payroll to their cost centre), grades with dated salary brackets, the
 * promotion grid, careers (a promotion applies on the 1st of the following month and can be cancelled until that month's
 * payroll is validated), the pay-bracket report and each employee's payroll history.
 */
@Service
@RequiredArgsConstructor
public class HrService {

    static final int MAX_LEVEL = 4;

    private final JdbcTemplate jdbc;
    private final LedgerCostCenterRepository costCenters;

    private static UUID org() {
        return TenantContext.getCurrentOrganizationId();
    }

    // ── Rules, kept pure for the tests ──

    /** A promotion decided on a day applies on the 1st of the following month: decided 14 March, paid from 1 April. */
    static LocalDate promotionDate(LocalDate decidedOn) {
        return decidedOn.withDayOfMonth(1).plusMonths(1);
    }

    static BigDecimal raised(BigDecimal salary, String raiseType, BigDecimal value) {
        BigDecimal out = "PERCENT".equals(raiseType) ? salary.multiply(BigDecimal.ONE.add(value)) : salary.add(value);
        return out.setScale(2, RoundingMode.HALF_UP);
    }

    /** 0 at the bracket's minimum, 100 at its maximum (below 0 or above 100 outside it); null without a range. */
    static BigDecimal position(BigDecimal salary, HrDtos.Bracket b) {
        if (b == null || salary == null || b.max().compareTo(b.min()) <= 0) return null;
        return salary.subtract(b.min()).multiply(BigDecimal.valueOf(100)).divide(b.max().subtract(b.min()), 1, RoundingMode.HALF_UP);
    }

    static String bracketStatus(BigDecimal salary, HrDtos.Bracket b) {
        if (b == null || salary == null) return "NO_BRACKET";
        if (salary.compareTo(b.min()) < 0) return "BELOW";
        if (salary.compareTo(b.max()) > 0) return "ABOVE";
        return "INSIDE";
    }

    static int monthsBetween(LocalDate from, LocalDate to) {
        if (from == null || to == null || to.isBefore(from)) return 0;
        return (int) ChronoUnit.MONTHS.between(from, to);
    }

    /** A grade or salary change as the payroll of a month reads it. */
    record Change(LocalDate effective, String status, UUID gradeBefore, UUID gradeAfter, BigDecimal salaryBefore,
                  BigDecimal salaryAfter) {}

    /**
     * The grade and salary in force at a month's end. The profile holds today's values: a change applied after the month
     * gives back its "before" values; a promotion still planned for that month or earlier gives its "after" values.
     */
    static Object[] at(UUID grade, BigDecimal salary, List<Change> changes, LocalDate monthEnd) {
        List<Change> sorted = changes.stream().filter(c -> !"CANCELLED".equals(c.status()) && c.salaryBefore() != null)
                .sorted(Comparator.comparing(Change::effective)).toList();
        for (Change c : sorted) {
            if ("APPLIED".equals(c.status()) && c.effective().isAfter(monthEnd)) return new Object[]{c.gradeBefore(), c.salaryBefore()};
        }
        Object[] out = {grade, salary};
        for (Change c : sorted) {
            if ("PLANNED".equals(c.status()) && !c.effective().isAfter(monthEnd)) out = new Object[]{c.gradeAfter(), c.salaryAfter()};
        }
        return out;
    }

    // ── Org chart ──

    public List<HrDtos.OrgUnit> units() {
        return units(org());
    }

    List<HrDtos.OrgUnit> units(UUID orgId) {
        record Row(UUID id, UUID parent, int level, String name, UUID cc, String ccCode, String ccName, UUID manager,
                   String managerName, int headcount, int position) {}
        Map<UUID, Row> rows = new LinkedHashMap<>();
        jdbc.query("""
                SELECT u.*, c.code AS cc_code, c.name AS cc_name, m.first_name || ' ' || m.last_name AS manager_name,
                       (SELECT count(*) FROM employee e WHERE e.org_unit_id = u.id AND e.deleted_at IS NULL
                           AND (e.exit_date IS NULL OR e.exit_date >= CURRENT_DATE)) AS headcount
                FROM hr_org_unit u LEFT JOIN ledger_cost_center c ON c.id = u.cost_center_id
                LEFT JOIN employee m ON m.id = u.manager_employee_id
                WHERE u.organization_id = ? AND u.deleted_at IS NULL ORDER BY u.level, u.position, u.name
                """, rs -> {
            UUID id = rs.getObject("id", UUID.class);
            rows.put(id, new Row(id, rs.getObject("parent_id", UUID.class), rs.getInt("level"), rs.getString("name"),
                    rs.getObject("cost_center_id", UUID.class), rs.getString("cc_code"), rs.getString("cc_name"),
                    rs.getObject("manager_employee_id", UUID.class), rs.getString("manager_name"), rs.getInt("headcount"),
                    rs.getInt("position")));
        }, orgId);
        List<HrDtos.OrgUnit> out = new ArrayList<>();
        for (Row r : rows.values()) {
            Row posts = r;
            while (posts != null && posts.cc() == null) posts = posts.parent() == null ? null : rows.get(posts.parent());
            out.add(new HrDtos.OrgUnit(r.id(), r.parent(), r.level(), r.name(), r.cc(), r.ccCode(), r.ccName(),
                    posts == null ? null : posts.ccCode(), posts == null ? null : posts.ccName(), r.manager(), r.managerName(),
                    r.headcount(), r.position()));
        }
        return out;
    }

    @Transactional
    public HrDtos.OrgUnit saveUnit(UUID id, HrDtos.OrgUnitRequest r) {
        UUID orgId = org();
        String name = required(r.name(), "A unit needs a name");
        Map<UUID, HrDtos.OrgUnit> all = new HashMap<>();
        units(orgId).forEach(u -> all.put(u.id(), u));
        if (id != null && !all.containsKey(id)) throw new ResourceNotFoundException("Unit not found");
        int level = 1;
        if (r.parentId() != null) {
            HrDtos.OrgUnit parent = all.get(r.parentId());
            if (parent == null) throw new ResourceNotFoundException("Parent unit not found");
            for (UUID p = parent.id(); p != null; p = all.get(p).parentId()) {
                if (p.equals(id)) throw new IllegalArgumentException("A unit cannot sit under one of its own units");
            }
            level = parent.level() + 1;
        }
        int depth = id == null ? 0 : depthBelow(id, all);
        if (level + depth > MAX_LEVEL) {
            throw new IllegalArgumentException("The org chart has " + MAX_LEVEL + " levels at most: Direction générale, Direction, "
                    + "Département, Cellule");
        }
        if (r.costCenterId() != null) {
            costCenters.findByOrganizationIdAndId(orgId, r.costCenterId()).orElseThrow(() -> new ResourceNotFoundException("Cost center not found"));
        }
        if (r.managerEmployeeId() != null) requireEmployee(orgId, r.managerEmployeeId());
        int position = r.position() == null ? 0 : r.position();
        UUID user = PayrollParameterService.currentUser();
        if (id == null) {
            id = jdbc.queryForObject("""
                    INSERT INTO hr_org_unit (organization_id, parent_id, level, name, cost_center_id, manager_employee_id, position,
                        created_by, updated_by) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id
                    """, UUID.class, orgId, r.parentId(), level, name, r.costCenterId(), r.managerEmployeeId(), position, user, user);
        } else {
            int delta = level - all.get(id).level();
            jdbc.update("""
                    UPDATE hr_org_unit SET parent_id = ?, level = ?, name = ?, cost_center_id = ?, manager_employee_id = ?, position = ?,
                        updated_by = ?, updated_at = now() WHERE organization_id = ? AND id = ?
                    """, r.parentId(), level, name, r.costCenterId(), r.managerEmployeeId(), position, user, orgId, id);
            if (delta != 0) {
                jdbc.update("""
                        WITH RECURSIVE sub AS (SELECT id FROM hr_org_unit WHERE parent_id = ? AND deleted_at IS NULL
                            UNION ALL SELECT u.id FROM hr_org_unit u JOIN sub ON u.parent_id = sub.id WHERE u.deleted_at IS NULL)
                        UPDATE hr_org_unit SET level = level + ? WHERE id IN (SELECT id FROM sub)
                        """, id, delta);
            }
        }
        // The unit's employees post to its cost centre from now on.
        syncCostCenters(orgId);
        UUID saved = id;
        return units(orgId).stream().filter(u -> u.id().equals(saved)).findFirst().orElseThrow();
    }

    private static int depthBelow(UUID id, Map<UUID, HrDtos.OrgUnit> all) {
        int max = 0;
        for (HrDtos.OrgUnit u : all.values()) {
            if (id.equals(u.parentId())) max = Math.max(max, 1 + depthBelow(u.id(), all));
        }
        return max;
    }

    @Transactional
    public void deleteUnit(UUID id) {
        UUID orgId = org();
        Integer children = jdbc.queryForObject("SELECT count(*) FROM hr_org_unit WHERE organization_id = ? AND parent_id = ? AND deleted_at IS NULL",
                Integer.class, orgId, id);
        Integer staff = jdbc.queryForObject("SELECT count(*) FROM employee WHERE organization_id = ? AND org_unit_id = ? AND deleted_at IS NULL",
                Integer.class, orgId, id);
        if (children != null && children > 0 || staff != null && staff > 0) {
            throw new IllegalArgumentException("Move this unit's units and employees first");
        }
        int n = jdbc.update("UPDATE hr_org_unit SET deleted_at = now() WHERE organization_id = ? AND id = ? AND deleted_at IS NULL", orgId, id);
        if (n == 0) throw new ResourceNotFoundException("Unit not found");
    }

    /** Where each unit posts: its own cost centre, or its nearest parent's. */
    Map<UUID, UUID> unitCostCenters(UUID orgId) {
        Map<UUID, UUID[]> raw = new HashMap<>();
        jdbc.query("SELECT id, parent_id, cost_center_id FROM hr_org_unit WHERE organization_id = ? AND deleted_at IS NULL", rs -> {
            raw.put(rs.getObject("id", UUID.class), new UUID[]{rs.getObject("parent_id", UUID.class), rs.getObject("cost_center_id", UUID.class)});
        }, orgId);
        Map<UUID, UUID> out = new HashMap<>();
        for (UUID id : raw.keySet()) {
            UUID[] u = raw.get(id);
            while (u != null && u[1] == null) u = u[0] == null ? null : raw.get(u[0]);
            if (u != null) out.put(id, u[1]);
        }
        return out;
    }

    /**
     * Each employee's manager: their unit's manager, or the nearest parent unit's when the unit has none or the
     * employee manages it themselves. Employees without a unit or a manager above them are left out.
     */
    public Map<UUID, UUID> managers(UUID orgId) {
        Map<UUID, UUID> out = new HashMap<>();
        jdbc.query("""
                WITH RECURSIVE up AS (
                    SELECT e.id AS emp, u.parent_id, u.manager_employee_id AS mgr, 0 AS depth
                    FROM employee e JOIN hr_org_unit u ON u.id = e.org_unit_id AND u.deleted_at IS NULL
                    WHERE e.organization_id = ? AND e.deleted_at IS NULL
                    UNION ALL
                    SELECT up.emp, p.parent_id, p.manager_employee_id, up.depth + 1
                    FROM up JOIN hr_org_unit p ON p.id = up.parent_id AND p.deleted_at IS NULL
                    WHERE up.depth < 4
                )
                SELECT DISTINCT ON (emp) emp, mgr FROM up WHERE mgr IS NOT NULL AND mgr <> emp ORDER BY emp, depth
                """, rs -> {
            out.put(rs.getObject("emp", UUID.class), rs.getObject("mgr", UUID.class));
        }, orgId);
        return out;
    }

    /** Each unit's name and its parents' names, the unit first. */
    Map<UUID, List<String>> unitPaths(UUID orgId) {
        Map<UUID, Object[]> raw = new HashMap<>();
        jdbc.query("SELECT id, parent_id, name FROM hr_org_unit WHERE organization_id = ? AND deleted_at IS NULL", rs -> {
            raw.put(rs.getObject("id", UUID.class), new Object[]{rs.getObject("parent_id", UUID.class), rs.getString("name")});
        }, orgId);
        Map<UUID, List<String>> out = new HashMap<>();
        for (UUID id : raw.keySet()) {
            List<String> path = new ArrayList<>();
            for (Object[] u = raw.get(id); u != null; u = u[0] == null ? null : raw.get((UUID) u[0])) path.add((String) u[1]);
            out.put(id, path);
        }
        return out;
    }

    /** Employees in a unit take the cost centre their unit posts to. */
    void syncCostCenters(UUID orgId) {
        unitCostCenters(orgId).forEach((unit, cc) -> jdbc.update("""
                UPDATE employee SET cost_center_id = ?, updated_at = now() WHERE organization_id = ? AND org_unit_id = ?
                    AND deleted_at IS NULL AND cost_center_id IS DISTINCT FROM ?
                """, cc, orgId, unit, cc));
    }

    // ── Grades and brackets ──

    public List<HrDtos.Grade> grades() {
        UUID orgId = org();
        Map<UUID, List<HrDtos.Bracket>> brackets = brackets(orgId);
        LocalDate today = LocalDate.now();
        return jdbc.query("""
                SELECT g.*, (SELECT count(*) FROM employee e WHERE e.grade_id = g.id AND e.deleted_at IS NULL
                                 AND (e.exit_date IS NULL OR e.exit_date >= CURRENT_DATE)) AS headcount
                FROM hr_grade g WHERE g.organization_id = ? AND g.deleted_at IS NULL ORDER BY g.rank, g.code
                """, (rs, i) -> {
            UUID id = rs.getObject("id", UUID.class);
            List<HrDtos.Bracket> list = brackets.getOrDefault(id, List.of());
            return new HrDtos.Grade(id, rs.getString("code"), rs.getString("name"), rs.getInt("rank"), rs.getBoolean("active"),
                    bracketAt(list, today), list, rs.getInt("headcount"));
        }, orgId);
    }

    /** Every grade's brackets, newest first. */
    Map<UUID, List<HrDtos.Bracket>> brackets(UUID orgId) {
        Map<UUID, List<HrDtos.Bracket>> out = new HashMap<>();
        jdbc.query("SELECT * FROM hr_grade_bracket WHERE organization_id = ? ORDER BY effective_from DESC", rs -> {
            out.computeIfAbsent(rs.getObject("grade_id", UUID.class), k -> new ArrayList<>()).add(new HrDtos.Bracket(
                    rs.getObject("id", UUID.class), rs.getObject("effective_from", LocalDate.class), rs.getBigDecimal("min_salary"),
                    rs.getBigDecimal("mid_salary"), rs.getBigDecimal("max_salary")));
        }, orgId);
        return out;
    }

    /** The bracket in force on a day, from a list newest first. */
    static HrDtos.Bracket bracketAt(List<HrDtos.Bracket> newestFirst, LocalDate day) {
        for (HrDtos.Bracket b : newestFirst) if (!b.effectiveFrom().isAfter(day)) return b;
        return null;
    }

    HrDtos.Bracket bracketOf(UUID orgId, UUID gradeId, LocalDate day) {
        if (gradeId == null) return null;
        return bracketAt(brackets(orgId).getOrDefault(gradeId, List.of()), day);
    }

    @Transactional
    public HrDtos.Grade saveGrade(UUID id, HrDtos.GradeRequest r) {
        UUID orgId = org();
        String code = required(r.code(), "A grade needs a code").toUpperCase(Locale.ROOT);
        String name = required(r.name(), "A grade needs a name");
        int rank = r.rank() == null ? 0 : r.rank();
        boolean active = r.active() == null || r.active();
        try {
            if (id == null) {
                id = jdbc.queryForObject("INSERT INTO hr_grade (organization_id, code, name, rank, active) VALUES (?, ?, ?, ?, ?) RETURNING id",
                        UUID.class, orgId, code, name, rank, active);
            } else if (jdbc.update("UPDATE hr_grade SET code = ?, name = ?, rank = ?, active = ?, updated_at = now() "
                    + "WHERE organization_id = ? AND id = ? AND deleted_at IS NULL", code, name, rank, active, orgId, id) == 0) {
                throw new ResourceNotFoundException("Grade not found");
            }
        } catch (DuplicateKeyException e) {
            throw new IllegalArgumentException("Another grade already has the code " + code);
        }
        return grade(id);
    }

    private HrDtos.Grade grade(UUID id) {
        return grades().stream().filter(g -> g.id().equals(id)).findFirst().orElseThrow(() -> new ResourceNotFoundException("Grade not found"));
    }

    @Transactional
    public void deleteGrade(UUID id) {
        UUID orgId = org();
        Integer used = jdbc.queryForObject("""
                SELECT (SELECT count(*) FROM employee WHERE organization_id = ? AND grade_id = ? AND deleted_at IS NULL)
                     + (SELECT count(*) FROM hr_promotion_rule WHERE organization_id = ? AND (from_grade_id = ? OR to_grade_id = ?)
                            AND deleted_at IS NULL)
                     + (SELECT count(*) FROM hr_career_event WHERE organization_id = ? AND (grade_before_id = ? OR grade_after_id = ?))
                """, Integer.class, orgId, id, orgId, id, id, orgId, id, id);
        if (used != null && used > 0) {
            jdbc.update("UPDATE hr_grade SET active = FALSE, updated_at = now() WHERE organization_id = ? AND id = ?", orgId, id);
            return; // kept for the history, no longer offered
        }
        if (jdbc.update("UPDATE hr_grade SET deleted_at = now() WHERE organization_id = ? AND id = ? AND deleted_at IS NULL", orgId, id) == 0) {
            throw new ResourceNotFoundException("Grade not found");
        }
    }

    /** Adds the bracket from its date (or replaces the one of that date). */
    @Transactional
    public HrDtos.Grade saveBracket(UUID gradeId, HrDtos.BracketRequest r) {
        UUID orgId = org();
        grade(gradeId);
        if (r.effectiveFrom() == null) throw new IllegalArgumentException("Give the date the bracket applies from");
        if (r.min() == null || r.max() == null) throw new IllegalArgumentException("A bracket needs a minimum and a maximum");
        BigDecimal min = r.min().setScale(2, RoundingMode.HALF_UP);
        BigDecimal max = r.max().setScale(2, RoundingMode.HALF_UP);
        BigDecimal mid = r.mid() != null ? r.mid().setScale(2, RoundingMode.HALF_UP)
                : min.add(max).divide(BigDecimal.TWO, 2, RoundingMode.HALF_UP);
        if (min.signum() < 0 || min.compareTo(mid) > 0 || mid.compareTo(max) > 0) {
            throw new IllegalArgumentException("A bracket goes minimum ≤ midpoint ≤ maximum");
        }
        jdbc.update("""
                INSERT INTO hr_grade_bracket (organization_id, grade_id, effective_from, min_salary, mid_salary, max_salary, created_by)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (grade_id, effective_from) DO UPDATE SET min_salary = EXCLUDED.min_salary, mid_salary = EXCLUDED.mid_salary,
                    max_salary = EXCLUDED.max_salary, created_by = EXCLUDED.created_by, created_at = now()
                """, orgId, gradeId, r.effectiveFrom(), min, mid, max, PayrollParameterService.currentUser());
        return grade(gradeId);
    }

    @Transactional
    public HrDtos.Grade deleteBracket(UUID gradeId, UUID bracketId) {
        if (jdbc.update("DELETE FROM hr_grade_bracket WHERE organization_id = ? AND grade_id = ? AND id = ?", org(), gradeId, bracketId) == 0) {
            throw new ResourceNotFoundException("Bracket not found");
        }
        return grade(gradeId);
    }

    /** Refused when the salary is outside the grade's bracket on that day and no reason is given. */
    void checkBracket(UUID orgId, UUID gradeId, BigDecimal salary, LocalDate day, String reason) {
        HrDtos.Bracket b = bracketOf(orgId, gradeId, day);
        String status = bracketStatus(salary, b);
        if (("BELOW".equals(status) || "ABOVE".equals(status)) && blank(reason) == null) {
            String code = jdbc.queryForObject("SELECT code FROM hr_grade WHERE id = ?", String.class, gradeId);
            throw new IllegalArgumentException("The salary " + money(salary) + " is " + ("BELOW".equals(status) ? "below" : "above")
                    + " the bracket of grade " + code + " (" + money(b.min()) + " – " + money(b.max())
                    + "): give a reason to keep it");
        }
    }

    // ── Promotion grid ──

    public List<HrDtos.Rule> rules() {
        return jdbc.query("""
                SELECT r.*, f.code AS f_code, f.name AS f_name, t.code AS t_code, t.name AS t_name FROM hr_promotion_rule r
                JOIN hr_grade f ON f.id = r.from_grade_id JOIN hr_grade t ON t.id = r.to_grade_id
                WHERE r.organization_id = ? AND r.deleted_at IS NULL ORDER BY f.rank, t.rank
                """, (rs, i) -> new HrDtos.Rule(rs.getObject("id", UUID.class), rs.getObject("from_grade_id", UUID.class),
                rs.getString("f_code"), rs.getString("f_name"), rs.getObject("to_grade_id", UUID.class), rs.getString("t_code"),
                rs.getString("t_name"), rs.getString("raise_type"), rs.getBigDecimal("raise_value"), rs.getInt("min_months_in_grade"),
                rs.getBoolean("active")), org());
    }

    @Transactional
    public HrDtos.Rule saveRule(UUID id, HrDtos.RuleRequest r) {
        UUID orgId = org();
        if (r.fromGradeId() == null || r.toGradeId() == null) throw new IllegalArgumentException("A step goes from one grade to another");
        if (r.fromGradeId().equals(r.toGradeId())) throw new IllegalArgumentException("A step goes to another grade");
        grade(r.fromGradeId());
        grade(r.toGradeId());
        String type = r.raiseType() == null ? "" : r.raiseType().trim().toUpperCase(Locale.ROOT);
        if (!HrDtos.RAISE_TYPES.contains(type)) throw new IllegalArgumentException("The raise is an amount or a percentage");
        BigDecimal value = r.raiseValue() == null ? BigDecimal.ZERO : r.raiseValue();
        if (value.signum() < 0) throw new IllegalArgumentException("The raise cannot be negative");
        if (type.equals("PERCENT") && value.compareTo(BigDecimal.ONE) >= 0) {
            throw new IllegalArgumentException("A percentage raise is a rate below 1 (0.08 for 8 %)");
        }
        int months = r.minMonthsInGrade() == null ? 0 : r.minMonthsInGrade();
        if (months < 0) throw new IllegalArgumentException("The time in grade cannot be negative");
        boolean active = r.active() == null || r.active();
        try {
            if (id == null) {
                id = jdbc.queryForObject("""
                        INSERT INTO hr_promotion_rule (organization_id, from_grade_id, to_grade_id, raise_type, raise_value, min_months_in_grade, active)
                        VALUES (?, ?, ?, ?, ?, ?, ?) RETURNING id
                        """, UUID.class, orgId, r.fromGradeId(), r.toGradeId(), type, value, months, active);
            } else if (jdbc.update("""
                    UPDATE hr_promotion_rule SET from_grade_id = ?, to_grade_id = ?, raise_type = ?, raise_value = ?, min_months_in_grade = ?,
                        active = ?, updated_at = now() WHERE organization_id = ? AND id = ? AND deleted_at IS NULL
                    """, r.fromGradeId(), r.toGradeId(), type, value, months, active, orgId, id) == 0) {
                throw new ResourceNotFoundException("Step not found");
            }
        } catch (DuplicateKeyException e) {
            throw new IllegalArgumentException("The grid already has this step");
        }
        UUID saved = id;
        return rules().stream().filter(x -> x.id().equals(saved)).findFirst().orElseThrow();
    }

    @Transactional
    public void deleteRule(UUID id) {
        if (jdbc.update("UPDATE hr_promotion_rule SET deleted_at = now() WHERE organization_id = ? AND id = ? AND deleted_at IS NULL", org(), id) == 0) {
            throw new ResourceNotFoundException("Step not found");
        }
    }

    // ── Careers ──

    private static final String EVENTS = """
            SELECT ev.*, e.first_name || ' ' || e.last_name AS employee_name, gb.code AS gb_code, ga.code AS ga_code, ga.name AS ga_name,
                   u.display_name AS by_name, c.status AS month_status
            FROM hr_career_event ev JOIN employee e ON e.id = ev.employee_id
            LEFT JOIN hr_grade gb ON gb.id = ev.grade_before_id LEFT JOIN hr_grade ga ON ga.id = ev.grade_after_id
            LEFT JOIN app_user u ON u.id = ev.decided_by
            LEFT JOIN payroll_calc_run c ON c.organization_id = ev.organization_id AND c.deleted_at IS NULL
                AND c.period = to_char(ev.effective_date, 'YYYY-MM')
            """;

    private static HrDtos.CareerEvent event(ResultSet rs) throws SQLException {
        String status = rs.getString("status");
        boolean cancellable = "PROMOTION".equals(rs.getString("kind")) && !"CANCELLED".equals(status)
                && !"VALIDATED".equals(rs.getString("month_status"));
        return new HrDtos.CareerEvent(rs.getObject("id", UUID.class), rs.getObject("employee_id", UUID.class),
                rs.getString("employee_name"), rs.getString("kind"), status, rs.getObject("grade_before_id", UUID.class),
                rs.getString("gb_code"), rs.getObject("grade_after_id", UUID.class), rs.getString("ga_code"), rs.getString("ga_name"),
                rs.getBigDecimal("salary_before"), rs.getBigDecimal("salary_after"), rs.getObject("decided_on", LocalDate.class),
                rs.getObject("effective_date", LocalDate.class), rs.getBoolean("raised_to_minimum"), rs.getString("override_reason"),
                rs.getString("note"), rs.getString("by_name"), cancellable, null, List.of());
    }

    /** One employee's career, newest first. */
    public List<HrDtos.CareerEvent> career(UUID employeeId) {
        UUID orgId = org();
        requireEmployee(orgId, employeeId);
        applyDue(orgId, LocalDate.now());
        return jdbc.query(EVENTS + " WHERE ev.organization_id = ? AND ev.employee_id = ? ORDER BY ev.effective_date DESC, ev.created_at DESC",
                (rs, i) -> event(rs), orgId, employeeId);
    }

    /** The organization's promotions, newest first; status filters (PLANNED, APPLIED, CANCELLED). */
    public List<HrDtos.CareerEvent> promotions(String status) {
        UUID orgId = org();
        applyDue(orgId, LocalDate.now());
        String s = blank(status) == null ? null : status.trim().toUpperCase(Locale.ROOT);
        return jdbc.query(EVENTS + " WHERE ev.organization_id = ? AND ev.kind = 'PROMOTION'" + (s == null ? "" : " AND ev.status = ?")
                        + " ORDER BY ev.effective_date DESC, ev.created_at DESC",
                (rs, i) -> event(rs), s == null ? new Object[]{orgId} : new Object[]{orgId, s});
    }

    private record Current(UUID id, String name, UUID grade, BigDecimal salary, LocalDate hire, LocalDate exit) {}

    private Current current(UUID orgId, UUID employeeId) {
        List<Current> found = jdbc.query("""
                SELECT id, first_name || ' ' || last_name AS name, grade_id, monthly_gross, hire_date, exit_date FROM employee
                WHERE organization_id = ? AND id = ? AND deleted_at IS NULL
                """, (rs, i) -> new Current(rs.getObject("id", UUID.class), rs.getString("name"), rs.getObject("grade_id", UUID.class),
                rs.getBigDecimal("monthly_gross"), rs.getObject("hire_date", LocalDate.class), rs.getObject("exit_date", LocalDate.class)),
                orgId, employeeId);
        if (found.isEmpty()) throw new ResourceNotFoundException("Employee not found");
        return found.get(0);
    }

    /**
     * Since when the employee holds their grade: the last change from another grade into it, else their hire date. A
     * grade given for the first time (records set up after the hire) says nothing about how long they have held it.
     */
    private LocalDate inGradeSince(UUID orgId, Current e) {
        List<LocalDate> d = jdbc.query("""
                SELECT effective_date FROM hr_career_event WHERE organization_id = ? AND employee_id = ? AND status = 'APPLIED'
                    AND grade_after_id = ? AND grade_before_id IS NOT NULL AND grade_before_id <> grade_after_id
                ORDER BY effective_date DESC LIMIT 1
                """, (rs, i) -> rs.getObject(1, LocalDate.class), orgId, e.id(), e.grade());
        return d.isEmpty() ? e.hire() : d.get(0);
    }

    /** The promotion as it would be saved, with what needs a reason; nothing is saved. */
    public HrDtos.CareerEvent previewPromotion(HrDtos.PromotionRequest r) {
        return promotion(org(), r, false);
    }

    @Transactional
    public HrDtos.CareerEvent promote(HrDtos.PromotionRequest r) {
        return promotion(org(), r, true);
    }

    private HrDtos.CareerEvent promotion(UUID orgId, HrDtos.PromotionRequest r, boolean save) {
        if (r.employeeId() == null || r.toGradeId() == null) throw new IllegalArgumentException("Choose the employee and the new grade");
        Current e = current(orgId, r.employeeId());
        if (e.grade() == null) throw new IllegalArgumentException(e.name() + " has no grade yet: set it on the profile first");
        LocalDate decided = r.decidedOn() == null ? LocalDate.now() : r.decidedOn();
        LocalDate effective = promotionDate(decided);
        if (e.exit() != null && e.exit().isBefore(effective)) throw new IllegalArgumentException(e.name() + " leaves before " + effective);
        Integer planned = jdbc.queryForObject("SELECT count(*) FROM hr_career_event WHERE organization_id = ? AND employee_id = ? AND status = 'PLANNED'",
                Integer.class, orgId, e.id());
        if (planned != null && planned > 0) throw new IllegalArgumentException(e.name() + " already has a promotion planned: cancel it first");
        String month = YearMonth.from(effective).toString();
        if (validated(orgId, month)) throw new IllegalArgumentException("The payroll of " + month + " is already validated");
        List<HrDtos.Rule> step = rules().stream().filter(x -> x.active() && x.fromGradeId().equals(e.grade()) && x.toGradeId().equals(r.toGradeId()))
                .toList();
        if (step.isEmpty()) throw new IllegalArgumentException("The promotion grid has no step from " + code(e.grade()) + " to " + code(r.toGradeId()));
        HrDtos.Rule rule = step.get(0);
        List<String> warnings = new ArrayList<>();
        int months = monthsBetween(inGradeSince(orgId, e), effective);
        if (months < rule.minMonthsInGrade()) warnings.add("CONDITION");
        BigDecimal salary = raised(e.salary(), rule.raiseType(), rule.raiseValue());
        HrDtos.Bracket b = bracketOf(orgId, r.toGradeId(), effective);
        boolean toMinimum = false;
        if (b != null && salary.compareTo(b.min()) < 0) {
            salary = b.min();
            toMinimum = true;
        }
        if (b != null && salary.compareTo(b.max()) > 0) warnings.add("ABOVE_BRACKET");
        String reason = blank(r.overrideReason());
        if (save && !warnings.isEmpty() && reason == null) {
            throw new IllegalArgumentException(warnings.contains("CONDITION")
                    ? e.name() + " has " + months + " month(s) in grade, the grid asks " + rule.minMonthsInGrade() + ": give a reason to promote anyway"
                    : "The new salary " + money(salary) + " is above the bracket of " + code(r.toGradeId()) + ": give a reason to keep it");
        }
        UUID id = null;
        if (save) {
            id = jdbc.queryForObject("""
                    INSERT INTO hr_career_event (organization_id, employee_id, kind, status, rule_id, grade_before_id, grade_after_id,
                        salary_before, salary_after, decided_on, effective_date, raised_to_minimum, override_reason, note, decided_by)
                    VALUES (?, ?, 'PROMOTION', 'PLANNED', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id
                    """, UUID.class, orgId, e.id(), rule.id(), e.grade(), r.toGradeId(), e.salary(), salary, decided, effective, toMinimum,
                    reason, blank(r.note()), PayrollParameterService.currentUser());
            applyDue(orgId, LocalDate.now()); // decided for a month already begun: applies now
            UUID saved = id;
            return jdbc.query(EVENTS + " WHERE ev.id = ?", (rs, i) -> event(rs), saved).get(0);
        }
        return new HrDtos.CareerEvent(null, e.id(), e.name(), "PROMOTION", "PLANNED", e.grade(), code(e.grade()), r.toGradeId(),
                code(r.toGradeId()), name(r.toGradeId()), e.salary(), salary, decided, effective, toMinimum, reason, blank(r.note()), null,
                true, months, warnings);
    }

    /** Cancels a promotion until its month's payroll is validated; an applied one gives back the grade and salary before. */
    @Transactional
    public HrDtos.CareerEvent cancel(UUID eventId) {
        UUID orgId = org();
        List<HrDtos.CareerEvent> found = jdbc.query(EVENTS + " WHERE ev.organization_id = ? AND ev.id = ?", (rs, i) -> event(rs), orgId, eventId);
        if (found.isEmpty()) throw new ResourceNotFoundException("Promotion not found");
        HrDtos.CareerEvent ev = found.get(0);
        if (!"PROMOTION".equals(ev.kind())) throw new IllegalArgumentException("Only a promotion is cancelled: edit the profile to change the rest");
        if ("CANCELLED".equals(ev.status())) throw new IllegalArgumentException("This promotion is already cancelled");
        String month = YearMonth.from(ev.effectiveDate()).toString();
        if (validated(orgId, month)) {
            throw new IllegalArgumentException("The payroll of " + month + " is validated: the promotion can no longer be cancelled");
        }
        if ("APPLIED".equals(ev.status())) {
            Integer later = jdbc.queryForObject("""
                    SELECT count(*) FROM hr_career_event WHERE organization_id = ? AND employee_id = ? AND status <> 'CANCELLED'
                        AND id <> ? AND salary_before IS NOT NULL AND (effective_date > ? OR (effective_date = ? AND created_at > (
                            SELECT created_at FROM hr_career_event WHERE id = ?)))
                    """, Integer.class, orgId, ev.employeeId(), eventId, ev.effectiveDate(), ev.effectiveDate(), eventId);
            if (later != null && later > 0) throw new IllegalArgumentException("A later change exists for this employee: undo it first");
            jdbc.update("UPDATE employee SET grade_id = ?, monthly_gross = ?, updated_at = now(), version = version + 1 "
                    + "WHERE organization_id = ? AND id = ?", ev.gradeBeforeId(), ev.salaryBefore(), orgId, ev.employeeId());
        }
        jdbc.update("UPDATE hr_career_event SET status = 'CANCELLED', cancelled_at = now(), cancelled_by = ? WHERE id = ?",
                PayrollParameterService.currentUser(), eventId);
        return jdbc.query(EVENTS + " WHERE ev.id = ?", (rs, i) -> event(rs), eventId).get(0);
    }

    private boolean validated(UUID orgId, String period) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM payroll_calc_run WHERE organization_id = ? AND period = ? AND status = 'VALIDATED' "
                + "AND deleted_at IS NULL", Integer.class, orgId, period);
        return n != null && n > 0;
    }

    /** Applies the planned promotions whose date has come (one organization, or all when null). */
    @Transactional
    public int applyDue(UUID orgId, LocalDate today) {
        List<Object[]> due = jdbc.query("SELECT id, organization_id, employee_id, grade_after_id, salary_after FROM hr_career_event "
                        + "WHERE status = 'PLANNED' AND effective_date <= ?" + (orgId == null ? "" : " AND organization_id = ?")
                        + " ORDER BY effective_date, created_at",
                (rs, i) -> new Object[]{rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class),
                        rs.getObject(4, UUID.class), rs.getBigDecimal(5)},
                orgId == null ? new Object[]{today} : new Object[]{today, orgId});
        for (Object[] d : due) {
            jdbc.update("UPDATE employee SET grade_id = ?, monthly_gross = ?, updated_at = now(), version = version + 1 "
                    + "WHERE organization_id = ? AND id = ?", d[3], d[4], d[1], d[2]);
            jdbc.update("UPDATE hr_career_event SET status = 'APPLIED', applied_at = now() WHERE id = ?", d[0]);
        }
        return due.size();
    }

    /** Every night: the promotions of the day are applied (the 1st of each month). */
    @Scheduled(cron = "${app.hr.promotions.cron:0 10 0 * * *}", zone = "Africa/Casablanca")
    public void applyDuePromotions() {
        applyDue(null, LocalDate.now());
    }

    /**
     * The career line for a grade or salary changed on the profile (or set at hire), applied the same day. The new values
     * must sit in the grade's bracket unless a reason is given.
     */
    void recordChange(UUID orgId, UUID employeeId, boolean hire, LocalDate hireDate, UUID gradeBefore, BigDecimal salaryBefore,
                      UUID gradeAfter, BigDecimal salaryAfter, String reason, String note) {
        boolean changed = hire || !Objects.equals(gradeBefore, gradeAfter)
                || (salaryBefore == null ? salaryAfter != null : salaryAfter == null || salaryBefore.compareTo(salaryAfter) != 0);
        if (!changed) return;
        LocalDate day = hire ? hireDate : LocalDate.now();
        if (gradeAfter != null) checkBracket(orgId, gradeAfter, salaryAfter, day, reason);
        HrDtos.Bracket b = bracketOf(orgId, gradeAfter, day);
        String status = bracketStatus(salaryAfter, b);
        boolean outside = "BELOW".equals(status) || "ABOVE".equals(status);
        jdbc.update("""
                INSERT INTO hr_career_event (organization_id, employee_id, kind, status, grade_before_id, grade_after_id, salary_before,
                    salary_after, decided_on, effective_date, override_reason, note, decided_by, applied_at)
                VALUES (?, ?, ?, 'APPLIED', ?, ?, ?, ?, ?, ?, ?, ?, ?, now())
                """, orgId, employeeId, hire ? "HIRE" : "CHANGE", hire ? null : gradeBefore, gradeAfter, hire ? null : salaryBefore,
                salaryAfter, LocalDate.now(), day, outside ? blank(reason) : null, blank(note), PayrollParameterService.currentUser());
    }

    // ── Payroll ──

    /**
     * The month's grade, salary and cost centre: the salary in force at the month's end (see {@link #at}) and the cost
     * centre of the employee's unit.
     */
    List<PayrollEngine.EmployeeInput> forPayroll(UUID orgId, YearMonth month, List<PayrollEngine.EmployeeInput> staff) {
        if (staff.isEmpty()) return staff;
        Map<UUID, List<Change>> changes = new HashMap<>();
        jdbc.query("SELECT * FROM hr_career_event WHERE organization_id = ? AND status <> 'CANCELLED'", rs -> {
            changes.computeIfAbsent(rs.getObject("employee_id", UUID.class), k -> new ArrayList<>()).add(new Change(
                    rs.getObject("effective_date", LocalDate.class), rs.getString("status"), rs.getObject("grade_before_id", UUID.class),
                    rs.getObject("grade_after_id", UUID.class), rs.getBigDecimal("salary_before"), rs.getBigDecimal("salary_after")));
        }, orgId);
        Map<UUID, UUID> units = new HashMap<>();
        Map<UUID, UUID> grades = new HashMap<>();
        jdbc.query("SELECT id, org_unit_id, grade_id FROM employee WHERE organization_id = ? AND deleted_at IS NULL", rs -> {
            UUID id = rs.getObject("id", UUID.class);
            units.put(id, rs.getObject("org_unit_id", UUID.class));
            grades.put(id, rs.getObject("grade_id", UUID.class));
        }, orgId);
        Map<UUID, UUID> unitCc = unitCostCenters(orgId);
        List<PayrollEngine.EmployeeInput> out = new ArrayList<>();
        for (PayrollEngine.EmployeeInput e : staff) {
            Object[] at = at(grades.get(e.id()), e.baseSalary(), changes.getOrDefault(e.id(), List.of()), month.atEndOfMonth());
            UUID unit = units.get(e.id());
            UUID cc = unit != null && unitCc.containsKey(unit) ? unitCc.get(unit) : e.costCenterId();
            out.add(new PayrollEngine.EmployeeInput(e.id(), e.name(), e.cin(), e.cnssNumber(), e.jobTitle(), e.maritalStatus(),
                    e.dependents(), e.hireDate(), e.exitDate(), e.seniorityDate(), e.contractType(), cc, (BigDecimal) at[1],
                    e.allowances(), e.department(), e.cimrNumber(), e.cimrEmployeeRate(), e.cimrEmployerRate(), e.homeLoanInterest(),
                    e.voluntaryPension(), e.weeklyHours()));
        }
        return out;
    }

    /** What the element assignments by department match: the employee's department and their unit with its parents. */
    Map<UUID, List<String>> departments(UUID orgId) {
        Map<UUID, List<String>> paths = unitPaths(orgId);
        Map<UUID, List<String>> out = new HashMap<>();
        jdbc.query("SELECT id, department, org_unit_id FROM employee WHERE organization_id = ? AND deleted_at IS NULL", rs -> {
            List<String> names = new ArrayList<>();
            if (rs.getString("department") != null) names.add(rs.getString("department"));
            UUID unit = rs.getObject("org_unit_id", UUID.class);
            if (unit != null) names.addAll(paths.getOrDefault(unit, List.of()));
            out.put(rs.getObject("id", UUID.class), names);
        }, orgId);
        return out;
    }

    /** Housing on the payslip: an allowance paid, or a benefit in kind; [mode, monthly amount]. */
    Map<UUID, Object[]> housing(UUID orgId) {
        Map<UUID, Object[]> out = new HashMap<>();
        jdbc.query("SELECT id, housing, housing_amount FROM employee WHERE organization_id = ? AND deleted_at IS NULL "
                + "AND housing IN ('BENEFIT', 'ALLOWANCE') AND housing_amount > 0", rs -> {
            out.put(rs.getObject("id", UUID.class), new Object[]{rs.getString("housing"), rs.getBigDecimal("housing_amount")});
        }, orgId);
        return out;
    }

    // ── Profile ──

    /** The profiles of the organization's employees (or one). */
    Map<UUID, HrDtos.Profile> profiles(UUID orgId, UUID employeeId) {
        applyDue(orgId, LocalDate.now());
        Map<UUID, List<String>> paths = unitPaths(orgId);
        Map<UUID, List<HrDtos.Bracket>> brackets = brackets(orgId);
        Map<UUID, UUID[]> unitManager = new HashMap<>(); // unit -> [manager, parent]
        Map<UUID, String> names = new HashMap<>();
        jdbc.query("SELECT id, manager_employee_id, parent_id FROM hr_org_unit WHERE organization_id = ? AND deleted_at IS NULL", rs -> {
            unitManager.put(rs.getObject("id", UUID.class), new UUID[]{rs.getObject("manager_employee_id", UUID.class),
                    rs.getObject("parent_id", UUID.class)});
        }, orgId);
        jdbc.query("SELECT id, first_name || ' ' || last_name AS n FROM employee WHERE organization_id = ? AND deleted_at IS NULL",
                rs -> { names.put(rs.getObject("id", UUID.class), rs.getString("n")); }, orgId);
        Map<UUID, HrDtos.CareerEvent> planned = new HashMap<>();
        jdbc.query(EVENTS + " WHERE ev.organization_id = ? AND ev.status = 'PLANNED'", rs -> {
            HrDtos.CareerEvent ev = event(rs);
            planned.put(ev.employeeId(), ev);
        }, orgId);
        LocalDate today = LocalDate.now();
        Map<UUID, HrDtos.Profile> out = new HashMap<>();
        jdbc.query("""
                SELECT e.*, g.code AS g_code, g.name AS g_name FROM employee e LEFT JOIN hr_grade g ON g.id = e.grade_id
                WHERE e.organization_id = ? AND e.deleted_at IS NULL""" + (employeeId == null ? "" : " AND e.id = ?"), rs -> {
            UUID id = rs.getObject("id", UUID.class);
            UUID grade = rs.getObject("grade_id", UUID.class);
            UUID unit = rs.getObject("org_unit_id", UUID.class);
            UUID manager = null;
            for (UUID u = unit; u != null && unitManager.containsKey(u); u = unitManager.get(u)[1]) {
                UUID m = unitManager.get(u)[0];
                if (m != null && !m.equals(id)) {
                    manager = m;
                    break;
                }
            }
            BigDecimal salary = rs.getBigDecimal("monthly_gross");
            HrDtos.Bracket b = grade == null ? null : bracketAt(brackets.getOrDefault(grade, List.of()), today);
            List<String> path = unit == null ? List.of() : new ArrayList<>(paths.getOrDefault(unit, List.of()));
            java.util.Collections.reverse(path);
            Object remote = rs.getObject("remote_days");
            out.put(id, new HrDtos.Profile(rs.getString("address"), rs.getString("rib"), rs.getString("bank_name"),
                    rs.getBigDecimal("weekly_hours"), rs.getString("insurance_provider"), rs.getString("insurance_number"), grade,
                    rs.getString("g_code"), rs.getString("g_name"), unit, path.isEmpty() ? null : path.get(path.size() - 1), path,
                    manager, manager == null ? null : names.get(manager), rs.getString("work_mode"),
                    remote == null ? null : ((Number) remote).intValue(), rs.getString("housing"), rs.getBigDecimal("housing_amount"),
                    b, position(salary, b), grade == null ? null : bracketStatus(salary, b), planned.get(id),
                    rs.getString("time_basis"), rs.getString("work_schedule")));
        }, employeeId == null ? new Object[]{orgId} : new Object[]{orgId, employeeId});
        return out;
    }

    /** Saves the profile part; returns false when the request has none (kept as it is). */
    void saveProfile(UUID orgId, UUID employeeId, HrDtos.ProfileRequest p) {
        String rib = blank(p.rib()) == null ? null : p.rib().replaceAll("\\s", "");
        if (rib != null && !rib.matches("^[0-9]{24}$")) throw new IllegalArgumentException("A RIB has 24 digits");
        BigDecimal hours = p.weeklyHours();
        if (hours != null && (hours.signum() <= 0 || hours.compareTo(BigDecimal.valueOf(80)) > 0)) {
            throw new IllegalArgumentException("Weekly hours are between 1 and 80");
        }
        if (p.gradeId() != null) grade(p.gradeId());
        if (p.orgUnitId() != null && units(orgId).stream().noneMatch(u -> u.id().equals(p.orgUnitId()))) {
            throw new ResourceNotFoundException("Unit not found");
        }
        String mode = blank(p.workMode()) == null ? null : p.workMode().trim().toUpperCase(Locale.ROOT);
        if (mode != null && !HrDtos.WORK_MODES.contains(mode)) throw new IllegalArgumentException("Unknown work mode: " + mode);
        Integer remote = "HYBRID".equals(mode) ? p.remoteDays() : null;
        if ("HYBRID".equals(mode) && (remote == null || remote < 1 || remote > 6)) {
            throw new IllegalArgumentException("Hybrid work needs the number of remote days a week (1 to 6)");
        }
        String housing = blank(p.housing()) == null ? null : p.housing().trim().toUpperCase(Locale.ROOT);
        if (housing != null && !HrDtos.HOUSING.contains(housing)) throw new IllegalArgumentException("Unknown housing: " + housing);
        BigDecimal amount = "BENEFIT".equals(housing) || "ALLOWANCE".equals(housing)
                ? (p.housingAmount() == null ? null : p.housingAmount().setScale(2, RoundingMode.HALF_UP)) : null;
        if (("BENEFIT".equals(housing) || "ALLOWANCE".equals(housing)) && (amount == null || amount.signum() <= 0)) {
            throw new IllegalArgumentException("BENEFIT".equals(housing) ? "Give the monthly value of the housing benefit in kind"
                    : "Give the monthly housing allowance");
        }
        // Step 7: full or part time and the schedule, as on the opening the employee was hired from.
        String basis = blank(p.timeBasis()) == null ? null : p.timeBasis().trim().toUpperCase(Locale.ROOT);
        if (basis != null && !RecruitmentDtos.TIME_BASES.contains(basis)) throw new IllegalArgumentException("The time basis is FULL_TIME or PART_TIME");
        String schedule = blank(p.schedule()) == null ? null : p.schedule().trim().toUpperCase(Locale.ROOT);
        if (schedule != null && !RecruitmentDtos.SCHEDULES.contains(schedule)) throw new IllegalArgumentException("The schedule is DAY, SHIFT or NIGHT");
        jdbc.update("""
                UPDATE employee SET address = ?, rib = ?, bank_name = ?, weekly_hours = ?, insurance_provider = ?, insurance_number = ?,
                    grade_id = ?, org_unit_id = ?, work_mode = ?, remote_days = ?, housing = ?, housing_amount = ?, time_basis = ?, work_schedule = ?
                WHERE organization_id = ? AND id = ?
                """, blank(p.address()), rib, blank(p.bankName()), hours, blank(p.insuranceProvider()), blank(p.insuranceNumber()),
                p.gradeId(), p.orgUnitId(), mode, remote, housing, amount, basis, schedule, orgId, employeeId);
        if (p.orgUnitId() != null) syncCostCenters(orgId);
    }

    // ── Payroll history ──

    public HrDtos.PayrollHistory history(UUID employeeId, int year) {
        UUID orgId = org();
        requireEmployee(orgId, employeeId);
        Map<UUID, List<HrDtos.HistoryLine>> lines = new HashMap<>();
        jdbc.query("""
                SELECT l.payslip_id, l.code, l.label, l.grp, l.amount FROM payslip_line l JOIN payslip p ON p.id = l.payslip_id
                JOIN payroll_calc_run c ON c.id = p.calc_run_id
                WHERE p.organization_id = ? AND p.employee_id = ? AND c.deleted_at IS NULL AND c.period LIKE ? AND l.grp IS NOT NULL
                ORDER BY l.position
                """, rs -> {
            lines.computeIfAbsent(rs.getObject("payslip_id", UUID.class), k -> new ArrayList<>()).add(new HrDtos.HistoryLine(
                    rs.getString("code"), rs.getString("label"), rs.getString("grp"), rs.getBigDecimal("amount")));
        }, orgId, employeeId, year + "-%");
        List<HrDtos.HistoryMonth> months = jdbc.query("""
                SELECT p.*, c.period, c.status FROM payslip p JOIN payroll_calc_run c ON c.id = p.calc_run_id
                WHERE p.organization_id = ? AND p.employee_id = ? AND c.deleted_at IS NULL AND c.period LIKE ? ORDER BY c.period
                """, (rs, i) -> new HrDtos.HistoryMonth(rs.getString("period"), rs.getString("status"), rs.getBigDecimal("gross"),
                sum(rs.getBigDecimal("cnss_employee"), rs.getBigDecimal("amo_employee"), rs.getBigDecimal("cimr_employee")),
                rs.getBigDecimal("ir"), rs.getBigDecimal("net_pay"), rs.getBigDecimal("employer_total"),
                lines.getOrDefault(rs.getObject("id", UUID.class), List.of())), orgId, employeeId, year + "-%");
        BigDecimal[] t = {BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO};
        Map<String, HrDtos.HistoryLine> ytdLines = new LinkedHashMap<>();
        for (HrDtos.HistoryMonth m : months) {
            t[0] = t[0].add(nz(m.gross()));
            t[1] = t[1].add(nz(m.employeeContributions()));
            t[2] = t[2].add(nz(m.incomeTax()));
            t[3] = t[3].add(nz(m.netPay()));
            t[4] = t[4].add(nz(m.employerTotal()));
            for (HrDtos.HistoryLine l : m.lines()) {
                ytdLines.merge(l.code(), l, (a, b) -> new HrDtos.HistoryLine(a.code(), a.label(), a.group(), nz(a.amount()).add(nz(b.amount()))));
            }
        }
        return new HrDtos.PayrollHistory(year, months, new HrDtos.HistoryMonth(String.valueOf(year), null, t[0], t[1], t[2], t[3], t[4],
                List.of()), new ArrayList<>(ytdLines.values()));
    }

    // ── Pay-bracket report ──

    public List<HrDtos.BracketRow> bracketReport() {
        UUID orgId = org();
        applyDue(orgId, LocalDate.now());
        Map<UUID, List<HrDtos.Bracket>> brackets = brackets(orgId);
        Map<UUID, List<String>> paths = unitPaths(orgId);
        LocalDate today = LocalDate.now();
        return jdbc.query("""
                SELECT e.id, e.first_name || ' ' || e.last_name AS name, e.job_title, e.monthly_gross, e.org_unit_id, g.id AS g_id,
                       g.code AS g_code, g.name AS g_name, g.rank AS g_rank
                FROM employee e JOIN hr_grade g ON g.id = e.grade_id
                WHERE e.organization_id = ? AND e.deleted_at IS NULL AND (e.exit_date IS NULL OR e.exit_date >= CURRENT_DATE)
                ORDER BY g.rank, g.code, e.last_name, e.first_name
                """, (rs, i) -> {
            BigDecimal salary = rs.getBigDecimal("monthly_gross");
            UUID grade = rs.getObject("g_id", UUID.class);
            HrDtos.Bracket b = bracketAt(brackets.getOrDefault(grade, List.of()), today);
            UUID unit = rs.getObject("org_unit_id", UUID.class);
            List<String> path = unit == null ? List.of() : paths.getOrDefault(unit, List.of());
            return new HrDtos.BracketRow(rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("job_title"), grade,
                    rs.getString("g_code"), rs.getString("g_name"), rs.getInt("g_rank"), path.isEmpty() ? null : path.get(0), salary,
                    b == null ? null : b.min(), b == null ? null : b.mid(), b == null ? null : b.max(), position(salary, b),
                    b == null || b.mid().signum() == 0 ? null : salary.divide(b.mid(), 3, RoundingMode.HALF_UP),
                    bracketStatus(salary, b));
        }, orgId);
    }

    // ── Helpers ──

    private void requireEmployee(UUID orgId, UUID id) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM employee WHERE organization_id = ? AND id = ? AND deleted_at IS NULL",
                Integer.class, orgId, id);
        if (n == null || n == 0) throw new ResourceNotFoundException("Employee not found");
    }

    private String code(UUID grade) {
        String code = gradeColumn(grade, "code");
        return code == null ? "—" : code;
    }

    private String name(UUID grade) {
        return gradeColumn(grade, "name");
    }

    /** Only the organization's own grades: another organization's id reads as no grade. */
    private String gradeColumn(UUID grade, String column) {
        if (grade == null) return null;
        List<String> found = jdbc.queryForList("SELECT " + column + " FROM hr_grade WHERE organization_id = ? AND id = ?",
                String.class, TenantContext.getCurrentOrganizationId(), grade);
        return found.isEmpty() ? null : found.get(0);
    }

    static String money(BigDecimal v) {
        NumberFormat f = NumberFormat.getNumberInstance(Locale.FRANCE);
        f.setMinimumFractionDigits(2);
        f.setMaximumFractionDigits(2);
        return f.format(v).replace(' ', ' ').replace(' ', ' ');
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private static BigDecimal sum(BigDecimal... v) {
        BigDecimal s = BigDecimal.ZERO;
        for (BigDecimal x : v) s = s.add(nz(x));
        return s;
    }

    private static String required(String s, String message) {
        String v = blank(s);
        if (v == null) throw new IllegalArgumentException(message);
        return v;
    }

    private static String blank(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
