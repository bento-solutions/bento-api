package com.bento.crm.payroll;

import com.bento.crm.common.context.TenantContext;
import com.bento.crm.common.exception.ResourceNotFoundException;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.Period;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Each employee's relatives, marriages and custody decisions. Once a spouse or child is recorded, the employee's number of
 * dependants and marital status come from here (see {@link FamilyRules}); the typed values stay in the employee table and
 * apply again if the records are removed.
 */
@Service
@RequiredArgsConstructor
public class FamilyService {

    private static final List<String> ALLOWANCE_FIGURES = List.of(PayrollParameters.FAMILY_ALLOWANCE_PER_CHILD_MONTH,
            PayrollParameters.FAMILY_ALLOWANCE_CHILD_MAX_AGE, PayrollParameters.FAMILY_ALLOWANCE_DISABLED_FOR_LIFE);

    private final JdbcTemplate jdbc;
    private final PayrollParameterService parameters;

    private static UUID org() {
        return TenantContext.getCurrentOrganizationId();
    }

    // ── What the payroll and the employee record take ──

    /** The employees (or one) whose family records replace the typed values for that month; the others are left out. */
    Map<UUID, FamilyRules.Situation> situations(UUID orgId, UUID employeeId, YearMonth month, LocalDate maritalOn) {
        Map<UUID, List<FamilyDtos.Record>> families = records(orgId, employeeId);
        if (families.isEmpty()) return Map.of();
        Integer limit = childMaxAge(orgId, month);
        Map<UUID, FamilyRules.Situation> out = new HashMap<>();
        families.forEach((id, family) -> out.put(id, FamilyRules.situation(family, month, maritalOn, limit)));
        return out;
    }

    /** This month's, with today's marital status: what the employee record shows. */
    Map<UUID, FamilyRules.Situation> current(UUID orgId, UUID employeeId) {
        LocalDate today = HrLeaveService.today();
        return situations(orgId, employeeId, YearMonth.from(today), today);
    }

    private Integer childMaxAge(UUID orgId, YearMonth month) {
        BigDecimal v = parameters.at(orgId, month.atEndOfMonth()).optional(PayrollParameters.FAMILY_DEDUCTION_CHILD_MAX_AGE);
        return v == null ? null : v.intValue();
    }

    // ── The family tab ──

    public FamilyDtos.Family family(UUID employeeId) {
        UUID orgId = org();
        Map<String, Object> typed = employee(orgId, employeeId);
        List<FamilyDtos.Record> family = records(orgId, employeeId).getOrDefault(employeeId, List.of());
        LocalDate today = HrLeaveService.today();
        return family(employeeId, typed, family, today, childMaxAge(orgId, YearMonth.from(today)), figures(orgId, family, today));
    }

    /** The same for every employee of the organization who has relatives recorded (the Excel export). */
    Map<UUID, FamilyDtos.Family> families(UUID orgId) {
        Map<UUID, List<FamilyDtos.Record>> records = records(orgId, null);
        if (records.isEmpty()) return Map.of();
        LocalDate today = HrLeaveService.today();
        Integer limit = childMaxAge(orgId, YearMonth.from(today));
        Map<YearMonth, FamilyRules.Figures> figures = figures(orgId, records.values().stream().flatMap(List::stream).toList(), today);
        Map<UUID, FamilyDtos.Family> out = new HashMap<>();
        for (Map<String, Object> typed : jdbc.queryForList(
                "SELECT id, dependents, marital_status FROM employee WHERE organization_id = ? AND deleted_at IS NULL", orgId)) {
            UUID id = (UUID) typed.get("id");
            if (records.containsKey(id)) out.put(id, family(id, typed, records.get(id), today, limit, figures));
        }
        return out;
    }

    private static FamilyDtos.Family family(UUID employeeId, Map<String, Object> typed, List<FamilyDtos.Record> family, LocalDate today,
                                            Integer limit, Map<YearMonth, FamilyRules.Figures> figures) {
        YearMonth month = YearMonth.from(today);
        FamilyRules.Situation s = FamilyRules.situation(family, month, today, limit);
        List<FamilyDtos.Relative> relatives = new ArrayList<>();
        for (FamilyDtos.Record r : family) {
            FamilyDtos.Record parent = FamilyRules.find(family, r.otherParentId());
            relatives.add(new FamilyDtos.Relative(r.id(), r.relationship(), r.name(), r.cin(), r.birthDate(),
                    r.birthDate() == null ? null : Period.between(r.birthDate(), today).getYears(), r.note(), r.atCharge(), r.marriages(),
                    r.workStatus(), r.socialCover(), r.spouse() && FamilyRules.marriedOn(r, today), FamilyRules.insurance(r, today),
                    r.otherParentId(), parent == null ? null : parent.name(), r.disabled(), r.disabilityApprovedOn(), r.custodyHolder(),
                    r.custodyDecidedOn(), r.custodyFinal(), FamilyRules.tax(r, month, limit),
                    r.child() ? FamilyRules.allowance(r, parent, today, figures) : null));
        }
        int typedDependents = ((Number) typed.get("dependents")).intValue();
        String typedMarital = (String) typed.get("marital_status");
        boolean children = family.stream().anyMatch(FamilyDtos.Record::child);
        return new FamilyDtos.Family(employeeId, month.toString(), s.maritalStatus() == null ? typedMarital : s.maritalStatus(),
                s.maritalStatus() != null, typedMarital, s.dependents() == null ? typedDependents : s.dependents(), s.dependents() != null,
                typedDependents, FamilyRules.counted(family, month, limit), (int) family.stream().filter(FamilyDtos.Record::child).count(),
                (int) family.stream().filter(r -> r.child() && FamilyRules.tax(r, month, limit).counted()).count(), relatives,
                children ? missing(figures.get(month), family) : List.of());
    }

