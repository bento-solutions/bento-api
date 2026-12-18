package com.bento.crm.payroll;

import com.bento.crm.common.context.TenantContext;
import com.bento.crm.common.exception.ResourceNotFoundException;
import com.bento.crm.payroll.HrLeaveDtos.*;
import com.bento.crm.payroll.HrLeaveDtos.Calendar;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * HR plan step 3: leave types, requests and their approval, paid-leave balances, sick leave, public holidays, the team
 * calendar, and the days each payroll month takes off the gross. HR approves for now; managers will in step 4.
 *
 * <p>Rules: a leave day is a working day that is not a holiday (Code du travail art. 236); sick days during a leave do
 * not count as leave (art. 235); paid leave accrues from the payroll parameters (art. 231–232); the CNSS pays sick days
 * from the 4th (dahir 1-72-184, art. 34) and the employer need not pay them (art. 273) unless the organization chooses
 * to. Nothing that touches a month whose payroll is validated can change.
 */
@Service
@RequiredArgsConstructor
public class HrLeaveService {

    static final ZoneId ZONE = ZoneId.of("Africa/Casablanca");
    static final Set<String> KINDS = Set.of("ANNUAL", "UNPAID", "FAMILY", "MATERNITY", "PATERNITY", "OTHER");
    static final Set<String> PAID_BY = Set.of("EMPLOYER", "CNSS", "NONE");
    private static final String CT = "Code du travail (loi 65-99), ";

    /** The types every organization starts with (Code du travail and dahir 1-72-184, read in full). */
    private static final List<LeaveTypeRequest> SYSTEM_TYPES = List.of(
            new LeaveTypeRequest("CP", "Congé payé annuel", "ANNUAL", "EMPLOYER", true, null, true),
            new LeaveTypeRequest("SANS_SOLDE", "Congé sans solde", "UNPAID", "NONE", false, null, true),
            new LeaveTypeRequest("MARIAGE", "Mariage du salarié", "FAMILY", "EMPLOYER", false, new BigDecimal("4"), true),
            new LeaveTypeRequest("MARIAGE_ENFANT", "Mariage d'un enfant", "FAMILY", "EMPLOYER", false, new BigDecimal("2"), true),
            new LeaveTypeRequest("DECES_PROCHE", "Décès du conjoint, d'un enfant, d'un petit-enfant ou d'un ascendant", "FAMILY",
                    "EMPLOYER", false, new BigDecimal("3"), true),
            new LeaveTypeRequest("DECES_FAMILLE", "Décès d'un frère, d'une sœur, d'un beau-frère, d'une belle-sœur ou d'un ascendant du conjoint",
                    "FAMILY", "EMPLOYER", false, new BigDecimal("2"), true),
            new LeaveTypeRequest("CIRCONCISION", "Circoncision", "FAMILY", "EMPLOYER", false, new BigDecimal("2"), true),
            new LeaveTypeRequest("OPERATION", "Opération chirurgicale du conjoint ou d'un enfant à charge", "FAMILY", "EMPLOYER", false,
                    new BigDecimal("2"), true),
            new LeaveTypeRequest("PATERNITE", "Congé de paternité", "PATERNITY", "EMPLOYER", false, new BigDecimal("3"), true),
            new LeaveTypeRequest("MATERNITE", "Congé de maternité", "MATERNITY", "CNSS", false, new BigDecimal("98"), true));
    private static final Map<String, String> SYSTEM_SOURCES = Map.of(
            "CP", CT + "art. 231–232",
            "MARIAGE", CT + "art. 274 (dont 2 jours payés dans tous les cas : art. 276)",
            "MARIAGE_ENFANT", CT + "art. 274",
            "DECES_PROCHE", CT + "art. 274 (1 jour payé dans tous les cas pour le conjoint, un parent ou un enfant : art. 276)",
            "DECES_FAMILLE", CT + "art. 274",
            "CIRCONCISION", CT + "art. 274",
            "OPERATION", CT + "art. 274",
            "PATERNITE", CT + "art. 269–270 : 3 jours dans le mois de la naissance, payés par l'employeur et remboursés par la CNSS",
            "MATERNITE", CT + "art. 152 : 14 semaines (98 jours calendaires) ; indemnité CNSS : dahir 1-72-184, art. 37–38");

    private final JdbcTemplate jdbc;
    private final PayrollParameterService parameters;
    private final HrService hr;

    private static UUID org() {
        return TenantContext.getCurrentOrganizationId();
    }

    private static UUID user() {
        return PayrollParameterService.currentUser();
    }

    static LocalDate today() {
        return LocalDate.now(ZONE);
    }

    // ── Rows ──

    record Emp(UUID id, String name, LocalDate hire, LocalDate exit, LocalDate seniority, UUID unitId, String unitName) {
        LocalDate seniorityStart() {
            return seniority != null ? seniority : hire;
        }
    }

    record Type(UUID id, String code, String name, String kind, String paidBy, boolean usesBalance, BigDecimal maxDays,
                String sourceRef, boolean system, boolean active, int position) {}

    record Sick(UUID id, UUID employeeId, LocalDate start, LocalDate end, UUID extendsId, String doctor, LocalDate certificate,
                LocalDate cnssFiled, UUID documentId, String status, String note) {}

    record Req(UUID id, UUID employeeId, UUID typeId, LocalDate start, LocalDate end, BigDecimal days, String status,
               String overrideReason) {}

    /** What one computation needs, read once. */
    final class Ctx {
        final UUID orgId;
        final Set<DayOfWeek> working;
        final boolean waitingPaid;
        final boolean maintained;
        final Set<LocalDate> holidays = new HashSet<>();
        final Map<UUID, Type> types = new LinkedHashMap<>();
        final Map<UUID, Sick> sick = new LinkedHashMap<>();
        final Map<UUID, Emp> emps = new LinkedHashMap<>();
        private PayrollParameters params;

        Ctx(UUID orgId) {
            this.orgId = orgId;
            ensureTypes(orgId);
            Map<String, Object> s = settingsRow(orgId);
            working = LeaveRules.workingDays((String) s.get("working_days"));
            waitingPaid = (Boolean) s.get("waiting_days_paid");
            maintained = (Boolean) s.get("sick_salary_maintained");
            jdbc.query("SELECT day FROM hr_holiday WHERE organization_id = ?", rs -> {
                holidays.add(rs.getObject("day", LocalDate.class));
            }, orgId);
            jdbc.query("SELECT * FROM hr_leave_type WHERE organization_id = ? AND deleted_at IS NULL ORDER BY position, name",
                    rs -> { Type t = typeRow(rs); types.put(t.id(), t); }, orgId);
            jdbc.query("SELECT * FROM hr_sick_leave WHERE organization_id = ? AND status = 'ACTIVE' ORDER BY start_date",
                    rs -> { Sick x = sickRow(rs); sick.put(x.id(), x); }, orgId);
            jdbc.query("""
                    SELECT e.id, e.first_name || ' ' || e.last_name AS name, e.hire_date, e.exit_date, e.seniority_date, e.org_unit_id,
                           u.name AS unit_name
                    FROM employee e LEFT JOIN hr_org_unit u ON u.id = e.org_unit_id AND u.deleted_at IS NULL
                    WHERE e.organization_id = ? AND e.deleted_at IS NULL ORDER BY e.last_name, e.first_name
                    """, rs -> {
                UUID id = rs.getObject("id", UUID.class);
                emps.put(id, new Emp(id, rs.getString("name"), rs.getObject("hire_date", LocalDate.class),
                        rs.getObject("exit_date", LocalDate.class), rs.getObject("seniority_date", LocalDate.class),
                        rs.getObject("org_unit_id", UUID.class), rs.getString("unit_name")));
            }, orgId);
        }

        PayrollParameters params() {
            if (params == null) params = parameters.at(orgId, today());
            return params;
        }

        Emp emp(UUID id) {
            Emp e = emps.get(id);
            if (e == null) throw new ResourceNotFoundException("Employee not found");
            return e;
        }

