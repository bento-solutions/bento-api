package com.bento.crm.payroll;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Reads the payroll parameters and scales in force on a date (payroll_parameter, payroll_scale). */
@Service
@RequiredArgsConstructor
public class PayrollParameterService {

    private final JdbcTemplate jdbc;

    private static final String IN_FORCE = "effective_from <= ? AND (effective_to IS NULL OR effective_to >= ?)";

    /** The parameters in force on the date (a calculation uses the period's last day). */
    public PayrollParameters at(LocalDate date) {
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
        return new PayrollParameters(date, values, scales);
    }

    /** GET /payroll-parameters: every parameter and scale row in force, with its source and status. */
    public PayrollDtos.ParameterSheet sheet(LocalDate date) {
        List<PayrollDtos.Parameter> params = jdbc.query("""
                SELECT DISTINCT ON (code) code, value, unit, effective_from, effective_to, source_ref, source_url, status, notes
                FROM payroll_parameter WHERE %s ORDER BY code, effective_from DESC
                """.formatted(IN_FORCE), (rs, i) -> new PayrollDtos.Parameter(rs.getString("code"), rs.getBigDecimal("value"),
                rs.getString("unit"), rs.getObject("effective_from", LocalDate.class), rs.getObject("effective_to", LocalDate.class),
                rs.getString("source_ref"), rs.getString("source_url"), rs.getString("status"), rs.getString("notes")), date, date);
        List<PayrollDtos.ScaleRow> rows = jdbc.query("""
                SELECT s.scale, s.position, s.lower_bound, s.upper_bound, s.rate, s.effective_from, s.source_ref, s.source_url,
                       s.status, s.notes
                FROM payroll_scale s WHERE %s AND s.effective_from = (SELECT max(effective_from) FROM payroll_scale t
                    WHERE t.scale = s.scale AND t.effective_from <= ?)
                ORDER BY s.scale, s.position
                """.formatted(IN_FORCE.replace("effective_", "s.effective_")), (rs, i) -> new PayrollDtos.ScaleRow(
                rs.getString("scale"), rs.getInt("position"), rs.getBigDecimal("lower_bound"), rs.getBigDecimal("upper_bound"),
                rs.getBigDecimal("rate"), rs.getObject("effective_from", LocalDate.class), rs.getString("source_ref"),
                rs.getString("source_url"), rs.getString("status"), rs.getString("notes")), date, date, date);
        return new PayrollDtos.ParameterSheet(date, params, rows);
    }
}