    /** The figures without a value this month; the disabled rule only when a child needs it. */
    private static List<String> missing(FamilyRules.Figures f, List<FamilyDtos.Record> family) {
        List<String> out = new ArrayList<>();
        if (f == null || f.perChild() == null) out.add(PayrollParameters.FAMILY_ALLOWANCE_PER_CHILD_MONTH);
        if (f == null || f.allowanceAge() == null) out.add(PayrollParameters.FAMILY_ALLOWANCE_CHILD_MAX_AGE);
        if ((f == null || f.disabledForLife() == null) && family.stream().anyMatch(FamilyDtos.Record::disabledApproved)) {
            out.add(PayrollParameters.FAMILY_ALLOWANCE_DISABLED_FOR_LIFE);
        }
        return out;
    }

    /** The allowance figures of each month from the earliest divorce to this one, the organization's own before Bento's. */
    private Map<YearMonth, FamilyRules.Figures> figures(UUID orgId, List<FamilyDtos.Record> family, LocalDate today) {
        if (family.stream().noneMatch(FamilyDtos.Record::child)) return Map.of();
        LocalDate from = family.stream().filter(FamilyDtos.Record::spouse).map(r -> FamilyRules.divorcedOn(r, today))
                .filter(java.util.Objects::nonNull).min(Comparator.naturalOrder()).orElse(today);
        Map<YearMonth, Map<String, BigDecimal>> values = new HashMap<>();
        jdbc.query("""
                SELECT m.month::date AS month, c.code, coalesce(
                    (SELECT o.value FROM payroll_parameter_override o WHERE o.organization_id = ? AND o.code = c.code
                        AND o.effective_from <= m.month_end ORDER BY o.effective_from DESC, o.created_at DESC LIMIT 1),
                    (SELECT p.value FROM payroll_parameter p WHERE p.code = c.code AND p.effective_from <= m.month_end
                        AND (p.effective_to IS NULL OR p.effective_to >= m.month_end) ORDER BY p.effective_from DESC LIMIT 1)) AS value
                FROM (SELECT g AS month, (g + INTERVAL '1 month' - INTERVAL '1 day')::date AS month_end
                      FROM generate_series(?::timestamp, ?::timestamp, INTERVAL '1 month') g) m
                CROSS JOIN unnest(string_to_array(?, ',')) AS c(code)
                """, rs -> {
            values.computeIfAbsent(YearMonth.from(rs.getObject("month", LocalDate.class)), k -> new HashMap<>())
                    .put(rs.getString("code"), rs.getBigDecimal("value"));
        }, orgId, YearMonth.from(from).atDay(1).toString(), YearMonth.from(today).atDay(1).toString(), String.join(",", ALLOWANCE_FIGURES));
        Map<YearMonth, FamilyRules.Figures> out = new HashMap<>();
        values.forEach((m, v) -> {
            BigDecimal age = v.get(PayrollParameters.FAMILY_ALLOWANCE_CHILD_MAX_AGE);
            BigDecimal life = v.get(PayrollParameters.FAMILY_ALLOWANCE_DISABLED_FOR_LIFE);
            BigDecimal amount = v.get(PayrollParameters.FAMILY_ALLOWANCE_PER_CHILD_MONTH);
            out.put(m, new FamilyRules.Figures(age == null ? null : age.intValue(), life == null ? null : life.signum() > 0,
                    amount == null ? null : amount.setScale(2, java.math.RoundingMode.HALF_UP)));
        });
        return out;
    }

    // ── Changes ──