        Type type(UUID id) {
            Type t = types.get(id);
            if (t == null) throw new ResourceNotFoundException("Leave type not found");
            return t;
        }

        /** Every day an employee is on sick leave. */
        Set<LocalDate> sickDates(UUID employeeId) {
            Set<LocalDate> out = new HashSet<>();
            for (Sick s : sick.values()) {
                if (!s.employeeId().equals(employeeId)) continue;
                for (LocalDate d = s.start(); !d.isAfter(s.end()); d = d.plusDays(1)) out.add(d);
            }
            return out;
        }

        /** The first day of the sickness a sick leave continues. */
        LocalDate sicknessStart(Sick s) {
            Sick cur = s;
            for (int guard = 0; cur.extendsId() != null && guard < 100; guard++) {
                Sick prev = sick.get(cur.extendsId());
                if (prev == null) break;
                cur = prev;
            }
            return cur.start();
        }

        int count(LocalDate from, LocalDate to, Set<LocalDate> excluded) {
            return LeaveRules.countedDays(from, to, working, holidays, excluded);
        }

        int waitingDays() {
            BigDecimal w = params().optional(PayrollParameters.SICK_WAITING_DAYS);
            if (w == null) throw new IllegalArgumentException("The sick-leave waiting days are not confirmed (Payroll settings)");
            return w.intValue();
        }
    }

    private static Type typeRow(ResultSet rs) throws SQLException {
        return new Type(rs.getObject("id", UUID.class), rs.getString("code"), rs.getString("name"), rs.getString("kind"),
                rs.getString("paid_by"), rs.getBoolean("uses_balance"), rs.getBigDecimal("max_days"), rs.getString("source_ref"),
                rs.getBoolean("system"), rs.getBoolean("active"), rs.getInt("position"));
    }

    private static Sick sickRow(ResultSet rs) throws SQLException {
        return new Sick(rs.getObject("id", UUID.class), rs.getObject("employee_id", UUID.class), rs.getObject("start_date", LocalDate.class),
                rs.getObject("end_date", LocalDate.class), rs.getObject("extends_id", UUID.class), rs.getString("doctor"),
                rs.getObject("certificate_received_on", LocalDate.class), rs.getObject("cnss_filed_on", LocalDate.class),
                rs.getObject("document_id", UUID.class), rs.getString("status"), rs.getString("note"));
    }

    // ── Settings and holidays ──

    private Map<String, Object> settingsRow(UUID orgId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM hr_leave_settings WHERE organization_id = ?", orgId);
        if (!rows.isEmpty()) return rows.get(0);
        Map<String, Object> d = new HashMap<>();
        d.put("working_days", "MON,TUE,WED,THU,FRI,SAT");
        d.put("waiting_days_paid", false);
        d.put("sick_salary_maintained", false);
        return d;
    }

    public Settings settings() {
        UUID orgId = org();
        Map<String, Object> s = settingsRow(orgId);
        PayrollParameters p = parameters.at(orgId, today());
        Rules rules = new Rules(p.optional(PayrollParameters.LEAVE_DAYS_PER_MONTH), p.optional(PayrollParameters.LEAVE_ELIGIBILITY_MONTHS),
                p.optional(PayrollParameters.LEAVE_SENIORITY_DAYS), p.optional(PayrollParameters.LEAVE_SENIORITY_YEARS),
                p.optional(PayrollParameters.LEAVE_ANNUAL_MAX), p.optional(PayrollParameters.SICK_WAITING_DAYS),
                p.optional(PayrollParameters.SICK_CNSS_NOTICE_DAYS), p.optional(PayrollParameters.SICK_CERTIFICATE_AFTER_DAYS));
        return new Settings(Arrays.asList(((String) s.get("working_days")).split(",")), (Boolean) s.get("waiting_days_paid"),
                (Boolean) s.get("sick_salary_maintained"), holidays(), rules);
    }

    @Transactional
    public Settings saveSettings(SettingsRequest r) {
        String days = LeaveRules.csv(LeaveRules.workingDays(String.join(",", r.workingDays())));
        jdbc.update("""
                INSERT INTO hr_leave_settings (organization_id, working_days, waiting_days_paid, sick_salary_maintained, updated_by)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (organization_id) DO UPDATE SET working_days = EXCLUDED.working_days,
                    waiting_days_paid = EXCLUDED.waiting_days_paid, sick_salary_maintained = EXCLUDED.sick_salary_maintained,
                    updated_by = EXCLUDED.updated_by, updated_at = now()
                """, org(), days, r.waitingDaysPaid(), r.sickSalaryMaintained(), user());
        return settings();
    }

    public List<Holiday> holidays() {
        return jdbc.query("SELECT id, day, name FROM hr_holiday WHERE organization_id = ? ORDER BY day",
                (rs, i) -> new Holiday(rs.getObject("id", UUID.class), rs.getObject("day", LocalDate.class), rs.getString("name")), org());
    }

    @Transactional
    public Holiday addHoliday(HolidayRequest r) {
        UUID orgId = org();
        lock(orgId, r.day(), r.day(), "add a holiday");
        Integer n = jdbc.queryForObject("SELECT count(*) FROM hr_holiday WHERE organization_id = ? AND day = ?", Integer.class, orgId, r.day());
        if (n != null && n > 0) throw new IllegalArgumentException(r.day() + " is already a holiday");
        UUID id = jdbc.queryForObject("INSERT INTO hr_holiday (organization_id, day, name, created_by) VALUES (?, ?, ?, ?) RETURNING id",
                UUID.class, orgId, r.day(), r.name().trim(), user());
        return new Holiday(id, r.day(), r.name().trim());
    }

    @Transactional
    public void deleteHoliday(UUID id) {
        UUID orgId = org();
        List<LocalDate> day = jdbc.queryForList("SELECT day FROM hr_holiday WHERE organization_id = ? AND id = ?", LocalDate.class, orgId, id);
        if (day.isEmpty()) throw new ResourceNotFoundException("Holiday not found");
        lock(orgId, day.get(0), day.get(0), "remove a holiday");
        jdbc.update("DELETE FROM hr_holiday WHERE id = ?", id);
    }

    // ── Leave types ──

    /** Adds the system types the organization does not have yet (two first loads at once: the second adds nothing). */
    void ensureTypes(UUID orgId) {
        Set<String> have = new HashSet<>(jdbc.queryForList(
                "SELECT upper(code) FROM hr_leave_type WHERE organization_id = ? AND deleted_at IS NULL", String.class, orgId));
        int position = 0;
        for (LeaveTypeRequest t : SYSTEM_TYPES) {
            position += 10;
            if (have.contains(t.code())) continue;
            jdbc.update("""
                    INSERT INTO hr_leave_type (organization_id, code, name, kind, paid_by, uses_balance, max_days, source_ref, system, position)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, true, ?)
                    ON CONFLICT DO NOTHING
                    """, orgId, t.code(), t.name(), t.kind(), t.paidBy(), t.usesBalance(), t.maxDays(), SYSTEM_SOURCES.get(t.code()), position);
        }
    }

    public List<LeaveType> types() {
        UUID orgId = org();
        ensureTypes(orgId);
        return jdbc.query("SELECT * FROM hr_leave_type WHERE organization_id = ? AND deleted_at IS NULL ORDER BY position, name",
                (rs, i) -> toDto(typeRow(rs)), orgId);
    }

    private static LeaveType toDto(Type t) {
        return new LeaveType(t.id(), t.code(), t.name(), t.kind(), t.paidBy(), t.usesBalance(), t.maxDays(), t.sourceRef(), t.system(),
                t.active(), t.position());
    }

