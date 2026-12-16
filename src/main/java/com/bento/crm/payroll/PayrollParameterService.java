package com.bento.crm.payroll;

import com.bento.crm.common.context.TenantContext;
import com.bento.crm.common.exception.ResourceNotFoundException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The payroll parameters and scales in force on a date: Bento's legal defaults (payroll_parameter, payroll_scale), then
 * the organization's own values from their date (payroll_parameter_override, payroll_scale_override). Each change of
 * the organization is a new row keeping who made it, when, the old and new value and the date it applies from, so the
 * rows are also the audit. A month keeps a copy of what it used (payroll_calc_run.parameters_snapshot).
 */
@Service
@RequiredArgsConstructor
public class PayrollParameterService {

    public static final String ORGANIZATION = "ORGANIZATION";
    private static final Set<String> SCALES = Set.of(PayrollParameters.IR_SCALE, PayrollParameters.SENIORITY_SCALE,
            PayrollParameters.OVERTIME_SCALE);
    private static final TypeReference<List<PayrollDtos.StepDto>> STEPS = new TypeReference<>() {};

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    private static final String IN_FORCE = "effective_from <= ? AND (effective_to IS NULL OR effective_to >= ?)";

    /** Bento's legal defaults only (no organization), as the tests and the simulation without an organization use. */
    public PayrollParameters at(LocalDate date) {
        return at(null, date);
    }

    /** The parameters in force on the date for the organization (a calculation uses the period's last day). */
    public PayrollParameters at(UUID orgId, LocalDate date) {
        Map<String, BigDecimal> values = new HashMap<>();
        jdbc.query("""
                SELECT DISTINCT ON (code) code, value FROM payroll_parameter WHERE %s ORDER BY code, effective_from DESC
                """.formatted(IN_FORCE), rs -> {
            values.put(rs.getString("code"), rs.getBigDecimal("value"));
        }, date, date);
        Map<String, List<PayrollParameters.Step>> scales = new LinkedHashMap<>();
        Map<String, LocalDate> latest = new HashMap<>();
        jdbc.query("""
                SELECT scale, effective_from, lower_bound, upper_bound, rate FROM payroll_scale WHERE %s
                ORDER BY scale, effective_from DESC, position
                """.formatted(IN_FORCE), rs -> {
            String scale = rs.getString("scale");
            LocalDate from = rs.getObject("effective_from", LocalDate.class);
            // Only the latest version of each scale in force.
            if (latest.putIfAbsent(scale, from) != null && !latest.get(scale).equals(from)) return;
            scales.computeIfAbsent(scale, k -> new ArrayList<>()).add(new PayrollParameters.Step(rs.getBigDecimal("lower_bound"),
                    rs.getBigDecimal("upper_bound"), rs.getBigDecimal("rate")));
        }, date, date);
        if (orgId != null) {
            for (ParamOverride o : paramOverrides(orgId, date).values()) {
                if (o.value != null) values.put(o.code, o.value);
            }
            for (ScaleOverride o : scaleOverrides(orgId, date).values()) {
                if (o.rows != null) {
                    scales.put(o.scale, o.rows.stream().map(r -> new PayrollParameters.Step(r.lowerBound(), r.upperBound(), r.rate()))
                            .toList());
                }
            }
        }
        return new PayrollParameters(date, values, scales);
    }