    @Transactional
    public FamilyDtos.Family save(UUID employeeId, UUID id, FamilyDtos.RelativeRequest r) {
        UUID orgId = org();
        employee(orgId, employeeId);
        List<FamilyDtos.Record> family = records(orgId, employeeId).getOrDefault(employeeId, List.of());
        if (id != null && FamilyRules.find(family, id) == null) throw new ResourceNotFoundException("Relative not found");
        LocalDate today = HrLeaveService.today();
        String relationship = oneOf(r.relationship(), FamilyDtos.RELATIONSHIPS, "relationship");
        if (relationship == null) throw new IllegalArgumentException("Choose the relationship");
        String name = blank(r.name());
        if (name == null) throw new IllegalArgumentException("Give the relative's name");
        boolean spouse = "SPOUSE".equals(relationship);
        boolean child = "CHILD".equals(relationship) || "ADOPTED_CHILD".equals(relationship);
        if (child && r.birthDate() == null) throw new IllegalArgumentException("Give the child's birth date");
        notFuture(r.birthDate(), "birth date", today);
        if (!spouse && id != null) refuseIfParent(orgId, id, "Children are linked to this person: they must stay a spouse");
        List<FamilyDtos.Marriage> marriages = spouse ? marriages(r.marriages(), today) : List.of();
        if (child && r.otherParentId() != null) {
            FamilyDtos.Record parent = FamilyRules.find(family, r.otherParentId());
            if (parent == null || !parent.spouse()) throw new IllegalArgumentException("The other parent is a spouse or former spouse of this employee");
        }
        boolean disabled = child && Boolean.TRUE.equals(r.disabled());
        LocalDate approved = disabled ? r.disabilityApprovedOn() : null;
        notFuture(approved, "date of the CNSS approval", today);
        String custody = child ? oneOf(r.custodyHolder(), FamilyDtos.CUSTODY_HOLDERS, "custody holder") : null;
        LocalDate decided = custody == null ? null : r.custodyDecidedOn();
        if (custody != null && decided == null) throw new IllegalArgumentException("Give the date of the custody decision");
        notFuture(decided, "date of the custody decision", today);
        boolean atCharge = (spouse || child) && !Boolean.FALSE.equals(r.atCharge());
        String cin = blank(r.cin()) == null ? null : blank(r.cin()).toUpperCase(Locale.ROOT);
        UUID user = PayrollParameterService.currentUser();
        Object[] values = {relationship, name, cin, r.birthDate(), blank(r.note()), atCharge,
                spouse ? oneOf(r.workStatus(), FamilyDtos.WORK_STATUSES, "work status") : null, spouse ? r.socialCover() : null,
                child ? r.otherParentId() : null, disabled, approved, custody, decided,
                custody != null && Boolean.TRUE.equals(r.custodyFinal()), user, orgId, employeeId};
        if (id == null) {
            id = jdbc.queryForObject("""
                    INSERT INTO hr_relative (relationship, name, cin, birth_date, note, at_charge, work_status, social_cover, other_parent_id,
                        disabled, disability_approved_on, custody_holder, custody_decided_on, custody_final, updated_by, organization_id,
                        employee_id, created_by) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id
                    """, UUID.class, append(values, user));
        } else {
            jdbc.update("""
                    UPDATE hr_relative SET relationship = ?, name = ?, cin = ?, birth_date = ?, note = ?, at_charge = ?, work_status = ?,
                        social_cover = ?, other_parent_id = ?, disabled = ?, disability_approved_on = ?, custody_holder = ?,
                        custody_decided_on = ?, custody_final = ?, updated_by = ?, updated_at = now()
                    WHERE organization_id = ? AND employee_id = ? AND id = ? AND deleted_at IS NULL
                    """, append(values, id));
            jdbc.update("DELETE FROM hr_marriage WHERE organization_id = ? AND relative_id = ?", orgId, id);
        }
        for (FamilyDtos.Marriage m : marriages) {
            jdbc.update("INSERT INTO hr_marriage (organization_id, relative_id, started_on, ended_on, end_reason) VALUES (?, ?, ?, ?, ?)",
                    orgId, id, m.startedOn(), m.endedOn(), m.endReason());
        }
        return family(employeeId);
    }

    @Transactional
    public FamilyDtos.Family delete(UUID employeeId, UUID id) {
        UUID orgId = org();
        refuseIfParent(orgId, id, "Children are linked to this person: change their other parent first");
        int n = jdbc.update("UPDATE hr_relative SET deleted_at = now(), updated_by = ? WHERE organization_id = ? AND employee_id = ? AND id = ? "
                + "AND deleted_at IS NULL", PayrollParameterService.currentUser(), orgId, employeeId, id);
        if (n == 0) throw new ResourceNotFoundException("Relative not found");
        return family(employeeId);
    }

