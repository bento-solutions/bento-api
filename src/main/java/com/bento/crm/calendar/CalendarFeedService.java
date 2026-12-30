package com.bento.crm.calendar;

import com.bento.crm.calendar.CalendarDtos.FeedItem;
import com.bento.crm.common.context.TenantContext;
import com.bento.crm.common.security.CurrentUser;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * What the rest of Bento puts on the calendar: tasks and projects with a due date, tax deadlines, approved leave and
 * sick leave, and the due dates of customer invoices and supplier bills. Read-only, and each kind is listed only for
 * someone who may already read it where it lives. None of it is sent to Google.
 */
@Service
@RequiredArgsConstructor
public class CalendarFeedService {

    private final JdbcTemplate jdbc;

    /** Items dated within {@code from} to {@code to}, both included (a leave counts when any of its days is). */
    public List<FeedItem> feed(LocalDate from, LocalDate to) {
        UUID org = TenantContext.getCurrentOrganizationId();
        Set<String> can = CurrentUser.authorities();
        List<FeedItem> out = new ArrayList<>();

        if (can.contains("TASKS_READ")) {
            out.addAll(jdbc.query("""
                    SELECT t.id, t.title, t.priority, t.due_date, t.status, u.display_name
                    FROM task t LEFT JOIN app_user u ON u.id = t.assigned_to_user_id
                    WHERE t.organization_id = ? AND t.deleted_at IS NULL AND t.due_date BETWEEN ? AND ?
                    """, item("TASK", "title", "priority", "due_date", "due_date", null, null, "display_name", null), org, from, to));
        }
        if (can.contains("PARTNERS_READ")) {
            out.addAll(jdbc.query("""
                    SELECT m.id, m.name, m.due_date, m.status, m.partner_id, p.name AS partner_name, u.display_name
                    FROM mission m JOIN partner p ON p.id = m.partner_id LEFT JOIN app_user u ON u.id = m.assigned_user_id
                    WHERE m.organization_id = ? AND m.deleted_at IS NULL AND m.status <> 'CANCELLED' AND m.due_date BETWEEN ? AND ?
                    """, item("MISSION", "name", null, "due_date", "due_date", "partner_id", "partner_name", "display_name", null),
                    org, from, to));
        }
        if (can.contains("INVOICES_READ") || can.contains("PAYMENTS_READ")) {
            out.addAll(jdbc.query("""
                    SELECT d.id, d.period_label, d.kind, d.due_date, d.status, d.partner_id, p.name AS partner_name, d.amount
                    FROM tax_deadline d LEFT JOIN partner p ON p.id = d.partner_id
                    WHERE d.organization_id = ? AND d.deleted_at IS NULL AND d.status <> 'NOT_APPLICABLE' AND d.due_date BETWEEN ? AND ?
                    """, item("TAX", "period_label", "kind", "due_date", "due_date", "partner_id", "partner_name", null, "amount"),
                    org, from, to));
        }
        if (can.contains("HR_READ")) {
            out.addAll(jdbc.query("""
                    SELECT r.id, t.name AS type_name, r.start_date, r.end_date, r.status,
                           e.first_name || ' ' || e.last_name AS employee_name
                    FROM hr_leave_request r JOIN employee e ON e.id = r.employee_id JOIN hr_leave_type t ON t.id = r.type_id
                    WHERE r.organization_id = ? AND r.status = 'APPROVED' AND r.start_date <= ? AND r.end_date >= ?
                    """, item("LEAVE", "employee_name", "type_name", "start_date", "end_date", null, null, "employee_name", null),
                    org, to, from));
            out.addAll(jdbc.query("""
                    SELECT s.id, s.start_date, s.end_date, s.status, e.first_name || ' ' || e.last_name AS employee_name
                    FROM hr_sick_leave s JOIN employee e ON e.id = s.employee_id
                    WHERE s.organization_id = ? AND s.status = 'ACTIVE' AND s.start_date <= ? AND s.end_date >= ?
                    """, item("SICK_LEAVE", "employee_name", null, "start_date", "end_date", null, null, "employee_name", null),
                    org, to, from));
        }
        if (can.contains("INVOICES_READ")) {
            // What is still to collect or to pay: drafts, paid and credited invoices and credit notes have no due date to watch.
            out.addAll(jdbc.query("""
                    SELECT i.id, i.invoice_number, i.type, i.due_date, i.status, i.partner_id, p.name AS partner_name, i.total
                    FROM invoice i JOIN partner p ON p.id = i.partner_id
                    WHERE i.organization_id = ? AND i.deleted_at IS NULL AND i.kind <> 'CREDIT_NOTE'
                      AND i.status IN ('SENT', 'PARTIALLY_PAID', 'OVERDUE') AND i.due_date BETWEEN ? AND ?
                    """, (rs, n) -> new FeedItem("VENDOR".equals(rs.getString("type")) ? "BILL" : "INVOICE",
                    rs.getObject("id", UUID.class), rs.getString("invoice_number"), null, rs.getObject("due_date", LocalDate.class),
                    rs.getObject("due_date", LocalDate.class), rs.getString("status"), rs.getObject("partner_id", UUID.class),
                    rs.getString("partner_name"), null, rs.getBigDecimal("total")), org, from, to));
        }
        out.sort(Comparator.comparing(FeedItem::start).thenComparing(FeedItem::source).thenComparing(i -> i.title() == null ? "" : i.title()));
        return out;
    }

    private static RowMapper<FeedItem> item(String source, String title, String kind, String start, String end, String partnerId,
                                            String partnerName, String person, String amount) {
        return (rs, n) -> new FeedItem(source, rs.getObject("id", UUID.class), rs.getString(title),
                kind == null ? null : rs.getString(kind), rs.getObject(start, LocalDate.class), rs.getObject(end, LocalDate.class),
                rs.getString("status"), partnerId == null ? null : rs.getObject(partnerId, UUID.class),
                partnerName == null ? null : rs.getString(partnerName), person == null ? null : rs.getString(person),
                amount == null ? null : rs.getBigDecimal(amount));
    }
}