    /** GET /payroll-parameters: every parameter and scale row in force, with its source, status and the organization's changes. */
    public PayrollDtos.ParameterSheet sheet(LocalDate date) {
        UUID orgId = TenantContext.getCurrentOrganizationId();
        Map<String, ParamOverride> po = orgId == null ? Map.of() : paramOverrides(orgId, date);
        Map<String, ScaleOverride> so = orgId == null ? Map.of() : scaleOverrides(orgId, date);
        List<PayrollDtos.Parameter> params = jdbc.query("""
                SELECT DISTINCT ON (code) code, value, unit, effective_from, effective_to, source_ref, source_url, status, notes
                FROM payroll_parameter WHERE %s ORDER BY code, effective_from DESC
                """.formatted(IN_FORCE), (rs, i) -> {
            String code = rs.getString("code");
            BigDecimal legal = rs.getBigDecimal("value");
            String legalStatus = rs.getString("status");
            ParamOverride o = po.get(code);
            boolean own = o != null && o.value != null;
            return new PayrollDtos.Parameter(code, own ? o.value : legal, rs.getString("unit"),
                    own ? o.effectiveFrom : rs.getObject("effective_from", LocalDate.class), rs.getObject("effective_to", LocalDate.class),
                    rs.getString("source_ref"), rs.getString("source_url"), own ? ORGANIZATION : legalStatus, rs.getString("notes"),
                    legal, legalStatus, o == null ? null : o.info());
        }, date, date);
        List<PayrollDtos.ScaleRow> rows = new ArrayList<>(jdbc.query("""
                SELECT s.scale, s.position, s.lower_bound, s.upper_bound, s.rate, s.effective_from, s.source_ref, s.source_url,
                       s.status, s.notes
                FROM payroll_scale s WHERE %s AND s.effective_from = (SELECT max(effective_from) FROM payroll_scale t
                    WHERE t.scale = s.scale AND t.effective_from <= ?)
                ORDER BY s.scale, s.position
                """.formatted(IN_FORCE.replace("effective_", "s.effective_")), (rs, i) -> new PayrollDtos.ScaleRow(
                rs.getString("scale"), rs.getInt("position"), rs.getBigDecimal("lower_bound"), rs.getBigDecimal("upper_bound"),
                rs.getBigDecimal("rate"), rs.getObject("effective_from", LocalDate.class), rs.getString("source_ref"),
                rs.getString("source_url"), rs.getString("status"), rs.getString("notes")), date, date, date));
        for (ScaleOverride o : so.values()) {
            if (o.rows == null) {
                // Back to the default: the legal rows stay, marked with the change.
                rows.replaceAll(r -> r.scale().equals(o.scale) ? new PayrollDtos.ScaleRow(r.scale(), r.position(), r.lowerBound(),
                        r.upperBound(), r.rate(), r.effectiveFrom(), r.sourceRef(), r.sourceUrl(), r.status(), r.notes(), o.info()) : r);
                continue;
            }
            String source = rows.stream().filter(r -> r.scale().equals(o.scale)).map(PayrollDtos.ScaleRow::sourceRef).findFirst().orElse(null);
            rows.removeIf(r -> r.scale().equals(o.scale));
            int pos = 1;
            for (PayrollDtos.StepDto r : o.rows) {
                rows.add(new PayrollDtos.ScaleRow(o.scale, pos++, r.lowerBound(), r.upperBound(), r.rate(), o.effectiveFrom, source,
                        null, ORGANIZATION, o.reason, o.info()));
            }
        }
        rows.sort((a, b) -> a.scale().equals(b.scale()) ? Integer.compare(a.position(), b.position()) : a.scale().compareTo(b.scale()));
        return new PayrollDtos.ParameterSheet(date, params, rows);
    }

    // ── The organization's changes (PAYROLL_SETTINGS_WRITE) ──