    @Transactional
    public LeaveType saveType(UUID id, LeaveTypeRequest r) {
        UUID orgId = org();
        ensureTypes(orgId);
        String name = r.name().trim();
        if (r.maxDays() != null && r.maxDays().signum() <= 0) throw new IllegalArgumentException("The days allowed must be above zero");
        boolean active = r.active() == null || r.active();
        if (id != null) {
            Type t = jdbc.query("SELECT * FROM hr_leave_type WHERE organization_id = ? AND id = ? AND deleted_at IS NULL",
                    (rs, i) -> typeRow(rs), orgId, id).stream().findFirst().orElseThrow(() -> new ResourceNotFoundException("Leave type not found"));
            if (t.system()) {
                // What the law fixes stays: the code, what kind of leave it is, who pays and whether it uses the balance.
                jdbc.update("UPDATE hr_leave_type SET name = ?, max_days = ?, active = ?, updated_at = now() WHERE id = ?",
                        name, r.maxDays(), active, id);
                UUID systemId = id;
                return types().stream().filter(x -> x.id().equals(systemId)).findFirst().orElseThrow();
            }
        }
        String code = r.code().trim().toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9_]", "_");
        String kind = r.kind().trim().toUpperCase(Locale.ROOT);
        String paidBy = r.paidBy().trim().toUpperCase(Locale.ROOT);
        if (!KINDS.contains(kind)) throw new IllegalArgumentException("Unknown kind of leave: " + r.kind());
        if (!PAID_BY.contains(paidBy)) throw new IllegalArgumentException("Unknown payer: " + r.paidBy());
        if ("ANNUAL".equals(kind) || r.usesBalance()) {
            throw new IllegalArgumentException("Paid annual leave is the system type CP: a new type cannot use the balance");
        }
        if ("UNPAID".equals(kind) && !"NONE".equals(paidBy)) throw new IllegalArgumentException("Unpaid leave is paid by no one");
        Integer clash = jdbc.queryForObject("SELECT count(*) FROM hr_leave_type WHERE organization_id = ? AND upper(code) = ? "
                + "AND deleted_at IS NULL AND id IS DISTINCT FROM ?", Integer.class, orgId, code, id);
        if (clash != null && clash > 0) throw new IllegalArgumentException("The code " + code + " is already used");
        if (id == null) {
            Integer pos = jdbc.queryForObject("SELECT coalesce(max(position), 0) + 10 FROM hr_leave_type WHERE organization_id = ?",
                    Integer.class, orgId);
            id = jdbc.queryForObject("""
                    INSERT INTO hr_leave_type (organization_id, code, name, kind, paid_by, uses_balance, max_days, active, position)
                    VALUES (?, ?, ?, ?, ?, false, ?, ?, ?) RETURNING id
                    """, UUID.class, orgId, code, name, kind, paidBy, r.maxDays(), active, pos);
        } else {
            Integer used = jdbc.queryForObject("SELECT count(*) FROM hr_leave_request WHERE type_id = ? AND status IN ('PENDING','APPROVED')",
                    Integer.class, id);
            Type old = jdbc.query("SELECT * FROM hr_leave_type WHERE id = ?", (rs, i) -> typeRow(rs), id).get(0);
            if (used != null && used > 0 && (!old.kind().equals(kind) || !old.paidBy().equals(paidBy))) {
                throw new IllegalArgumentException("This type is used by leave requests: who pays for it cannot change");
            }
            jdbc.update("UPDATE hr_leave_type SET code = ?, name = ?, kind = ?, paid_by = ?, max_days = ?, active = ?, updated_at = now() WHERE id = ?",
                    code, name, kind, paidBy, r.maxDays(), active, id);
        }
        UUID saved = id;
        return types().stream().filter(x -> x.id().equals(saved)).findFirst().orElseThrow();
    }

    /** A system type or one in use is deactivated; any other is removed. */
    @Transactional
    public void deleteType(UUID id) {
        UUID orgId = org();
        Type t = jdbc.query("SELECT * FROM hr_leave_type WHERE organization_id = ? AND id = ? AND deleted_at IS NULL",
                (rs, i) -> typeRow(rs), orgId, id).stream().findFirst().orElseThrow(() -> new ResourceNotFoundException("Leave type not found"));
        Integer used = jdbc.queryForObject("SELECT count(*) FROM hr_leave_request WHERE type_id = ?", Integer.class, id);
        if (t.system() || (used != null && used > 0)) {
            jdbc.update("UPDATE hr_leave_type SET active = false, updated_at = now() WHERE id = ?", id);
        } else {
            jdbc.update("UPDATE hr_leave_type SET deleted_at = now() WHERE id = ?", id);
        }
    }

    // ── Requests ──

    private static final String REQUESTS = """
            SELECT r.*, e.first_name || ' ' || e.last_name AS employee_name, u.name AS unit_name, t.code AS type_code,
                   t.name AS type_name, t.kind AS type_kind, t.paid_by, t.uses_balance,
                   rb.display_name AS requested_by_name, db.display_name AS decided_by_name
            FROM hr_leave_request r JOIN employee e ON e.id = r.employee_id JOIN hr_leave_type t ON t.id = r.type_id
            LEFT JOIN hr_org_unit u ON u.id = e.org_unit_id
            LEFT JOIN app_user rb ON rb.id = r.requested_by LEFT JOIN app_user db ON db.id = r.decided_by
            """;

    public List<LeaveRequest> requests(String status, UUID employeeId, LocalDate from, LocalDate to) {
        UUID orgId = org();
        StringBuilder sql = new StringBuilder(REQUESTS).append(" WHERE r.organization_id = ?");
        List<Object> args = new ArrayList<>(List.of(orgId));
        if (status != null && !status.isBlank()) { sql.append(" AND r.status = ?"); args.add(status.trim().toUpperCase(Locale.ROOT)); }
        if (employeeId != null) { sql.append(" AND r.employee_id = ?"); args.add(employeeId); }
        if (from != null) { sql.append(" AND r.end_date >= ?"); args.add(from); }
        if (to != null) { sql.append(" AND r.start_date <= ?"); args.add(to); }
        sql.append(" ORDER BY r.start_date DESC, e.last_name");
        Map<UUID, UUID> managers = hr.managers(orgId);
        Map<UUID, String> names = employeeNames(orgId);
        Set<String> validated = validatedPeriods(orgId);
        return jdbc.query(sql.toString(), (rs, i) -> request(rs, managers, names, validated), args.toArray());
    }

    private LeaveRequest request(ResultSet rs, Map<UUID, UUID> managers, Map<UUID, String> names, Set<String> validated) throws SQLException {
        UUID emp = rs.getObject("employee_id", UUID.class);
        LocalDate start = rs.getObject("start_date", LocalDate.class);
        LocalDate end = rs.getObject("end_date", LocalDate.class);
        UUID mgr = managers.get(emp);
        return new LeaveRequest(rs.getObject("id", UUID.class), emp, rs.getString("employee_name"), rs.getString("unit_name"),
                mgr == null ? null : names.get(mgr), rs.getObject("type_id", UUID.class), rs.getString("type_code"), rs.getString("type_name"),
                rs.getString("type_kind"), rs.getString("paid_by"), rs.getBoolean("uses_balance"), start, end, rs.getBigDecimal("days"),
                rs.getString("status"), rs.getString("reason"), rs.getString("override_reason"), instant(rs.getTimestamp("requested_at")),
                rs.getString("requested_by_name"), rs.getString("decided_by_name"), instant(rs.getTimestamp("decided_at")),
                rs.getString("decision_note"), touches(validated, start, end));
    }

    private LeaveRequest request(UUID id) {
        UUID orgId = org();
        return jdbc.query(REQUESTS + " WHERE r.organization_id = ? AND r.id = ?",
                (rs, i) -> request(rs, hr.managers(orgId), employeeNames(orgId), validatedPeriods(orgId)), orgId, id)
                .stream().findFirst().orElseThrow(() -> new ResourceNotFoundException("Leave request not found"));
    }

    public Preview preview(LeaveRequestBody b) {
        Ctx ctx = new Ctx(org());
        return preview(ctx, b, null);
    }

    private Preview preview(Ctx ctx, LeaveRequestBody b, UUID self) {
        Emp e = ctx.emp(b.employeeId());
        Type t = ctx.type(b.typeId());
        checkDates(e, b.startDate(), b.endDate());
        int days = ctx.count(b.startDate(), b.endDate(), ctx.sickDates(e.id()));
        int calendar = (int) ChronoUnit.DAYS.between(b.startDate(), b.endDate()) + 1;
        List<String> warnings = new ArrayList<>();
        BigDecimal before = null;
        BigDecimal after = null;
        if (days == 0 && !"MATERNITY".equals(t.kind())) warnings.add("NO_DAYS");
        if (t.usesBalance()) {
            Balance bal = balance(ctx, e, b.endDate(), self);
            before = bal.balance();
            after = before.subtract(BigDecimal.valueOf(days));
            if (after.signum() < 0) warnings.add("BALANCE");
            if (!LeaveRules.eligible(e.hire(), b.startDate(), eligibilityMonths(ctx))) warnings.add("NOT_ELIGIBLE");
        }
        if (t.maxDays() != null) {
            int measured = "MATERNITY".equals(t.kind()) ? calendar : days;
            if (BigDecimal.valueOf(measured).compareTo(t.maxDays()) > 0) warnings.add("MAX_DAYS");
        }
        UUID mgr = hr.managers(ctx.orgId).get(e.id());
        return new Preview(days, calendar, before, after, warnings, mgr == null ? null : ctx.emps.containsKey(mgr) ? ctx.emps.get(mgr).name() : null);
    }

    private static void checkDates(Emp e, LocalDate start, LocalDate end) {
        if (end.isBefore(start)) throw new IllegalArgumentException("The last day is before the first");
        if (e.hire() != null && start.isBefore(e.hire())) throw new IllegalArgumentException("The leave starts before the hire date");
        if (e.exit() != null && end.isAfter(e.exit())) throw new IllegalArgumentException("The leave ends after the exit date");
        if (ChronoUnit.DAYS.between(start, end) > 366) throw new IllegalArgumentException("A leave lasts a year at most");
    }

    private int eligibilityMonths(Ctx ctx) {
        BigDecimal m = ctx.params().optional(PayrollParameters.LEAVE_ELIGIBILITY_MONTHS);
        return m == null ? 0 : m.intValue();
    }

    @Transactional
    public LeaveRequest create(LeaveRequestBody b) {
        UUID orgId = org();
        Ctx ctx = new Ctx(orgId);
        Type t = ctx.type(b.typeId());
        if (!t.active()) throw new IllegalArgumentException("This leave type is no longer used");
        Preview p = preview(ctx, b, null);
        if (p.warnings().contains("NO_DAYS")) throw new IllegalArgumentException("There is no working day in these dates");
        overlap(orgId, b.employeeId(), b.startDate(), b.endDate(), null);
        lock(orgId, b.startDate(), b.endDate(), "record this leave");
        boolean approve = Boolean.TRUE.equals(b.approve());
        String override = blank(b.overrideReason());
        if (approve) needReason(p, override);
        UUID id = jdbc.queryForObject("""
                INSERT INTO hr_leave_request (organization_id, employee_id, type_id, start_date, end_date, days, status, reason,
                    override_reason, requested_by, decided_by, decided_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id
                """, UUID.class, orgId, b.employeeId(), b.typeId(), b.startDate(), b.endDate(), BigDecimal.valueOf(p.days()),
                approve ? "APPROVED" : "PENDING", blank(b.reason()), approve ? override : null, user(), approve ? user() : null,
                approve ? Timestamp.from(Instant.now()) : null);
        return request(id);
    }

    @Transactional
    public LeaveRequest approve(UUID id, Decision d) {
        UUID orgId = org();
        Req r = req(orgId, id);
        if (!"PENDING".equals(r.status())) throw new IllegalArgumentException("Only a pending request can be approved");
        Ctx ctx = new Ctx(orgId);
        Preview p = preview(ctx, new LeaveRequestBody(r.employeeId(), r.typeId(), r.start(), r.end(), null, true, null), id);
        String override = blank(d == null ? null : d.overrideReason());
        needReason(p, override);
        lock(orgId, r.start(), r.end(), "approve this leave");
        jdbc.update("""
                UPDATE hr_leave_request SET status = 'APPROVED', days = ?, override_reason = ?, decided_by = ?, decided_at = now(),
                    decision_note = ?, updated_at = now() WHERE id = ?
                """, BigDecimal.valueOf(p.days()), override, user(), blank(d == null ? null : d.note()), id);
        return request(id);
    }

    @Transactional
    public LeaveRequest refuse(UUID id, Decision d) {
        UUID orgId = org();
        Req r = req(orgId, id);
        if (!"PENDING".equals(r.status())) throw new IllegalArgumentException("Only a pending request can be refused");
        jdbc.update("UPDATE hr_leave_request SET status = 'REFUSED', decided_by = ?, decided_at = now(), decision_note = ?, updated_at = now() "
                + "WHERE id = ?", user(), blank(d == null ? null : d.note()), id);
        return request(id);
    }

    @Transactional
    public LeaveRequest cancel(UUID id) {
        UUID orgId = org();
        Req r = req(orgId, id);
        if (!"PENDING".equals(r.status()) && !"APPROVED".equals(r.status())) {
            throw new IllegalArgumentException("This request is already " + r.status().toLowerCase(Locale.ROOT));
        }
        lock(orgId, r.start(), r.end(), "cancel this leave");
        jdbc.update("UPDATE hr_leave_request SET status = 'CANCELLED', cancelled_by = ?, cancelled_at = now(), updated_at = now() WHERE id = ?",
                user(), id);
        return request(id);
    }

    private static void needReason(Preview p, String override) {
        List<String> needs = p.warnings().stream().filter(w -> !w.equals("NO_DAYS")).toList();
        if (!needs.isEmpty() && override == null) {
            throw new IllegalArgumentException("Give a reason to approve this leave (" + String.join(", ", needs) + ")");
        }
    }

    private Req req(UUID orgId, UUID id) {
        return jdbc.query("SELECT * FROM hr_leave_request WHERE organization_id = ? AND id = ?", (rs, i) -> new Req(
                rs.getObject("id", UUID.class), rs.getObject("employee_id", UUID.class), rs.getObject("type_id", UUID.class),
                rs.getObject("start_date", LocalDate.class), rs.getObject("end_date", LocalDate.class), rs.getBigDecimal("days"),
                rs.getString("status"), rs.getString("override_reason")), orgId, id)
                .stream().findFirst().orElseThrow(() -> new ResourceNotFoundException("Leave request not found"));
    }

    /** One pending or approved leave at a time for a given day. */
    private void overlap(UUID orgId, UUID employeeId, LocalDate start, LocalDate end, UUID self) {
        List<String> clash = jdbc.queryForList("""
                SELECT to_char(start_date, 'DD/MM/YYYY') || ' – ' || to_char(end_date, 'DD/MM/YYYY') FROM hr_leave_request
                WHERE organization_id = ? AND employee_id = ? AND status IN ('PENDING', 'APPROVED') AND id IS DISTINCT FROM ?
                    AND start_date <= ? AND end_date >= ?
                """, String.class, orgId, employeeId, self, end, start);
        if (!clash.isEmpty()) throw new IllegalArgumentException("This employee already has leave on these dates (" + clash.get(0) + ")");
    }

    // ── Balances ──

    public List<Balance> balances(LocalDate asOf) {
        Ctx ctx = new Ctx(org());
        LocalDate on = asOf == null ? today() : asOf;
        List<Balance> out = new ArrayList<>();
        for (Emp e : ctx.emps.values()) {
            if (e.hire() == null || e.hire().isAfter(on) || (e.exit() != null && e.exit().isBefore(on.withDayOfYear(1)))) continue;
            out.add(balance(ctx, e, on, null));
        }
        return out;
    }

    /**
     * The paid leave days each employee would be paid on leaving on a date, for the cut-off: the same rule as a leaver's
     * payout ({@link #owed}, with the same art. 251 limit), so the accrual and the final payslip cannot drift apart. Only
     * the started month is not added: the cut-off accrues what is earned on the date.
     */
    Map<UUID, Owed> owedAt(UUID orgId, LocalDate on) {
        Ctx ctx = new Ctx(orgId);
        Map<UUID, Owed> out = new LinkedHashMap<>();
        for (Emp e : ctx.emps.values()) {
            if (e.hire() == null || e.hire().isAfter(on) || (e.exit() != null && e.exit().isBefore(on))) continue;
            out.put(e.id(), owed(ctx, e, on, balance(ctx, e, on, null), false));
        }
        return out;
    }

    /** Leave days owed on leaving: {@code days} after the art. 251 limit, {@code beyond} the days the limit left out. */
    record Owed(BigDecimal days, BigDecimal beyond) {}

    public BalanceDetail balanceDetail(UUID employeeId, LocalDate asOf) {
        UUID orgId = org();
        Ctx ctx = new Ctx(orgId);
        Emp e = ctx.emp(employeeId);
        Balance b = balance(ctx, e, asOf == null ? today() : asOf, null);
        return new BalanceDetail(b, adjustments(orgId, employeeId), requests(null, employeeId, null, null));
    }

    private List<Adjustment> adjustments(UUID orgId, UUID employeeId) {
        return jdbc.query("""
                SELECT a.*, u.display_name AS by_name FROM hr_leave_adjustment a LEFT JOIN app_user u ON u.id = a.created_by
                WHERE a.organization_id = ? AND a.employee_id = ? AND a.deleted_at IS NULL ORDER BY a.on_date DESC, a.created_at DESC
                """, (rs, i) -> new Adjustment(rs.getObject("id", UUID.class), rs.getObject("employee_id", UUID.class), rs.getString("kind"),
                rs.getObject("on_date", LocalDate.class), rs.getBigDecimal("days"), rs.getString("reason"), rs.getString("by_name"),
                instant(rs.getTimestamp("created_at"))), orgId, employeeId);
    }

    /**
     * The paid-leave balance on a date. Leave taken counts its working days, less sick days (art. 235), from the start of
     * the accrual; {@code skip} leaves a request out (the one being decided).
     */
    Balance balance(Ctx ctx, Emp e, LocalDate on, UUID skip) {
        PayrollParameters p = ctx.params();
        BigDecimal perMonth = p.optional(PayrollParameters.LEAVE_DAYS_PER_MONTH);
        BigDecimal senDays = p.optional(PayrollParameters.LEAVE_SENIORITY_DAYS);
        BigDecimal senYears = p.optional(PayrollParameters.LEAVE_SENIORITY_YEARS);
        BigDecimal max = p.optional(PayrollParameters.LEAVE_ANNUAL_MAX);
        if (perMonth == null || senDays == null || senYears == null) {
            throw new IllegalArgumentException("The paid-leave values are not confirmed (Payroll settings)");
        }
        BigDecimal opening = BigDecimal.ZERO;
        LocalDate from = e.hire();
        List<Map<String, Object>> adj = jdbc.queryForList("SELECT kind, on_date, days FROM hr_leave_adjustment "
                + "WHERE organization_id = ? AND employee_id = ? AND deleted_at IS NULL", ctx.orgId, e.id());
        for (Map<String, Object> a : adj) {
            if ("OPENING".equals(a.get("kind"))) {
                opening = (BigDecimal) a.get("days");
                from = ((java.sql.Date) a.get("on_date")).toLocalDate();
            }
        }
        BigDecimal adjustments = BigDecimal.ZERO;
        for (Map<String, Object> a : adj) {
            LocalDate d = ((java.sql.Date) a.get("on_date")).toLocalDate();
            if ("ADJUSTMENT".equals(a.get("kind")) && !d.isBefore(from) && !d.isAfter(on)) adjustments = adjustments.add((BigDecimal) a.get("days"));
        }
        BigDecimal accrued = LeaveRules.accrued(from, on, e.seniorityStart(), perMonth, senDays, senYears.intValue(), max);
        Set<LocalDate> sick = ctx.sickDates(e.id());
        int taken = 0;
        int planned = 0;
        LocalDate accrualFrom = from;
        List<Req> approved = jdbc.query("""
                SELECT r.* FROM hr_leave_request r JOIN hr_leave_type t ON t.id = r.type_id
                WHERE r.organization_id = ? AND r.employee_id = ? AND r.status = 'APPROVED' AND t.uses_balance AND r.end_date >= ?
                """, (rs, i) -> new Req(rs.getObject("id", UUID.class), rs.getObject("employee_id", UUID.class), rs.getObject("type_id", UUID.class),
                rs.getObject("start_date", LocalDate.class), rs.getObject("end_date", LocalDate.class), rs.getBigDecimal("days"),
                rs.getString("status"), null), ctx.orgId, e.id(), accrualFrom);
        for (Req r : approved) {
            if (r.id().equals(skip)) continue;
            LocalDate a = r.start().isBefore(accrualFrom) ? accrualFrom : r.start();
            if (!a.isAfter(on)) taken += ctx.count(a, r.end().isAfter(on) ? on : r.end(), sick);
            if (r.end().isAfter(on)) planned += ctx.count(a.isAfter(on) ? a : on.plusDays(1), r.end(), sick);
        }
        Integer pending = jdbc.queryForObject("""
                SELECT coalesce(sum(r.days), 0)::int FROM hr_leave_request r JOIN hr_leave_type t ON t.id = r.type_id
                WHERE r.organization_id = ? AND r.employee_id = ? AND r.status = 'PENDING' AND t.uses_balance
                """, Integer.class, ctx.orgId, e.id());
        BigDecimal balance = opening.add(accrued).add(adjustments).subtract(BigDecimal.valueOf(taken)).subtract(BigDecimal.valueOf(planned));
        BigDecimal right = LeaveRules.annualRight(on, e.seniorityStart(), perMonth, senDays, senYears.intValue(), max);
        return new Balance(e.id(), e.name(), e.hire(), from, opening.setScale(2, RoundingMode.HALF_UP), accrued,
                adjustments.setScale(2, RoundingMode.HALF_UP), BigDecimal.valueOf(taken).setScale(2), BigDecimal.valueOf(planned).setScale(2),
                balance.setScale(2, RoundingMode.HALF_UP), right.setScale(2, RoundingMode.HALF_UP),
                LeaveRules.eligible(e.hire(), on, eligibilityMonths(ctx)), pending == null ? 0 : pending);
    }

    @Transactional
    public Adjustment adjust(AdjustmentRequest r) {
        UUID orgId = org();
        Ctx ctx = new Ctx(orgId);
        Emp e = ctx.emp(r.employeeId());
        String kind = r.kind().trim().toUpperCase(Locale.ROOT);
        if (!Set.of("OPENING", "ADJUSTMENT").contains(kind)) throw new IllegalArgumentException("Unknown kind: " + r.kind());
        if ("ADJUSTMENT".equals(kind) && r.days().signum() == 0) throw new IllegalArgumentException("An adjustment is a number of days other than zero");
        if (r.days().abs().compareTo(new BigDecimal("365")) > 0) throw new IllegalArgumentException("At most 365 days");
        if (e.hire() != null && r.onDate().isBefore(e.hire())) throw new IllegalArgumentException("The date is before the hire date");
        if ("OPENING".equals(kind)) {
            jdbc.update("UPDATE hr_leave_adjustment SET deleted_at = now(), deleted_by = ? WHERE organization_id = ? AND employee_id = ? "
                    + "AND kind = 'OPENING' AND deleted_at IS NULL", user(), orgId, e.id());
        }
        UUID id = jdbc.queryForObject("""
                INSERT INTO hr_leave_adjustment (organization_id, employee_id, kind, on_date, days, reason, created_by)
                VALUES (?, ?, ?, ?, ?, ?, ?) RETURNING id
                """, UUID.class, orgId, e.id(), kind, r.onDate(), r.days().setScale(1, RoundingMode.HALF_UP), r.reason().trim(), user());
        return adjustments(orgId, e.id()).stream().filter(a -> a.id().equals(id)).findFirst().orElseThrow();
    }

    @Transactional
    public void deleteAdjustment(UUID id) {
        int n = jdbc.update("UPDATE hr_leave_adjustment SET deleted_at = now(), deleted_by = ? WHERE organization_id = ? AND id = ? "
                + "AND deleted_at IS NULL", user(), org(), id);
        if (n == 0) throw new ResourceNotFoundException("Adjustment not found");
    }

    // ── Sick leave ──

    public List<SickLeave> sickLeaves(String status, UUID employeeId) {
        UUID orgId = org();
        Ctx ctx = new Ctx(orgId);
        StringBuilder sql = new StringBuilder("""
                SELECT s.*, d.title AS document_title FROM hr_sick_leave s LEFT JOIN hr_document d ON d.id = s.document_id AND d.deleted_at IS NULL
                WHERE s.organization_id = ?""");
        List<Object> args = new ArrayList<>(List.of(orgId));
        if (status != null && !status.isBlank()) { sql.append(" AND s.status = ?"); args.add(status.trim().toUpperCase(Locale.ROOT)); }
        if (employeeId != null) { sql.append(" AND s.employee_id = ?"); args.add(employeeId); }
        sql.append(" ORDER BY s.start_date DESC");
        Set<String> validated = validatedPeriods(orgId);
        // Cancelled leaves are not in the context: read the chain from all of them for display.
        Map<UUID, Sick> all = new HashMap<>();
        jdbc.query("SELECT * FROM hr_sick_leave WHERE organization_id = ?", rs -> { Sick x = sickRow(rs); all.put(x.id(), x); }, orgId);
        return jdbc.query(sql.toString(), (rs, i) -> sickDto(ctx, all, sickRow(rs), rs.getString("document_title"), validated), args.toArray());
    }

    private SickLeave sickDto(Ctx ctx, Map<UUID, Sick> all, Sick s, String documentTitle, Set<String> validated) {
        Sick first = s;
        for (int guard = 0; first.extendsId() != null && all.containsKey(first.extendsId()) && guard < 100; guard++) first = all.get(first.extendsId());
        LocalDate start = first.start();
        int waiting = ctx.waitingDays();
        Map<LocalDate, LeaveRules.SickDay> days = LeaveRules.sickDays(start, s.start(), s.end(), waiting, s.start(), s.end());
        int w = (int) days.values().stream().filter(d -> d == LeaveRules.SickDay.WAITING).count();
        PayrollParameters p = ctx.params();
        BigDecimal notice = p.optional(PayrollParameters.SICK_CNSS_NOTICE_DAYS);
        BigDecimal certAfter = p.optional(PayrollParameters.SICK_CERTIFICATE_AFTER_DAYS);
        LocalDate deadline = notice == null ? null : LeaveRules.cnssDeadline(start, notice.intValue());
        List<String> warnings = new ArrayList<>();
        if ("ACTIVE".equals(s.status())) {
            long spell = ChronoUnit.DAYS.between(start, s.end()) + 1;
            if (certAfter != null && spell > certAfter.intValue() && s.certificate() == null) warnings.add("CERTIFICATE_MISSING");
            // Only a sickness that lasts past the waiting days (through its extensions) is filed with the CNSS.
            LocalDate chainEnd = s.end();
            for (Sick x : all.values()) {
                Sick root = x;
                for (int g = 0; root.extendsId() != null && all.containsKey(root.extendsId()) && g < 100; g++) root = all.get(root.extendsId());
                if (root.id().equals(first.id()) && "ACTIVE".equals(x.status()) && x.end().isAfter(chainEnd)) chainEnd = x.end();
            }
            boolean cnssDays = ChronoUnit.DAYS.between(start, chainEnd) + 1 > waiting;
            if (s.cnssFiled() == null && s.extendsId() == null && cnssDays) {
                warnings.add(deadline != null && today().isAfter(deadline) ? "CNSS_LATE" : "CNSS_TO_FILE");
            }
            if (spell > 364) warnings.add("OVER_52_WEEKS");
        }
        Emp e = ctx.emps.get(s.employeeId());
        return new SickLeave(s.id(), s.employeeId(), e == null ? null : e.name(), s.start(), s.end(), s.extendsId(), start, days.size(), w,
                days.size() - w, ctx.waitingPaid, ctx.maintained, s.doctor(), s.certificate(), s.cnssFiled(), deadline, s.documentId(),
                documentTitle, s.status(), s.note(), touches(validated, s.start(), s.end()), warnings);
    }

    private SickLeave sickLeave(UUID id) {
        return sickLeaves(null, null).stream().filter(s -> s.id().equals(id)).findFirst()
                .orElseThrow(() -> new ResourceNotFoundException("Sick leave not found"));
    }

    @Transactional
    public SickLeave createSick(SickLeaveRequest r) {
        UUID orgId = org();
        Ctx ctx = new Ctx(orgId);
        Emp e = ctx.emp(r.employeeId());
        checkSickDates(e, r.startDate(), r.endDate());
        sickOverlap(orgId, e.id(), r.startDate(), r.endDate(), null);
        lock(orgId, r.startDate(), r.endDate(), "record this sick leave");
        UUID extendsId = extension(ctx, e.id(), r.startDate(), r.extendsId());
        checkDocument(orgId, e.id(), r.documentId());
        UUID id = jdbc.queryForObject("""
                INSERT INTO hr_sick_leave (organization_id, employee_id, start_date, end_date, extends_id, doctor, certificate_received_on,
                    cnss_filed_on, document_id, note, created_by)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id
                """, UUID.class, orgId, e.id(), r.startDate(), r.endDate(), extendsId, blank(r.doctor()), r.certificateReceivedOn(),
                r.cnssFiledOn(), r.documentId(), blank(r.note()), user());
        return sickLeave(id);
    }

    /**
     * Changes a sick leave. Its dates can change only while their months are open, and not when an extension follows it;
     * the certificate, the CNSS filing date, the doctor, the document and the note can always be completed.
     */
    @Transactional
    public SickLeave updateSick(UUID id, SickLeaveRequest r) {
        UUID orgId = org();
        Ctx ctx = new Ctx(orgId);
        Sick s = ctx.sick.get(id);
        if (s == null) throw new ResourceNotFoundException("Sick leave not found");
        if (!s.employeeId().equals(r.employeeId())) throw new IllegalArgumentException("A sick leave cannot move to another employee");
        Emp e = ctx.emp(s.employeeId());
        boolean datesChange = !s.start().equals(r.startDate()) || !s.end().equals(r.endDate());
        if (datesChange) {
            checkSickDates(e, r.startDate(), r.endDate());
            lock(orgId, s.start(), s.end(), "change this sick leave");
            lock(orgId, r.startDate(), r.endDate(), "change this sick leave");
            boolean followed = ctx.sick.values().stream().anyMatch(x -> id.equals(x.extendsId()));
            if (followed) throw new IllegalArgumentException("An extension follows this sick leave: change or cancel the extension first");
            if (s.extendsId() != null && !r.startDate().equals(s.start())) {
                throw new IllegalArgumentException("An extension starts the day after the leave it extends");
            }
            sickOverlap(orgId, e.id(), r.startDate(), r.endDate(), id);
        }
        checkDocument(orgId, e.id(), r.documentId());
        jdbc.update("""
                UPDATE hr_sick_leave SET start_date = ?, end_date = ?, doctor = ?, certificate_received_on = ?, cnss_filed_on = ?,
                    document_id = ?, note = ?, updated_at = now() WHERE id = ?
                """, r.startDate(), r.endDate(), blank(r.doctor()), r.certificateReceivedOn(), r.cnssFiledOn(), r.documentId(),
                blank(r.note()), id);
        return sickLeave(id);
    }

    @Transactional
    public SickLeave cancelSick(UUID id) {
        UUID orgId = org();
        Ctx ctx = new Ctx(orgId);
        Sick s = ctx.sick.get(id);
        if (s == null) throw new ResourceNotFoundException("Sick leave not found");
        if (ctx.sick.values().stream().anyMatch(x -> id.equals(x.extendsId()))) {
            throw new IllegalArgumentException("An extension follows this sick leave: cancel the extension first");
        }
        lock(orgId, s.start(), s.end(), "cancel this sick leave");
        jdbc.update("UPDATE hr_sick_leave SET status = 'CANCELLED', cancelled_by = ?, cancelled_at = now(), updated_at = now() WHERE id = ?",
                user(), id);
        return sickLeave(id);
    }

    private static void checkSickDates(Emp e, LocalDate start, LocalDate end) {
        if (end.isBefore(start)) throw new IllegalArgumentException("The last day is before the first");
        if (e.hire() != null && start.isBefore(e.hire())) throw new IllegalArgumentException("The sick leave starts before the hire date");
        if (e.exit() != null && end.isAfter(e.exit())) throw new IllegalArgumentException("The sick leave ends after the exit date");
        if (ChronoUnit.DAYS.between(start, end) > 366) throw new IllegalArgumentException("Record a long sickness as extensions of a year at most");
    }

    private void sickOverlap(UUID orgId, UUID employeeId, LocalDate start, LocalDate end, UUID self) {
        Integer n = jdbc.queryForObject("""
                SELECT count(*) FROM hr_sick_leave WHERE organization_id = ? AND employee_id = ? AND status = 'ACTIVE'
                    AND id IS DISTINCT FROM ? AND start_date <= ? AND end_date >= ?
                """, Integer.class, orgId, employeeId, self, end, start);
        if (n != null && n > 0) throw new IllegalArgumentException("This employee is already on sick leave on these dates");
    }

    /** The leave this one extends: the one given, or the active one ending the day before (same sickness). */
    private UUID extension(Ctx ctx, UUID employeeId, LocalDate start, UUID given) {
        if (given != null) {
            Sick prev = ctx.sick.get(given);
            if (prev == null || !prev.employeeId().equals(employeeId)) throw new IllegalArgumentException("The leave extended is not this employee's");
            if (!prev.end().plusDays(1).equals(start)) throw new IllegalArgumentException("An extension starts the day after the leave it extends");
            return given;
        }
        return ctx.sick.values().stream().filter(x -> x.employeeId().equals(employeeId) && x.end().plusDays(1).equals(start))
                .map(Sick::id).findFirst().orElse(null);
    }

    private void checkDocument(UUID orgId, UUID employeeId, UUID documentId) {
        if (documentId == null) return;
        Integer n = jdbc.queryForObject("SELECT count(*) FROM hr_document WHERE organization_id = ? AND id = ? AND employee_id = ? "
                + "AND deleted_at IS NULL", Integer.class, orgId, documentId, employeeId);
        if (n == null || n == 0) throw new IllegalArgumentException("The certificate is not one of this employee's documents");
    }

    // ── Calendar and summary ──

    public Calendar calendar(String period) {
        YearMonth month = PayrollCalcService.period(period);
        UUID orgId = org();
        Ctx ctx = new Ctx(orgId);
        LocalDate first = month.atDay(1);
        LocalDate last = month.atEndOfMonth();
        Map<LocalDate, String> holidayNames = new HashMap<>();
        jdbc.query("SELECT day, name FROM hr_holiday WHERE organization_id = ? AND day BETWEEN ? AND ?", rs -> {
            holidayNames.put(rs.getObject("day", LocalDate.class), rs.getString("name"));
        }, orgId, first, last);
        List<CalendarDay> days = new ArrayList<>();
        for (LocalDate d = first; !d.isAfter(last); d = d.plusDays(1)) {
            days.add(new CalendarDay(d, LeaveRules.counted(d, ctx.working, ctx.holidays), holidayNames.get(d)));
        }
        Map<UUID, List<CalendarEntry>> entries = new HashMap<>();
        jdbc.query("""
                SELECT r.id, r.employee_id, r.start_date, r.end_date, r.status, t.code, t.name FROM hr_leave_request r
                JOIN hr_leave_type t ON t.id = r.type_id
                WHERE r.organization_id = ? AND r.status IN ('PENDING', 'APPROVED') AND r.start_date <= ? AND r.end_date >= ?
                ORDER BY r.start_date
                """, rs -> {
            entries.computeIfAbsent(rs.getObject("employee_id", UUID.class), k -> new ArrayList<>()).add(new CalendarEntry(
                    rs.getObject("id", UUID.class), "LEAVE", rs.getString("code"), rs.getString("name"), rs.getString("status"),
                    rs.getObject("start_date", LocalDate.class), rs.getObject("end_date", LocalDate.class)));
        }, orgId, last, first);
        for (Sick s : ctx.sick.values()) {
            if (s.start().isAfter(last) || s.end().isBefore(first)) continue;
            entries.computeIfAbsent(s.employeeId(), k -> new ArrayList<>()).add(new CalendarEntry(s.id(), "SICK", "SICK", "Arrêt maladie",
                    "ACTIVE", s.start(), s.end()));
        }
        List<CalendarRow> rows = new ArrayList<>();
        for (Emp e : ctx.emps.values()) {
            if (e.hire() == null || e.hire().isAfter(last) || (e.exit() != null && e.exit().isBefore(first))) continue;
            rows.add(new CalendarRow(e.id(), e.name(), e.unitName(), entries.getOrDefault(e.id(), List.of())));
        }
        return new Calendar(month.toString(), days, rows);
    }

    public Summary summary() {
        UUID orgId = org();
        LocalDate today = today();
        Integer pending = jdbc.queryForObject("SELECT count(*) FROM hr_leave_request WHERE organization_id = ? AND status = 'PENDING'",
                Integer.class, orgId);
        Integer absent = jdbc.queryForObject("""
                SELECT count(DISTINCT employee_id) FROM (
                    SELECT employee_id FROM hr_leave_request WHERE organization_id = ? AND status = 'APPROVED' AND ? BETWEEN start_date AND end_date
                    UNION ALL
                    SELECT employee_id FROM hr_sick_leave WHERE organization_id = ? AND status = 'ACTIVE' AND ? BETWEEN start_date AND end_date) a
                """, Integer.class, orgId, today, orgId, today);
        Integer sick = jdbc.queryForObject("SELECT count(DISTINCT employee_id) FROM hr_sick_leave WHERE organization_id = ? AND status = 'ACTIVE' "
                + "AND ? BETWEEN start_date AND end_date", Integer.class, orgId, today);
        Integer docs = jdbc.queryForObject("SELECT count(*) FROM hr_document WHERE organization_id = ? AND deleted_at IS NULL "
                + "AND expires_on IS NOT NULL AND expires_on <= ?", Integer.class, orgId, today.plusDays(30));
        int cnss = (int) sickLeaves("ACTIVE", null).stream()
                .filter(x -> x.warnings().contains("CNSS_TO_FILE") || x.warnings().contains("CNSS_LATE")).count();
        return new Summary(n(pending), n(absent), n(sick), n(docs), cnss);
    }

    // ── Payroll ──

    /**
     * What each employee's month takes from the leave records: the days off the gross (unpaid leave, leave the CNSS
     * pays, sick days the employer does not pay) as items for the engine, and what the payslip shows. On a day with both
     * a sick leave and a leave, the sick leave counts (art. 235).
     */
    public Map<UUID, PayrollMonth> forPayroll(UUID orgId, YearMonth month, List<PayrollEngine.EmployeeInput> staff) {
        Ctx ctx = new Ctx(orgId);
        LocalDate first = month.atDay(1);
        LocalDate last = month.atEndOfMonth();
        List<Object[]> leaves = jdbc.query("""
                SELECT employee_id, type_id, start_date, end_date FROM hr_leave_request
                WHERE organization_id = ? AND status = 'APPROVED' AND start_date <= ? AND end_date >= ?
                """, (rs, i) -> new Object[]{rs.getObject("employee_id", UUID.class), rs.getObject("type_id", UUID.class),
                rs.getObject("start_date", LocalDate.class), rs.getObject("end_date", LocalDate.class)}, orgId, last, first);
        boolean anySick = ctx.sick.values().stream().anyMatch(s -> !s.start().isAfter(last) && !s.end().isBefore(first));
        int waiting = anySick ? ctx.waitingDays() : 0;
        Map<UUID, PayrollMonth> out = new HashMap<>();
        for (PayrollEngine.EmployeeInput e : staff) {
            LocalDate from = e.hireDate().isAfter(first) ? e.hireDate() : first;
            LocalDate to = e.exitDate() != null && e.exitDate().isBefore(last) ? e.exitDate() : last;
            if (from.isAfter(to)) continue;
            Map<LocalDate, LeaveRules.SickDay> sickDays = new TreeMap<>();
            for (Sick s : ctx.sick.values()) {
                if (!s.employeeId().equals(e.id())) continue;
                sickDays.putAll(LeaveRules.sickDays(ctx.sicknessStart(s), s.start(), s.end(), waiting, from, to));
            }
            Map<LocalDate, Type> leaveDays = new TreeMap<>();
            for (Object[] l : leaves) {
                if (!l[0].equals(e.id())) continue;
                Type t = ctx.types.get((UUID) l[1]);
                if (t == null) continue;
                LocalDate a = ((LocalDate) l[2]).isBefore(from) ? from : (LocalDate) l[2];
                LocalDate b = ((LocalDate) l[3]).isAfter(to) ? to : (LocalDate) l[3];
                for (LocalDate d = a; !d.isAfter(b); d = d.plusDays(1)) if (!sickDays.containsKey(d)) leaveDays.put(d, t);
            }
            int waitingCount = (int) sickDays.values().stream().filter(d -> d == LeaveRules.SickDay.WAITING).count();
            int cnssCount = sickDays.size() - waitingCount;
            Map<String, Integer> unpaid = new LinkedHashMap<>();
            Map<String, Integer> byCnss = new LinkedHashMap<>();
            int paidLeave = 0;
            int other = 0;
            for (Map.Entry<LocalDate, Type> d : leaveDays.entrySet()) {
                Type t = d.getValue();
                if ("NONE".equals(t.paidBy())) unpaid.merge(t.name(), 1, Integer::sum);
                else if ("CNSS".equals(t.paidBy())) byCnss.merge(t.name(), 1, Integer::sum);
                if (!LeaveRules.counted(d.getKey(), ctx.working, ctx.holidays)) continue;
                if (t.usesBalance()) paidLeave++;
                else other++;
            }
            List<PayrollEngine.Item> items = new ArrayList<>();
            unpaid.forEach((label, n) -> items.add(new PayrollEngine.Item("UNPAID_LEAVE_DAYS", label, BigDecimal.valueOf(n), null)));
            byCnss.forEach((label, n) -> items.add(new PayrollEngine.Item("CNSS_LEAVE_DAYS", label + " – indemnisé par la CNSS",
                    BigDecimal.valueOf(n), null)));
            if (waitingCount > 0 && !ctx.waitingPaid) {
                items.add(new PayrollEngine.Item("SICK_WAITING_DAYS", null, BigDecimal.valueOf(waitingCount), null));
            }
            if (cnssCount > 0 && !ctx.maintained) {
                items.add(new PayrollEngine.Item("SICK_CNSS_DAYS", null, BigDecimal.valueOf(cnssCount), null));
            }
            Set<LocalDate> away = new HashSet<>(sickDays.keySet());
            away.addAll(leaveDays.keySet());
            int present = ctx.count(from, to, away);
            BigDecimal balance = null;
            BigDecimal payout = null;
            Emp emp = ctx.emps.get(e.id());
            if (emp != null && emp.hire() != null) {
                Balance b = balance(ctx, emp, to, null);
                balance = b.balance().add(b.planned());
                if (e.exitDate() != null && !e.exitDate().isBefore(first) && !e.exitDate().isAfter(last)) {
                    payout = payoutDays(ctx, emp, e.exitDate(), b);
                }
            }
            out.put(e.id(), new PayrollMonth(items, present, BigDecimal.valueOf(paidLeave), balance,
                    ctx.waitingPaid ? waitingCount : 0, cnssCount,
                    ctx.waitingPaid ? 0 : waitingCount, BigDecimal.valueOf(other), payout));
        }
        return out;
    }

    /**
     * The paid leave owed to an employee who leaves on {@code exit} (Code du travail, art. 251-252): the balance on that
     * day (leave approved after it is not taken), plus what the started month earns (art. 251: a started month counts as
     * a full one), at most what was earned in the year of leaving and the two before it (art. 251). Nothing under one
     * month of service (art. 252). A proposal: HR reviews it, since balances may miss leave taken before Bento.
     */
    BigDecimal payoutDays(Ctx ctx, Emp e, LocalDate exit, Balance b) {
        return owed(ctx, e, exit, b, true).days();
    }

    /**
     * The one rule for the leave owed on leaving on {@code exit}, shared by the leaver's payout and the cut-off accrual.
     * Art. 251 (loi 65-99): the indemnity covers the leave "afférents aux 2 années antérieures" not taken, and a started
     * month counts as a full one; read here as the calendar year of leaving and the two before it [À VÉRIFIER].
     * {@code startedMonth}: add the month started on {@code exit} (a leaver, art. 251), not for the cut-off accrual.
     */
    Owed owed(Ctx ctx, Emp e, LocalDate exit, Balance b, boolean startedMonth) {
        BigDecimal none = BigDecimal.ZERO.setScale(2);
        if (exit.isBefore(e.hire().plusMonths(1).minusDays(1))) return new Owed(none, none);
        PayrollParameters p = ctx.params();
        BigDecimal perMonth = p.optional(PayrollParameters.LEAVE_DAYS_PER_MONTH);
        BigDecimal senDays = p.optional(PayrollParameters.LEAVE_SENIORITY_DAYS);
        BigDecimal senYears = p.optional(PayrollParameters.LEAVE_SENIORITY_YEARS);
        BigDecimal max = p.optional(PayrollParameters.LEAVE_ANNUAL_MAX);
        LocalDate from = b.accrualFrom();
        LocalDate periodEnd = startedMonth ? LeaveRules.startedPeriodEnd(from, exit) : exit;
        BigDecimal started = LeaveRules.accrued(from, periodEnd, e.seniorityStart(), perMonth, senDays, senYears.intValue(), max)
                .subtract(b.accrued());
        BigDecimal owed = b.balance().add(b.planned()).add(started);
        LocalDate window = LocalDate.of(exit.getYear() - 2, 1, 1);
        BigDecimal cap = LeaveRules.accrued(from.isAfter(window) ? from : window, periodEnd, e.seniorityStart(), perMonth, senDays,
                senYears.intValue(), max);
        if (!from.isBefore(window)) cap = cap.add(b.opening()); // an opening balance dated in the window counts in full
        BigDecimal days = owed.min(cap).max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
        BigDecimal beyond = owed.max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP).subtract(days).max(BigDecimal.ZERO);
        return new Owed(days, beyond);
    }

    // ── Helpers ──

    /** Refuses a change touching a month whose payroll is validated. */
    void lock(UUID orgId, LocalDate from, LocalDate to, String what) {
        Set<String> validated = validatedPeriods(orgId);
        for (YearMonth m = YearMonth.from(from); !m.isAfter(YearMonth.from(to)); m = m.plusMonths(1)) {
            if (validated.contains(m.toString())) {
                throw new IllegalArgumentException("The payroll of " + m + " is validated: reopen it to " + what);
            }
        }
    }

    private Set<String> validatedPeriods(UUID orgId) {
        return new HashSet<>(jdbc.queryForList("SELECT period FROM payroll_calc_run WHERE organization_id = ? AND status = 'VALIDATED' "
                + "AND deleted_at IS NULL", String.class, orgId));
    }

    private static boolean touches(Set<String> validated, LocalDate from, LocalDate to) {
        for (YearMonth m = YearMonth.from(from); !m.isAfter(YearMonth.from(to)); m = m.plusMonths(1)) {
            if (validated.contains(m.toString())) return true;
        }
        return false;
    }

    private Map<UUID, String> employeeNames(UUID orgId) {
        Map<UUID, String> out = new HashMap<>();
        jdbc.query("SELECT id, first_name || ' ' || last_name AS n FROM employee WHERE organization_id = ?", rs -> {
            out.put(rs.getObject("id", UUID.class), rs.getString("n"));
        }, orgId);
        return out;
    }

    private static String blank(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    private static int n(Integer v) {
        return v == null ? 0 : v;
    }
}