    /** In date order, one after the other: the same couple cannot be married twice at once. */
    private static List<FamilyDtos.Marriage> marriages(List<FamilyDtos.Marriage> in, LocalDate today) {
        if (in == null || in.isEmpty()) throw new IllegalArgumentException("Give the marriage date");
        List<FamilyDtos.Marriage> out = new ArrayList<>();
        for (FamilyDtos.Marriage m : in) {
            if (m == null || m.startedOn() == null) throw new IllegalArgumentException("Give the marriage date");
            String reason = oneOf(m.endReason(), FamilyDtos.END_REASONS, "reason the marriage ended");
            if ((m.endedOn() == null) != (reason == null)) throw new IllegalArgumentException("A marriage that ended needs its end date and the reason");
            if (m.endedOn() != null && m.endedOn().isBefore(m.startedOn())) throw new IllegalArgumentException("A marriage cannot end before it began");
            notFuture(m.startedOn(), "marriage date", today);
            notFuture(m.endedOn(), "end of the marriage", today);
            out.add(new FamilyDtos.Marriage(m.startedOn(), m.endedOn(), reason));
        }
        out.sort(Comparator.comparing(FamilyDtos.Marriage::startedOn));
        for (int i = 1; i < out.size(); i++) {
            FamilyDtos.Marriage before = out.get(i - 1);
            if (before.endedOn() == null || before.endedOn().isAfter(out.get(i).startedOn())) {
                throw new IllegalArgumentException("Two marriages with the same person cannot overlap");
            }
            if ("DEATH".equals(before.endReason())) throw new IllegalArgumentException("A marriage cannot follow the spouse's death");
        }
        return out;
    }

    private void refuseIfParent(UUID orgId, UUID id, String message) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM hr_relative WHERE organization_id = ? AND other_parent_id = ? AND deleted_at IS NULL",
                Integer.class, orgId, id);
        if (n != null && n > 0) throw new IllegalArgumentException(message);
    }

    // ── Reading ──

    private Map<String, Object> employee(UUID orgId, UUID id) {
        List<Map<String, Object>> found = jdbc.queryForList("SELECT dependents, marital_status FROM employee WHERE organization_id = ? AND id = ? "
                + "AND deleted_at IS NULL", orgId, id);
        if (found.isEmpty()) throw new ResourceNotFoundException("Employee not found");
        return found.get(0);
    }

    /** Spouses first, then children by age, then the others. */
    private Map<UUID, List<FamilyDtos.Record>> records(UUID orgId, UUID employeeId) {
        Map<UUID, List<FamilyDtos.Marriage>> marriages = new HashMap<>();
        Map<UUID, List<FamilyDtos.Record>> out = new HashMap<>();
        String one = employeeId == null ? "" : " AND r.employee_id = ?";
        Object[] args = employeeId == null ? new Object[]{orgId} : new Object[]{orgId, employeeId};
        jdbc.query("SELECT m.* FROM hr_marriage m JOIN hr_relative r ON r.id = m.relative_id WHERE r.organization_id = ? AND r.deleted_at IS NULL"
                + one + " ORDER BY m.started_on", rs -> {
            marriages.computeIfAbsent(rs.getObject("relative_id", UUID.class), k -> new ArrayList<>()).add(new FamilyDtos.Marriage(
                    rs.getObject("started_on", LocalDate.class), rs.getObject("ended_on", LocalDate.class), rs.getString("end_reason")));
        }, args);
        jdbc.query("SELECT r.* FROM hr_relative r WHERE r.organization_id = ? AND r.deleted_at IS NULL" + one
                + " ORDER BY CASE r.relationship WHEN 'SPOUSE' THEN 0 WHEN 'OTHER' THEN 2 ELSE 1 END, r.birth_date, r.created_at", rs -> {
            UUID id = rs.getObject("id", UUID.class);
            out.computeIfAbsent(rs.getObject("employee_id", UUID.class), k -> new ArrayList<>()).add(new FamilyDtos.Record(id,
                    rs.getString("relationship"), rs.getString("name"), rs.getString("cin"), rs.getObject("birth_date", LocalDate.class),
                    rs.getString("note"), rs.getBoolean("at_charge"), marriages.getOrDefault(id, List.of()), rs.getString("work_status"),
                    (Boolean) rs.getObject("social_cover"), rs.getObject("other_parent_id", UUID.class), rs.getBoolean("disabled"),
                    rs.getObject("disability_approved_on", LocalDate.class), rs.getString("custody_holder"),
                    rs.getObject("custody_decided_on", LocalDate.class), rs.getBoolean("custody_final")));
        }, args);
        return out;
    }

    // ── Helpers ──

    private static void notFuture(LocalDate day, String what, LocalDate today) {
        if (day != null && day.isAfter(today)) throw new IllegalArgumentException("The " + what + " cannot be in the future");
    }

    private static String oneOf(String v, Set<String> allowed, String what) {
        String s = blank(v);
        if (s == null) return null;
        s = s.toUpperCase(Locale.ROOT);
        if (!allowed.contains(s)) throw new IllegalArgumentException("Unknown " + what + ": " + s);
        return s;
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
