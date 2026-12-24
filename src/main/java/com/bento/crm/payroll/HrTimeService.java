package com.bento.crm.payroll;

import com.bento.crm.common.context.TenantContext;
import com.bento.crm.common.exception.ResourceNotFoundException;
import com.bento.crm.invitation.dto.CreateInvitationRequest;
import com.bento.crm.invitation.dto.InvitationResponse;
import com.bento.crm.invitation.service.InvitationService;
import com.bento.crm.payroll.HrTimeDtos.*;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.*;

/**
 * HR plan step 4.
 *
 * <ul>
 *   <li><b>Pointage</b>: each employee, signed in with their own Bento account (linked to their employee record), fills
 *   a weekly timesheet with normal hours and overtime at +25, +50 or +100 % with a reason, submits it, follows their
 *   leave and reads their payslips once HR has confirmed the payroll. Only their own data.</li>
 *   <li><b>Validation</b>: whoever Hierarchies makes someone's manager validates or sends back their timesheets and
 *   decides their leave; HR (HR_WRITE) can do it for anyone. No one validates their own week.</li>
 *   <li><b>HR time confirmation</b>: HR confirms a month once its weeks are decided; the month's timesheets lock and
 *   payroll takes the validated overtime as OVERTIME_25/50/100 hours. Reopening is refused once the payroll is
 *   validated.</li>
 *   <li><b>Accounts</b>: HR invites an employee from the profile (Bento's invitation email) or links an existing user.
 *   Whoever accepts the invitation is linked at their first sign-in and gets the Employee job role (AccessService).</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class HrTimeService {

    static final String HR_WRITE = "HR_WRITE";
    private static final String OVERTIME_LABEL = "Heures supplémentaires (pointage)";

    private final JdbcTemplate jdbc;
    private final HrService hr;
    private final HrLeaveService leave;
    private final PayrollParameterService parameters;
    /** Lazily: the PDFs need the payroll calculation, which needs this service. */
    private final ObjectProvider<PayslipPdfService> pdfs;
    private final InvitationService invitations;

    private record Emp(UUID id, String name, String jobTitle, String unitName, BigDecimal weeklyHours, LocalDate hire, LocalDate exit,
                       UUID userId) {}

    private record Sheet(UUID id, UUID employeeId, LocalDate weekStart, String status, Instant submittedAt, String decidedByName,
                         Instant decidedAt, String decisionNote) {}

    private static UUID org() {
        return TenantContext.getCurrentOrganizationId();
    }

    private static UUID user() {
        return PayrollParameterService.currentUser();
    }

    private static boolean hrWrite() {
        return has(HR_WRITE);
    }

    private static boolean has(String authority) {
        Authentication a = SecurityContextHolder.getContext().getAuthentication();
        return a != null && a.getAuthorities().stream().map(GrantedAuthority::getAuthority).anyMatch(authority::equals);
    }

    // ── Employees ──

    private static final String EMP = """
            SELECT e.id, e.first_name || ' ' || e.last_name AS name, e.job_title, u.name AS unit_name, e.weekly_hours, e.hire_date,
                   e.exit_date, e.user_id
            FROM employee e LEFT JOIN hr_org_unit u ON u.id = e.org_unit_id
            WHERE e.organization_id = ? AND e.deleted_at IS NULL
            """;

    private List<Emp> emps(UUID orgId, String extra, Object... args) {
        List<Object> all = new ArrayList<>(List.of(orgId));
        all.addAll(Arrays.asList(args));
        return jdbc.query(EMP + extra, (rs, i) -> new Emp(rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("job_title"),
                rs.getString("unit_name"), rs.getBigDecimal("weekly_hours"), rs.getObject("hire_date", LocalDate.class),
                rs.getObject("exit_date", LocalDate.class), rs.getObject("user_id", UUID.class)), all.toArray());
    }

    private Emp emp(UUID orgId, UUID id) {
        return emps(orgId, " AND e.id = ?", id).stream().findFirst().orElseThrow(() -> new ResourceNotFoundException("Employee not found"));
    }

    /** The signed-in person's employee record; refused for an API token and for a user no employee is linked to. */
    private Emp self(UUID orgId) {
        UUID me = user();
        if (me == null) throw new AccessDeniedException("Pointage is for a person signed in with their own account");
        return emps(orgId, " AND e.user_id = ?", me).stream().findFirst()
                .orElseThrow(() -> new ResourceNotFoundException("No employee record is linked to your account: ask HR to link it"));
    }

    /** Whether someone reports (in Hierarchies) to the employee linked to this user: who sees Validation. */
    public boolean managesTeam(UUID orgId, UUID userId) {
        if (orgId == null || userId == null) return false;
        return emps(orgId, " AND e.user_id = ?", userId).stream().findFirst()
                .map(e -> !team(orgId, e.id()).isEmpty()).orElse(false);
    }

    /** The employees whose manager (from Hierarchies) is this employee. */
    private Set<UUID> team(UUID orgId, UUID managerId) {
        Set<UUID> out = new HashSet<>();
        hr.managers(orgId).forEach((emp, mgr) -> { if (mgr.equals(managerId)) out.add(emp); });
        return out;
    }

    /** HR, or the employee's manager; never the employee themselves. */
    private void mayDecide(UUID orgId, UUID employeeId) {
        UUID me = user();
        Emp mine = me == null ? null : emps(orgId, " AND e.user_id = ?", me).stream().findFirst().orElse(null);
        if (mine != null && mine.id().equals(employeeId)) throw new AccessDeniedException("No one decides on their own time or leave");
        if (hrWrite()) return;
        if (mine == null || !team(orgId, mine.id()).contains(employeeId)) {
            throw new AccessDeniedException("Only this employee's manager or HR can decide");
        }
    }

    // ── Pointage ──

    public Me me() {
        UUID orgId = org();
        Emp e = self(orgId);
        Map<String, Object> g = jdbc.queryForList("""
                SELECT g.code, g.name FROM employee e LEFT JOIN hr_grade g ON g.id = e.grade_id WHERE e.id = ?
                """, e.id()).stream().findFirst().orElse(Map.of());
        Map<UUID, UUID> managers = hr.managers(orgId);
        UUID mgr = managers.get(e.id());
        String mgrName = mgr == null ? null : emps(orgId, " AND e.id = ?", mgr).stream().map(Emp::name).findFirst().orElse(null);
        int team = (int) managers.values().stream().filter(e.id()::equals).count();
        return new Me(e.id(), e.name(), e.jobTitle(), e.unitName(), (String) g.get("code"), (String) g.get("name"), mgrName,
                e.weeklyHours(), e.hire(), team > 0, team, hr.career(e.id()));
    }

    public Timesheet myWeek(LocalDate date) {
        UUID orgId = org();
        Emp e = self(orgId);
        return load(orgId, e, TimeRules.weekStart(date), true);
    }

    @Transactional
    public Timesheet saveMyWeek(LocalDate date, WeekRequest r) {
        UUID orgId = org();
        Emp e = self(orgId);
        LocalDate monday = TimeRules.weekStart(date);
        Sheet s = sheet(orgId, e.id(), monday).orElse(null);
        if (s != null && !"DRAFT".equals(s.status()) && !"RETURNED".equals(s.status())) {
            throw new IllegalStateException("This week is " + s.status().toLowerCase(Locale.ROOT)
                    + ": ask your manager to send it back to change it");
        }
        List<TimeRules.Day> days = days(monday, r.days(), e);
        Set<LocalDate> locked = locked(orgId, monday);
        Map<LocalDate, TimeRules.Day> before = s == null ? Map.of() : stored(s.id());
        for (LocalDate d : locked) {
            TimeRules.Day now = days.stream().filter(x -> x.date().equals(d)).findFirst().orElse(null);
            if (!same(before.get(d), now)) throw new IllegalArgumentException("The time of " + YearMonth.from(d) + " is confirmed: "
                    + d + " can't change");
        }
        UUID id = s != null ? s.id() : jdbc.queryForObject("""
                INSERT INTO hr_timesheet (organization_id, employee_id, week_start) VALUES (?, ?, ?) RETURNING id
                """, UUID.class, orgId, e.id(), monday);
        jdbc.update("DELETE FROM hr_timesheet_day WHERE timesheet_id = ?", id);
        for (TimeRules.Day d : days) {
            if (d.empty()) continue;
            jdbc.update("""
                    INSERT INTO hr_timesheet_day (timesheet_id, work_date, hours, overtime_25, overtime_50, overtime_100, overtime_reason, note)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """, id, d.date(), TimeRules.nz(d.hours()), TimeRules.nz(d.ot25()), TimeRules.nz(d.ot50()), TimeRules.nz(d.ot100()),
                    d.overtime().signum() > 0 ? d.reason().trim() : null, blank(d.note()));
        }
        jdbc.update("UPDATE hr_timesheet SET updated_at = now() WHERE id = ?", id);
        return load(orgId, e, monday, true);
    }

    @Transactional
    public Timesheet submitMyWeek(LocalDate date) {
        UUID orgId = org();
        Emp e = self(orgId);
        LocalDate monday = TimeRules.weekStart(date);
        Sheet s = sheet(orgId, e.id(), monday).orElseThrow(() -> new IllegalArgumentException("Save the week before submitting it"));
        if (!"DRAFT".equals(s.status()) && !"RETURNED".equals(s.status())) {
            throw new IllegalStateException("This week is already " + s.status().toLowerCase(Locale.ROOT));
        }
        jdbc.update("UPDATE hr_timesheet SET status = 'SUBMITTED', submitted_by = ?, submitted_at = now(), updated_at = now() WHERE id = ?",
                user(), s.id());
        return load(orgId, e, monday, true);
    }

    public MyLeave myLeave() {
        UUID orgId = org();
        Emp e = self(orgId);
        return new MyLeave(leave.balanceDetail(e.id(), HrLeaveService.today()),
                leave.types().stream().filter(HrLeaveDtos.LeaveType::active).toList());
    }

    public HrLeaveDtos.Preview previewMyLeave(MyLeaveRequest r) {
        Emp e = self(org());
        return leave.preview(new HrLeaveDtos.LeaveRequestBody(e.id(), r.typeId(), r.startDate(), r.endDate(), r.reason(), false, null));
    }

    @Transactional
    public HrLeaveDtos.LeaveRequest requestLeave(MyLeaveRequest r) {
        Emp e = self(org());
        return leave.create(new HrLeaveDtos.LeaveRequestBody(e.id(), r.typeId(), r.startDate(), r.endDate(), r.reason(), false, null));
    }

    /** The employee withdraws their own request while it waits for a decision. */
    @Transactional
    public HrLeaveDtos.LeaveRequest cancelMyLeave(UUID requestId) {
        UUID orgId = org();
        Emp e = self(orgId);
        Map<String, Object> r = jdbc.queryForList("SELECT employee_id, status FROM hr_leave_request WHERE organization_id = ? AND id = ?",
                orgId, requestId).stream().findFirst().orElseThrow(() -> new ResourceNotFoundException("Leave request not found"));
        if (!e.id().equals(r.get("employee_id"))) throw new ResourceNotFoundException("Leave request not found");
        if (!"PENDING".equals(r.get("status"))) throw new IllegalArgumentException("Only a request waiting for a decision can be withdrawn");
        return leave.cancel(requestId);
    }

    public List<MyPayslip> myPayslips() {
        UUID orgId = org();
        Emp e = self(orgId);
        return jdbc.query("""
                SELECT r.id AS run_id, p.id, r.period, p.gross, p.net_pay, r.validated_at FROM payslip p
                JOIN payroll_calc_run r ON r.id = p.calc_run_id AND r.status = 'VALIDATED' AND r.deleted_at IS NULL
                WHERE p.organization_id = ? AND p.employee_id = ? ORDER BY r.period DESC
                """, (rs, i) -> new MyPayslip(rs.getObject("run_id", UUID.class), rs.getObject("id", UUID.class), rs.getString("period").trim(),
                rs.getBigDecimal("gross"), rs.getBigDecimal("net_pay"), instant(rs.getTimestamp("validated_at"))), orgId, e.id());
    }

    /** Only the employee's own payslip of a confirmed (validated) payroll. */
    public PayslipPdfService.File myPayslipPdf(UUID payslipId) {
        UUID orgId = org();
        Emp e = self(orgId);
        UUID run = jdbc.query("""
                SELECT r.id FROM payslip p JOIN payroll_calc_run r ON r.id = p.calc_run_id AND r.status = 'VALIDATED' AND r.deleted_at IS NULL
                WHERE p.organization_id = ? AND p.id = ? AND p.employee_id = ?
                """, (rs, i) -> rs.getObject(1, UUID.class), orgId, payslipId, e.id())
                .stream().findFirst().orElseThrow(() -> new ResourceNotFoundException("Payslip not found"));
        return pdfs.getObject().payslip(run, payslipId);
    }

    // ── Validation ──

    /** The signed-in manager's team; HR without a team of their own sees no one here (they use HR management). */
    public List<TeamMember> team() {
        UUID orgId = org();
        Emp me = self(orgId);
        Set<UUID> team = team(orgId, me.id());
        return emps(orgId, " ORDER BY e.last_name, e.first_name").stream().filter(x -> team.contains(x.id()))
                .map(x -> new TeamMember(x.id(), x.name(), x.jobTitle(), x.unitName(), x.userId() != null)).toList();
    }

    public TeamWeek teamWeek(LocalDate date) {
        UUID orgId = org();
        Emp me = self(orgId);
        LocalDate monday = TimeRules.weekStart(date);
        Set<UUID> team = team(orgId, me.id());
        List<TeamRow> rows = new ArrayList<>();
        for (Emp e : emps(orgId, " ORDER BY e.last_name, e.first_name")) {
            if (!team.contains(e.id()) || !employedIn(e, monday, monday.plusDays(6))) continue;
            rows.add(row(orgId, e, monday));
        }
        return new TeamWeek(monday, rows);
    }

    private TeamRow row(UUID orgId, Emp e, LocalDate monday) {
        Sheet s = sheet(orgId, e.id(), monday).orElse(null);
        if (s == null) return new TeamRow(e.id(), e.name(), null, "MISSING", BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                BigDecimal.ZERO, e.weeklyHours(), null, BigDecimal.ZERO);
        Collection<TimeRules.Day> days = stored(s.id()).values();
        Set<LocalDate> absent = absent(calendar(orgId, e.id(), monday, Set.of()));
        List<TimeRules.Day> counted = days.stream().filter(d -> !absent.contains(d.date())).toList();
        TimeRules.Overtime o = overtimeOf(counted);
        return new TeamRow(e.id(), e.name(), s.id(), s.status(), hoursOf(counted), o.h25(), o.h50(), o.h100(), e.weeklyHours(),
                s.submittedAt(), notCounted(days, absent));
    }

    /** A team member's week (their manager), or anyone's (HR). */
    public Timesheet timesheet(UUID id) {
        UUID orgId = org();
        Sheet s = sheetById(orgId, id);
        mayRead(orgId, s.employeeId());
        return load(orgId, emp(orgId, s.employeeId()), s.weekStart(), false);
    }

    /** HR reads anyone's week by employee and date. */
    public Timesheet employeeWeek(UUID employeeId, LocalDate date) {
        UUID orgId = org();
        return load(orgId, emp(orgId, employeeId), TimeRules.weekStart(date), false);
    }

    private void mayRead(UUID orgId, UUID employeeId) {
        Authentication a = SecurityContextHolder.getContext().getAuthentication();
        boolean hrRead = a != null && a.getAuthorities().stream().map(GrantedAuthority::getAuthority).anyMatch("HR_READ"::equals);
        if (hrRead) return;
        UUID me = user();
        Emp mine = me == null ? null : emps(orgId, " AND e.user_id = ?", me).stream().findFirst().orElse(null);
        if (mine != null && (mine.id().equals(employeeId) || team(orgId, mine.id()).contains(employeeId))) return;
        throw new AccessDeniedException("Only this employee, their manager or HR can read this week");
    }

    @Transactional
    public Timesheet validate(UUID id) {
        UUID orgId = org();
        Sheet s = sheetById(orgId, id);
        mayDecide(orgId, s.employeeId());
        if (!"SUBMITTED".equals(s.status())) throw new IllegalArgumentException("Only a submitted week can be validated");
        notLocked(orgId, s.weekStart(), "validate this week");
        jdbc.update("UPDATE hr_timesheet SET status = 'VALIDATED', decided_by = ?, decided_at = now(), decision_note = NULL, "
                + "updated_at = now() WHERE id = ?", user(), id);
        return load(orgId, emp(orgId, s.employeeId()), s.weekStart(), false);
    }

    /** Back to the employee with a note: a submitted week, or a validated one whose month HR has not confirmed. */
    @Transactional
    public Timesheet sendBack(UUID id, Decision d) {
        UUID orgId = org();
        Sheet s = sheetById(orgId, id);
        mayDecide(orgId, s.employeeId());
        if (!"SUBMITTED".equals(s.status()) && !"VALIDATED".equals(s.status())) {
            throw new IllegalArgumentException("Only a submitted or validated week can be sent back");
        }
        String note = blank(d == null ? null : d.note());
        if (note == null) throw new IllegalArgumentException("Say what to correct");
        notLocked(orgId, s.weekStart(), "send this week back");
        jdbc.update("UPDATE hr_timesheet SET status = 'RETURNED', decided_by = ?, decided_at = now(), decision_note = ?, updated_at = now() "
                + "WHERE id = ?", user(), note, id);
        return load(orgId, emp(orgId, s.employeeId()), s.weekStart(), false);
    }

    public TeamLeave teamLeave(String period) {
        UUID orgId = org();
        Emp me = self(orgId);
        Set<UUID> team = team(orgId, me.id());
        List<HrLeaveDtos.LeaveRequest> pending = leave.requests("PENDING", null, null, null).stream()
                .filter(r -> team.contains(r.employeeId())).toList();
        HrLeaveDtos.Calendar all = leave.calendar(period);
        HrLeaveDtos.Calendar mine = new HrLeaveDtos.Calendar(all.month(), all.days(),
                all.rows().stream().filter(r -> team.contains(r.employeeId())).toList());
        return new TeamLeave(pending, mine);
    }

    @Transactional
    public HrLeaveDtos.LeaveRequest decideLeave(UUID requestId, boolean approve, HrLeaveDtos.Decision d) {
        UUID orgId = org();
        UUID employeeId = jdbc.query("SELECT employee_id FROM hr_leave_request WHERE organization_id = ? AND id = ?",
                (rs, i) -> rs.getObject(1, UUID.class), orgId, requestId).stream().findFirst()
                .orElseThrow(() -> new ResourceNotFoundException("Leave request not found"));
        mayDecide(orgId, employeeId);
        return approve ? leave.approve(requestId, d) : leave.refuse(requestId, d);
    }

    /** The manager records a team member's absence, approved at once. */
    @Transactional
    public HrLeaveDtos.LeaveRequest recordAbsence(TeamAbsence a) {
        mayDecide(org(), a.employeeId());
        return leave.create(new HrLeaveDtos.LeaveRequestBody(a.employeeId(), a.typeId(), a.startDate(), a.endDate(), a.reason(), true,
                a.overrideReason()));
    }

    // ── HR: the month's time ──

    public TimeMonth month(String period) {
        YearMonth month = PayrollCalcService.period(period);
        UUID orgId = org();
        LocalDate first = month.atDay(1);
        LocalDate last = month.atEndOfMonth();
        List<LocalDate> mondays = new ArrayList<>();
        for (LocalDate m = TimeRules.weekStart(first); !m.isAfter(last); m = m.plusDays(7)) mondays.add(m);
        Map<UUID, Map<LocalDate, String>> statuses = new HashMap<>();
        jdbc.query("SELECT employee_id, week_start, status FROM hr_timesheet WHERE organization_id = ? AND week_start BETWEEN ? AND ?",
                rs -> { statuses.computeIfAbsent(rs.getObject("employee_id", UUID.class), k -> new HashMap<>())
                        .put(rs.getObject("week_start", LocalDate.class), rs.getString("status")); },
                orgId, mondays.get(0), mondays.get(mondays.size() - 1));
        Map<UUID, TimeRules.Overtime> validated = overtime(orgId, first, last, true);
        Map<UUID, TimeRules.Overtime> open = overtime(orgId, first, last, false);
        Map<UUID, TimeRules.Overtime> year = overtime(orgId, LocalDate.of(month.getYear(), 1, 1), last, true);
        BigDecimal limit = parameters.at(orgId, last).optional(PayrollParameters.OVERTIME_ANNUAL_HOURS);
        Map<UUID, UUID> managers = hr.managers(orgId);
        Map<UUID, String> names = new HashMap<>();
        List<Emp> all = emps(orgId, " ORDER BY e.last_name, e.first_name");
        all.forEach(e -> names.put(e.id(), e.name()));
        List<MonthRow> rows = new ArrayList<>();
        for (Emp e : all) {
            if (!employedIn(e, first, last)) continue;
            int v = 0, s = 0, o = 0, m = 0;
            for (LocalDate monday : mondays) {
                if (!employedIn(e, monday, monday.plusDays(6))) continue;
                String st = statuses.getOrDefault(e.id(), Map.of()).get(monday);
                if (st == null) m++;
                else if (st.equals("VALIDATED")) v++;
                else if (st.equals("SUBMITTED")) s++;
                else o++;
            }
            TimeRules.Overtime ot = validated.getOrDefault(e.id(), TimeRules.Overtime.NONE);
            BigDecimal y = year.getOrDefault(e.id(), TimeRules.Overtime.NONE).total();
            UUID mgr = managers.get(e.id());
            rows.add(new MonthRow(e.id(), e.name(), mgr == null ? null : names.get(mgr), v, s, o, m, ot.h25(), ot.h50(), ot.h100(),
                    open.getOrDefault(e.id(), TimeRules.Overtime.NONE).total(), y, limit != null && y.compareTo(limit) > 0));
        }
        Map<String, Object> c = jdbc.queryForList("""
                SELECT m.confirmed_at, u.display_name FROM hr_time_month m LEFT JOIN app_user u ON u.id = m.confirmed_by
                WHERE m.organization_id = ? AND m.period = ?
                """, orgId, month.toString()).stream().findFirst().orElse(null);
        return new TimeMonth(month.toString(), c != null, c == null ? null : (String) c.get("display_name"),
                c == null ? null : ((Timestamp) c.get("confirmed_at")).toInstant(), payrollValidated(orgId, month), limit, rows);
    }

    /** Locks the month's timesheets; refused while a week of the month waits for its manager's decision. */
    @Transactional
    public TimeMonth confirm(String period) {
        YearMonth month = PayrollCalcService.period(period);
        UUID orgId = org();
        if (confirmed(orgId, month)) throw new IllegalArgumentException("The time of " + month + " is already confirmed");
        Integer waiting = jdbc.queryForObject("""
                SELECT count(DISTINCT t.id) FROM hr_timesheet t JOIN hr_timesheet_day d ON d.timesheet_id = t.id
                WHERE t.organization_id = ? AND t.status = 'SUBMITTED' AND d.work_date BETWEEN ? AND ?
                """, Integer.class, orgId, month.atDay(1), month.atEndOfMonth());
        if (waiting != null && waiting > 0) {
            throw new IllegalStateException(waiting + " week(s) of " + month + " wait for their manager's decision: validate or send them back first");
        }
        jdbc.update("INSERT INTO hr_time_month (organization_id, period, confirmed_by) VALUES (?, ?, ?)", orgId, month.toString(), user());
        return month(period);
    }

    @Transactional
    public TimeMonth reopen(String period) {
        YearMonth month = PayrollCalcService.period(period);
        UUID orgId = org();
        if (!confirmed(orgId, month)) throw new IllegalArgumentException("The time of " + month + " is not confirmed");
        if (payrollValidated(orgId, month)) {
            throw new IllegalArgumentException("The payroll of " + month + " is validated: reopen it before reopening its time");
        }
        jdbc.update("DELETE FROM hr_time_month WHERE organization_id = ? AND period = ?", orgId, month.toString());
        return month(period);
    }

    // ── Payroll ──

    /** The validated overtime of a confirmed month, as engine items; nothing while the month's time is not confirmed. */
    public Map<UUID, List<PayrollEngine.Item>> forPayroll(UUID orgId, YearMonth month) {
        if (!confirmed(orgId, month)) return Map.of();
        Map<UUID, List<PayrollEngine.Item>> out = new HashMap<>();
        overtime(orgId, month.atDay(1), month.atEndOfMonth(), true).forEach((emp, o) -> {
            List<PayrollEngine.Item> items = new ArrayList<>();
            if (o.h25().signum() > 0) items.add(new PayrollEngine.Item("OVERTIME_25", OVERTIME_LABEL, o.h25(), null));
            if (o.h50().signum() > 0) items.add(new PayrollEngine.Item("OVERTIME_50", OVERTIME_LABEL, o.h50(), null));
            if (o.h100().signum() > 0) items.add(new PayrollEngine.Item("OVERTIME_100", OVERTIME_LABEL, o.h100(), null));
            if (!items.isEmpty()) out.put(emp, items);
        });
        return out;
    }

    /** Refuses to validate a payroll month whose timesheets hold overtime HR has not confirmed yet. */
    void requireConfirmed(UUID orgId, YearMonth month) {
        if (confirmed(orgId, month)) return;
        BigDecimal hours = jdbc.queryForObject("""
                SELECT coalesce(sum(d.overtime_25 + d.overtime_50 + d.overtime_100), 0) FROM hr_timesheet t
                JOIN hr_timesheet_day d ON d.timesheet_id = t.id WHERE t.organization_id = ? AND d.work_date BETWEEN ? AND ?
                """ + COUNTED, BigDecimal.class, orgId, month.atDay(1), month.atEndOfMonth());
        if (hours != null && hours.signum() > 0) {
            throw new IllegalArgumentException("Confirm the time of " + month + " (HR management, Time) before validating its payroll: "
                    + hours.stripTrailingZeros().toPlainString() + " h of overtime are in its timesheets");
        }
    }

    // ── Accounts ──

    public List<Account> accounts() {
        UUID orgId = org();
        return jdbc.query("""
                SELECT e.id, e.first_name || ' ' || e.last_name AS name, e.email, e.user_id, e.invitation_id,
                       u.display_name AS user_name, u.email AS user_email, i.email AS inv_email, i.status AS inv_status,
                       i.accepted_user_id, coalesce(jr.name, jr.code) AS job_role
                FROM employee e
                LEFT JOIN user_invitation i ON i.id = e.invitation_id
                LEFT JOIN app_user u ON u.id = coalesce(e.user_id, i.accepted_user_id)
                LEFT JOIN access_user au ON au.user_id = u.id
                LEFT JOIN access_job_role jr ON jr.id = au.job_role_id
                WHERE e.organization_id = ? AND e.deleted_at IS NULL ORDER BY e.last_name, e.first_name
                """, (rs, i) -> {
            UUID userId = rs.getObject("user_id", UUID.class);
            if (userId == null) userId = rs.getObject("accepted_user_id", UUID.class);
            String inv = rs.getString("inv_status");
            String status = userId != null ? "ACTIVE" : "PENDING".equals(inv) ? "INVITED" : "NONE";
            return new Account(rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("email"), status, userId,
                    rs.getString("user_name"), rs.getString("user_email"), rs.getObject("invitation_id", UUID.class),
                    "PENDING".equals(inv) ? rs.getString("inv_email") : null, rs.getString("job_role"));
        }, orgId);
    }

    private Account account(UUID employeeId) {
        return accounts().stream().filter(a -> a.employeeId().equals(employeeId)).findFirst()
                .orElseThrow(() -> new ResourceNotFoundException("Employee not found"));
    }

    /**
     * Sends Bento's invitation email for the employee. They join with the Viewer role and, at their first sign-in, are
     * linked to this record with the Employee job role (Pointage only); an admin can give them more in Access management.
     * Not one transaction: the invitation service saves (and commits) the invitation first, so the employee row can then
     * point at it; inside a single transaction the JPA insert would not be flushed yet when this update checks the key.
     */
    public Account invite(UUID employeeId, InviteRequest r) {
        UUID orgId = org();
        Emp e = emp(orgId, employeeId);
        if (e.userId() != null) throw new IllegalStateException("This employee already signs in with a Bento account");
        String email = blank(r == null ? null : r.email());
        if (email == null) email = jdbc.queryForObject("SELECT email FROM employee WHERE id = ?", String.class, employeeId);
        if (blank(email) == null) throw new IllegalArgumentException("Give the employee's email address");
        String lang = r == null || r.language() == null ? "fr" : r.language();
        InvitationResponse inv = invitations.inviteEmployee(new CreateInvitationRequest(email.trim(), "VIEWER", null, e.name(), e.jobTitle(), lang));
        jdbc.update("UPDATE employee SET invitation_id = ?, updated_at = now() WHERE id = ?", inv.getId(), employeeId);
        return account(employeeId);
    }

    /**
     * Links (or, userId null, unlinks) an existing Bento user to the employee. Their access does not change, but the
     * linked user reads that employee's payslips. So no one links their own user unless they may read every payslip
     * already (PAYROLL_READ): an owner can set up their own record, an HR officer asks someone else.
     */
    @Transactional
    public Account link(UUID employeeId, LinkRequest r) {
        UUID orgId = org();
        emp(orgId, employeeId);
        UUID userId = r == null ? null : r.userId();
        if (userId != null) {
            if (userId.equals(user()) && !has("PAYROLL_READ")) {
                throw new AccessDeniedException("You can't link your own user to an employee: ask an administrator to do it");
            }
            Integer n = jdbc.queryForObject("SELECT count(*) FROM app_user WHERE organization_id = ? AND id = ? AND deleted_at IS NULL",
                    Integer.class, orgId, userId);
            if (n == null || n == 0) throw new IllegalArgumentException("This user is not in the organization");
        }
        try {
            if (userId == null) jdbc.update("UPDATE employee SET user_id = NULL, invitation_id = NULL, updated_at = now() WHERE id = ?", employeeId);
            else jdbc.update("UPDATE employee SET user_id = ?, updated_at = now() WHERE id = ?", userId, employeeId);
        } catch (DuplicateKeyException ex) {
            throw new IllegalStateException("This user is already linked to another employee");
        }
        return account(employeeId);
    }

    // ── Helpers ──

    /**
     * A timesheet day counts only when no approved leave and no active sick leave covers it: hours typed on a leave day
     * stay on the timesheet but are not worked time (no total, no overtime, nothing paid). Used with t and d aliases.
     */
    static final String COUNTED = """
              AND NOT EXISTS (SELECT 1 FROM hr_leave_request r WHERE r.employee_id = t.employee_id AND r.status = 'APPROVED'
                              AND d.work_date BETWEEN r.start_date AND r.end_date)
              AND NOT EXISTS (SELECT 1 FROM hr_sick_leave sl WHERE sl.employee_id = t.employee_id AND sl.status = 'ACTIVE'
                              AND d.work_date BETWEEN sl.start_date AND sl.end_date)
            """;

    /** The days of the week an approved leave or an active sick leave covers. */
    private static Set<LocalDate> absent(List<DayInfo> calendar) {
        Set<LocalDate> out = new HashSet<>();
        calendar.forEach(c -> { if (c.leave() != null || c.sick()) out.add(c.date()); });
        return out;
    }

    private static BigDecimal hoursOf(Collection<TimeRules.Day> days) {
        return days.stream().map(d -> TimeRules.nz(d.hours())).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private static TimeRules.Overtime overtimeOf(Collection<TimeRules.Day> days) {
        return days.stream().reduce(TimeRules.Overtime.NONE, TimeRules.Overtime::plus, TimeRules.Overtime::plus);
    }

    /** The hours (normal and overtime) typed on leave days: kept, not counted. */
    private static BigDecimal notCounted(Collection<TimeRules.Day> days, Set<LocalDate> absent) {
        List<TimeRules.Day> off = days.stream().filter(d -> absent.contains(d.date())).toList();
        return hoursOf(off).add(overtimeOf(off).total());
    }

    private Timesheet load(UUID orgId, Emp e, LocalDate monday, boolean own) {
        Sheet s = sheet(orgId, e.id(), monday).orElse(null);
        Map<LocalDate, TimeRules.Day> stored = s == null ? Map.of() : stored(s.id());
        List<DayEntry> days = stored.values().stream().sorted(Comparator.comparing(TimeRules.Day::date))
                .map(d -> new DayEntry(d.date(), d.hours(), d.ot25(), d.ot50(), d.ot100(), d.reason(), d.note())).toList();
        Set<LocalDate> locked = locked(orgId, monday);
        List<DayInfo> calendar = calendar(orgId, e.id(), monday, locked);
        Set<LocalDate> absent = absent(calendar);
        List<TimeRules.Day> counted = stored.values().stream().filter(d -> !absent.contains(d.date())).toList();
        TimeRules.Overtime o = overtimeOf(counted);
        BigDecimal hours = hoursOf(counted);
        boolean open = s == null || "DRAFT".equals(s.status()) || "RETURNED".equals(s.status());
        boolean editable = own && open && locked.size() < 7;
        return new Timesheet(s == null ? null : s.id(), e.id(), e.name(), monday, s == null ? "DRAFT" : s.status(), days, calendar, hours,
                o.h25(), o.h50(), o.h100(), e.weeklyHours(), s == null ? null : s.submittedAt(), s == null ? null : s.decidedByName(),
                s == null ? null : s.decidedAt(), s == null ? null : s.decisionNote(), editable, notCounted(stored.values(), absent));
    }

    private List<DayInfo> calendar(UUID orgId, UUID employeeId, LocalDate monday, Set<LocalDate> locked) {
        HrLeaveDtos.Settings settings = leave.settings();
        Set<DayOfWeek> working = LeaveRules.workingDays(String.join(",", settings.workingDays()));
        Map<LocalDate, String> holidays = new HashMap<>();
        settings.holidays().forEach(h -> holidays.put(h.day(), h.name()));
        LocalDate sunday = monday.plusDays(6);
        Map<LocalDate, String> leaves = new HashMap<>();
        jdbc.query("""
                SELECT r.start_date, r.end_date, t.name FROM hr_leave_request r JOIN hr_leave_type t ON t.id = r.type_id
                WHERE r.organization_id = ? AND r.employee_id = ? AND r.status = 'APPROVED' AND r.start_date <= ? AND r.end_date >= ?
                """, rs -> {
            for (LocalDate d = rs.getObject("start_date", LocalDate.class); !d.isAfter(rs.getObject("end_date", LocalDate.class)); d = d.plusDays(1)) {
                leaves.put(d, rs.getString("name"));
            }
        }, orgId, employeeId, sunday, monday);
        Set<LocalDate> sick = new HashSet<>();
        jdbc.query("""
                SELECT start_date, end_date FROM hr_sick_leave WHERE organization_id = ? AND employee_id = ? AND status = 'ACTIVE'
                    AND start_date <= ? AND end_date >= ?
                """, rs -> {
            for (LocalDate d = rs.getObject("start_date", LocalDate.class); !d.isAfter(rs.getObject("end_date", LocalDate.class)); d = d.plusDays(1)) {
                sick.add(d);
            }
        }, orgId, employeeId, sunday, monday);
        List<DayInfo> out = new ArrayList<>();
        for (LocalDate d : TimeRules.week(monday)) {
            out.add(new DayInfo(d, working.contains(d.getDayOfWeek()), holidays.get(d), leaves.get(d), sick.contains(d), locked.contains(d)));
        }
        return out;
    }

    private List<TimeRules.Day> days(LocalDate monday, List<DayEntry> in, Emp e) {
        Set<LocalDate> seen = new HashSet<>();
        List<TimeRules.Day> out = new ArrayList<>();
        for (DayEntry x : in) {
            TimeRules.Day d = new TimeRules.Day(x.date(), x.hours(), x.overtime25(), x.overtime50(), x.overtime100(), x.overtimeReason(),
                    x.note());
            TimeRules.check(monday, d);
            if (!seen.add(d.date())) throw new IllegalArgumentException("The day " + d.date() + " is given twice");
            if (!d.empty() && (d.date().isBefore(e.hire()) || (e.exit() != null && d.date().isAfter(e.exit())))) {
                throw new IllegalArgumentException("The employee was not employed on " + d.date());
            }
            out.add(d);
        }
        return out;
    }

    private static boolean same(TimeRules.Day a, TimeRules.Day b) {
        boolean aEmpty = a == null || a.empty();
        boolean bEmpty = b == null || b.empty();
        if (aEmpty || bEmpty) return aEmpty == bEmpty;
        return TimeRules.nz(a.hours()).compareTo(TimeRules.nz(b.hours())) == 0 && TimeRules.nz(a.ot25()).compareTo(TimeRules.nz(b.ot25())) == 0
                && TimeRules.nz(a.ot50()).compareTo(TimeRules.nz(b.ot50())) == 0 && TimeRules.nz(a.ot100()).compareTo(TimeRules.nz(b.ot100())) == 0;
    }

    private Map<LocalDate, TimeRules.Day> stored(UUID timesheetId) {
        Map<LocalDate, TimeRules.Day> out = new TreeMap<>();
        jdbc.query("SELECT * FROM hr_timesheet_day WHERE timesheet_id = ? ORDER BY work_date", rs -> {
            LocalDate d = rs.getObject("work_date", LocalDate.class);
            out.put(d, new TimeRules.Day(d, rs.getBigDecimal("hours"), rs.getBigDecimal("overtime_25"), rs.getBigDecimal("overtime_50"),
                    rs.getBigDecimal("overtime_100"), rs.getString("overtime_reason"), rs.getString("note")));
        }, timesheetId);
        return out;
    }

    private static final String SHEET = """
            SELECT t.*, u.display_name AS decided_by_name FROM hr_timesheet t LEFT JOIN app_user u ON u.id = t.decided_by
            WHERE t.organization_id = ?
            """;

    private Sheet toSheet(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Sheet(rs.getObject("id", UUID.class), rs.getObject("employee_id", UUID.class), rs.getObject("week_start", LocalDate.class),
                rs.getString("status"), instant(rs.getTimestamp("submitted_at")), rs.getString("decided_by_name"),
                instant(rs.getTimestamp("decided_at")), rs.getString("decision_note"));
    }

    private Optional<Sheet> sheet(UUID orgId, UUID employeeId, LocalDate monday) {
        return jdbc.query(SHEET + " AND t.employee_id = ? AND t.week_start = ?", (rs, i) -> toSheet(rs), orgId, employeeId, monday)
                .stream().findFirst();
    }

    private Sheet sheetById(UUID orgId, UUID id) {
        return jdbc.query(SHEET + " AND t.id = ?", (rs, i) -> toSheet(rs), orgId, id).stream().findFirst()
                .orElseThrow(() -> new ResourceNotFoundException("Timesheet not found"));
    }

    /** The validated (or, validated false, the not yet validated) overtime of each employee between two days. */
    private Map<UUID, TimeRules.Overtime> overtime(UUID orgId, LocalDate from, LocalDate to, boolean validated) {
        Map<UUID, TimeRules.Overtime> out = new HashMap<>();
        jdbc.query("SELECT t.employee_id, d.* FROM hr_timesheet t JOIN hr_timesheet_day d ON d.timesheet_id = t.id "
                + "WHERE t.organization_id = ? AND d.work_date BETWEEN ? AND ? AND (t.status = 'VALIDATED') = ?" + COUNTED, rs -> {
            TimeRules.Day d = new TimeRules.Day(rs.getObject("work_date", LocalDate.class), rs.getBigDecimal("hours"),
                    rs.getBigDecimal("overtime_25"), rs.getBigDecimal("overtime_50"), rs.getBigDecimal("overtime_100"), null, null);
            out.merge(rs.getObject("employee_id", UUID.class), TimeRules.Overtime.NONE.plus(d), TimeRules.Overtime::plus);
        }, orgId, from, to, validated);
        return out;
    }

    /** The days of the week in a month whose time is confirmed or whose payroll is validated. */
    private Set<LocalDate> locked(UUID orgId, LocalDate monday) {
        Set<LocalDate> out = new HashSet<>();
        for (YearMonth m : TimeRules.months(monday)) {
            if (!confirmed(orgId, m) && !payrollValidated(orgId, m)) continue;
            for (LocalDate d : TimeRules.week(monday)) if (YearMonth.from(d).equals(m)) out.add(d);
        }
        return out;
    }

    private void notLocked(UUID orgId, LocalDate monday, String what) {
        for (YearMonth m : TimeRules.months(monday)) {
            if (confirmed(orgId, m)) throw new IllegalArgumentException("The time of " + m + " is confirmed: HR reopens it to " + what);
        }
        leave.lock(orgId, monday, monday.plusDays(6), what);
    }

    private boolean confirmed(UUID orgId, YearMonth m) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM hr_time_month WHERE organization_id = ? AND period = ?", Integer.class,
                orgId, m.toString());
        return n != null && n > 0;
    }

    private boolean payrollValidated(UUID orgId, YearMonth m) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM payroll_calc_run WHERE organization_id = ? AND period = ? "
                + "AND status = 'VALIDATED' AND deleted_at IS NULL", Integer.class, orgId, m.toString());
        return n != null && n > 0;
    }

    private static boolean employedIn(Emp e, LocalDate from, LocalDate to) {
        return !e.hire().isAfter(to) && (e.exit() == null || !e.exit().isBefore(from));
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    private static String blank(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