    @Transactional
    public PayrollDtos.ParameterSheet overrideParameter(String code, PayrollDtos.ParameterOverrideRequest r) {
        UUID orgId = TenantContext.getCurrentOrganizationId();
        List<String> units = jdbc.queryForList("SELECT unit FROM payroll_parameter WHERE code = ? LIMIT 1", String.class, code);
        if (units.isEmpty()) throw new ResourceNotFoundException("Payroll parameter not found: " + code);
        BigDecimal value = r.value();
        if (value != null) {
            if (value.signum() < 0) throw new IllegalArgumentException("A payroll parameter cannot be negative");
            if ("RATE".equals(units.get(0)) && value.compareTo(BigDecimal.ONE) > 0) {
                throw new IllegalArgumentException("A rate is between 0 and 1 (0.0448 for 4.48 %)");
            }
        }
        BigDecimal old = at(orgId, r.effectiveFrom()).optional(code);
        jdbc.update("""
                INSERT INTO payroll_parameter_override (organization_id, code, value, effective_from, old_value, reason, created_by)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, orgId, code, value, r.effectiveFrom(), old, blankToNull(r.reason()), currentUser());
        return sheet(r.effectiveFrom());
    }

    @Transactional
    public PayrollDtos.ParameterSheet overrideScale(String scale, PayrollDtos.ScaleOverrideRequest r) {
        UUID orgId = TenantContext.getCurrentOrganizationId();
        if (!SCALES.contains(scale)) throw new ResourceNotFoundException("Payroll scale not found: " + scale);
        List<PayrollDtos.StepDto> rows = r.rows();
        if (rows != null) {
            if (rows.isEmpty()) throw new IllegalArgumentException("A scale needs at least one row");
            BigDecimal previous = null;
            for (PayrollDtos.StepDto s : rows) {
                if (s == null || s.rate() == null || s.rate().signum() < 0 || s.rate().compareTo(BigDecimal.ONE) > 0) {
                    throw new IllegalArgumentException("Each row needs a rate between 0 and 1");
                }
                if (s.lowerBound() == null || s.lowerBound().signum() < 0) throw new IllegalArgumentException("Each row needs a lower bound");
                if (previous != null && s.lowerBound().compareTo(previous) <= 0) {
                    throw new IllegalArgumentException("The rows go up: each lower bound is above the previous one");
                }
                if (s.upperBound() != null && s.upperBound().compareTo(s.lowerBound()) <= 0) {
                    throw new IllegalArgumentException("An upper bound is above its lower bound");
                }
                previous = s.lowerBound();
            }
            // The engine finds each overtime increase by its lower bound (Code du travail, art. 201: +25/+50/+100 %); a
            // missing or differently written row would pay those hours with no increase.
            List<BigDecimal> keys = List.of(new BigDecimal("25"), new BigDecimal("50"), new BigDecimal("100"));
            if (PayrollParameters.OVERTIME_SCALE.equals(scale) && (rows.size() != keys.size()
                    || java.util.stream.IntStream.range(0, keys.size()).anyMatch(i -> rows.get(i).lowerBound().compareTo(keys.get(i)) != 0))) {
                throw new IllegalArgumentException("The overtime scale has exactly three rows, with lower bounds 25, 50 and 100 "
                        + "(the +25 %, +50 % and +100 % cases)");
            }
        }
        List<PayrollDtos.StepDto> old = at(orgId, r.effectiveFrom()).scales().getOrDefault(scale, List.of()).stream()
                .map(s -> new PayrollDtos.StepDto(s.lower(), s.upper(), s.rate())).toList();
        jdbc.update("""
                INSERT INTO payroll_scale_override (organization_id, scale, effective_from, rows, old_rows, reason, created_by)
                VALUES (?, ?, ?, ?::jsonb, ?::jsonb, ?, ?)
                """, orgId, scale, r.effectiveFrom(), rows == null ? null : json(rows), json(old), blankToNull(r.reason()), currentUser());
        return sheet(r.effectiveFrom());
    }

    /** Every change the organization made, newest first. */
    public List<PayrollDtos.OverrideAudit> audit() {
        UUID orgId = TenantContext.getCurrentOrganizationId();
        List<PayrollDtos.OverrideAudit> out = new ArrayList<>(jdbc.query("""
                SELECT o.id, o.code, o.value, o.old_value, o.effective_from, o.reason, o.created_at, u.display_name
                FROM payroll_parameter_override o LEFT JOIN app_user u ON u.id = o.created_by
                WHERE o.organization_id = ?
                """, (rs, i) -> new PayrollDtos.OverrideAudit(rs.getObject("id", UUID.class), "PARAMETER", rs.getString("code"),
                rs.getBigDecimal("old_value"), rs.getBigDecimal("value"), null, null, rs.getObject("effective_from", LocalDate.class),
                rs.getString("reason"), rs.getString("display_name"), rs.getTimestamp("created_at").toInstant()), orgId));
        out.addAll(jdbc.query("""
                SELECT o.id, o.scale, o.rows, o.old_rows, o.effective_from, o.reason, o.created_at, u.display_name
                FROM payroll_scale_override o LEFT JOIN app_user u ON u.id = o.created_by
                WHERE o.organization_id = ?
                """, (rs, i) -> new PayrollDtos.OverrideAudit(rs.getObject("id", UUID.class), "SCALE", rs.getString("scale"), null, null,
                steps(rs.getString("old_rows")), steps(rs.getString("rows")), rs.getObject("effective_from", LocalDate.class),
                rs.getString("reason"), rs.getString("display_name"), rs.getTimestamp("created_at").toInstant()), orgId));
        out.sort((a, b) -> b.at().compareTo(a.at()));
        return out;
    }

    // ── Reading the overrides ──

    private record ParamOverride(String code, BigDecimal value, LocalDate effectiveFrom, String reason, String byName, Timestamp at) {
        PayrollDtos.OverrideInfo info() {
            return new PayrollDtos.OverrideInfo(effectiveFrom, reason, byName, at.toInstant());
        }
    }

    private record ScaleOverride(String scale, List<PayrollDtos.StepDto> rows, LocalDate effectiveFrom, String reason, String byName,
                                 Timestamp at) {
        PayrollDtos.OverrideInfo info() {
            return new PayrollDtos.OverrideInfo(effectiveFrom, reason, byName, at.toInstant());
        }
    }

    /** The latest change of each parameter in force on the date (the last one entered wins on the same date). */
    private Map<String, ParamOverride> paramOverrides(UUID orgId, LocalDate date) {
        Map<String, ParamOverride> out = new HashMap<>();
        jdbc.query("""
                SELECT DISTINCT ON (o.code) o.code, o.value, o.effective_from, o.reason, o.created_at, u.display_name
                FROM payroll_parameter_override o LEFT JOIN app_user u ON u.id = o.created_by
                WHERE o.organization_id = ? AND o.effective_from <= ?
                ORDER BY o.code, o.effective_from DESC, o.created_at DESC
                """, rs -> {
            out.put(rs.getString("code"), new ParamOverride(rs.getString("code"), rs.getBigDecimal("value"),
                    rs.getObject("effective_from", LocalDate.class), rs.getString("reason"), rs.getString("display_name"),
                    rs.getTimestamp("created_at")));
        }, orgId, date);
        return out;
    }

    private Map<String, ScaleOverride> scaleOverrides(UUID orgId, LocalDate date) {
        Map<String, ScaleOverride> out = new HashMap<>();
        jdbc.query("""
                SELECT DISTINCT ON (o.scale) o.scale, o.rows, o.effective_from, o.reason, o.created_at, u.display_name
                FROM payroll_scale_override o LEFT JOIN app_user u ON u.id = o.created_by
                WHERE o.organization_id = ? AND o.effective_from <= ?
                ORDER BY o.scale, o.effective_from DESC, o.created_at DESC
                """, rs -> {
            out.put(rs.getString("scale"), new ScaleOverride(rs.getString("scale"), steps(rs.getString("rows")),
                    rs.getObject("effective_from", LocalDate.class), rs.getString("reason"), rs.getString("display_name"),
                    rs.getTimestamp("created_at")));
        }, orgId, date);
        return out;
    }

    private List<PayrollDtos.StepDto> steps(String json) {
        if (json == null) return null;
        try {
            return objectMapper.readValue(json, STEPS);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("A stored payroll scale could not be read", e);
        }
    }

    private String json(Object o) {
        try {
            return objectMapper.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("A payroll scale could not be recorded", e);
        }
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    static UUID currentUser() {
        Authentication a = SecurityContextHolder.getContext().getAuthentication();
        if (a == null || a.getPrincipal() == null) return null;
        try {
            return UUID.fromString(a.getPrincipal().toString());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
