package com.bento.crm.payroll;

import com.bento.crm.common.context.TenantContext;
import com.bento.crm.common.exception.ResourceNotFoundException;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Employees' diplomas and certifications: typed by HR, or carried from the candidate's CV at hire. */
@Service
@RequiredArgsConstructor
public class QualificationService {

    private static final List<String> DEFAULT_LEVELS = List.of("Bac", "Bac+2", "Bac+3", "Bac+5", "Doctorat");
    private static final Pattern YEAR = Pattern.compile("(?<!\\d)(?:19|20)\\d{2}(?!\\d)");

    private final JdbcTemplate jdbc;

    private static UUID org() {
        return TenantContext.getCurrentOrganizationId();
    }

    // ── An employee's qualifications ──

    /** The latest first; those without a date last. */
    public List<QualificationDtos.Qualification> list(UUID employeeId) {
        UUID orgId = org();
        requireEmployee(orgId, employeeId);
        return byEmployee(orgId, employeeId).getOrDefault(employeeId, List.of());
    }

    /** The qualifications of the organization's employees (or of one), by employee, in the same order. */
    Map<UUID, List<QualificationDtos.Qualification>> byEmployee(UUID orgId, UUID employeeId) {
        Map<UUID, List<QualificationDtos.Qualification>> out = new HashMap<>();
        jdbc.query("""
                SELECT q.*, d.title AS document_title FROM hr_qualification q
                LEFT JOIN hr_document d ON d.id = q.document_id AND d.deleted_at IS NULL
                WHERE q.organization_id = ? AND q.employee_id = coalesce(?::uuid, q.employee_id) AND q.deleted_at IS NULL
                ORDER BY q.obtained_year DESC NULLS LAST, q.obtained_on DESC NULLS LAST, q.created_at
                """, rs -> {
            Number year = (Number) rs.getObject("obtained_year");
            out.computeIfAbsent(rs.getObject("employee_id", UUID.class), k -> new ArrayList<>()).add(new QualificationDtos.Qualification(
                    rs.getObject("id", UUID.class), rs.getString("title"), rs.getString("school"),
                    rs.getString("level"), rs.getString("specialty"), rs.getObject("obtained_on", LocalDate.class),
                    year == null ? null : year.intValue(), rs.getString("mention"), rs.getString("comment"), rs.getString("category"),
                    rs.getObject("document_id", UUID.class), rs.getString("document_title")));
        }, orgId, employeeId);
        return out;
    }

    @Transactional
    public List<QualificationDtos.Qualification> save(UUID employeeId, UUID id, QualificationDtos.QualificationRequest r) {
        UUID orgId = org();
        requireEmployee(orgId, employeeId);
        String title = blank(r.title()), school = blank(r.school());
        if (title == null && school == null) throw new IllegalArgumentException("Give the diploma or the school");
        String category = r.category() == null ? "" : r.category().trim().toUpperCase(Locale.ROOT);
        if (!QualificationDtos.CATEGORIES.contains(category)) throw new IllegalArgumentException("Choose the category");
        LocalDate today = HrLeaveService.today();
        if (r.obtainedOn() != null && r.obtainedOn().isAfter(today)) throw new IllegalArgumentException("The date obtained cannot be in the future");
        Integer year = r.obtainedOn() != null ? Integer.valueOf(r.obtainedOn().getYear()) : r.obtainedYear();
        if (year != null && (year < 1900 || year > today.getYear())) throw new IllegalArgumentException("Check the year obtained");
        if (r.documentId() != null) {
            Integer n = jdbc.queryForObject("SELECT count(*) FROM hr_document WHERE organization_id = ? AND employee_id = ? AND id = ? "
                    + "AND deleted_at IS NULL", Integer.class, orgId, employeeId, r.documentId());
            if (n == null || n == 0) throw new IllegalArgumentException("The proof is one of this employee's documents");
        }
        UUID user = PayrollParameterService.currentUser();
        if (id == null) {
            insert(orgId, employeeId, title, school, blank(r.level()), blank(r.specialty()), r.obtainedOn(), year, blank(r.mention()),
                    blank(r.comment()), category, r.documentId(), user);
        } else if (jdbc.update("""
                UPDATE hr_qualification SET title = ?, school = ?, level = ?, specialty = ?, obtained_on = ?, obtained_year = ?, mention = ?,
                    comment = ?, category = ?, document_id = ?, updated_by = ?, updated_at = now()
                WHERE organization_id = ? AND employee_id = ? AND id = ? AND deleted_at IS NULL
                """, title, school, blank(r.level()), blank(r.specialty()), r.obtainedOn(), year, blank(r.mention()), blank(r.comment()),
                category, r.documentId(), user, orgId, employeeId, id) == 0) {
            throw new ResourceNotFoundException("Qualification not found");
        }
        return list(employeeId);
    }

    private void insert(UUID orgId, UUID employeeId, String title, String school, String level, String specialty, LocalDate on, Integer year,
                        String mention, String comment, String category, UUID document, UUID user) {
        jdbc.update("""
                INSERT INTO hr_qualification (organization_id, employee_id, title, school, level, specialty, obtained_on, obtained_year,
                    mention, comment, category, document_id, created_by, updated_by) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, orgId, employeeId, title, school, level, specialty, on, year, mention, comment, category, document, user, user);
    }

    @Transactional
    public void delete(UUID employeeId, UUID id) {
        int n = jdbc.update("UPDATE hr_qualification SET deleted_at = now(), updated_by = ? WHERE organization_id = ? AND employee_id = ? "
                + "AND id = ? AND deleted_at IS NULL", PayrollParameterService.currentUser(), org(), employeeId, id);
        if (n == 0) throw new ResourceNotFoundException("Qualification not found");
    }

    /**
     * At hire: the education confirmed on the candidate becomes the employee's qualifications, as the reason for
     * recruitment. A CV writes the year freely ("2016 - 2019"): the last year is kept, and the text when it said more.
     */
    void carry(UUID orgId, UUID employeeId, List<RecruitmentDtos.Education> education) {
        if (education == null) return;
        for (RecruitmentDtos.Education e : education) {
            String title = blank(e.degree()), school = blank(e.school()), written = blank(e.year());
            if (title == null && school == null) continue;
            Integer year = lastYear(written);
            String comment = written == null || written.equals(String.valueOf(year)) ? null : written;
            insert(orgId, employeeId, title, school, null, null, null, year, null, comment, "RECRUITMENT", null, PayrollParameterService.currentUser());
        }
    }

    static Integer lastYear(String text) {
        Integer year = null;
        if (text != null) for (Matcher m = YEAR.matcher(text); m.find(); ) year = Integer.valueOf(m.group());
        return year;
    }

    // ── The organization's lists ──

    /** The neutral levels are added the first time an organization reads its lists; levels it removed do not come back. */
    @Transactional
    public QualificationDtos.Lists lists() {
        UUID orgId = org();
        Integer levels = jdbc.queryForObject("SELECT count(*) FROM hr_qualification_reference WHERE organization_id = ? AND kind = 'LEVEL'",
                Integer.class, orgId);
        if (levels != null && levels == 0) {
            for (int i = 0; i < DEFAULT_LEVELS.size(); i++) {
                jdbc.update("INSERT INTO hr_qualification_reference (organization_id, kind, label, position) VALUES (?, 'LEVEL', ?, ?) "
                        + "ON CONFLICT DO NOTHING", orgId, DEFAULT_LEVELS.get(i), i);
            }
        }
        return new QualificationDtos.Lists(references(orgId, "SCHOOL"), references(orgId, "LEVEL"), references(orgId, "SPECIALTY"));
    }

    private List<QualificationDtos.Reference> references(UUID orgId, String kind) {
        return jdbc.query("SELECT id, label FROM hr_qualification_reference WHERE organization_id = ? AND kind = ? AND deleted_at IS NULL "
                        + "ORDER BY position, lower(label)", (rs, i) -> new QualificationDtos.Reference(rs.getObject(1, UUID.class), rs.getString(2)),
                orgId, kind);
    }

    /** Renaming an entry also renames it on the qualifications that use it. */
    @Transactional
    public QualificationDtos.Lists saveReference(UUID id, QualificationDtos.ReferenceRequest r) {
        UUID orgId = org();
        lists(); // the neutral levels first: a level added before anyone read the list must not replace them
        String label = blank(r.label());
        if (label == null) throw new IllegalArgumentException("Write the name");
        try {
            if (id == null) {
                String kind = r.kind() == null ? "" : r.kind().trim().toUpperCase(Locale.ROOT);
                if (!QualificationDtos.LISTS.contains(kind)) throw new IllegalArgumentException("Unknown list: " + kind);
                // Levels keep their order, a new one last; schools and specialties are alphabetical.
                jdbc.update("INSERT INTO hr_qualification_reference (organization_id, kind, label, position) VALUES (?, ?, ?, CASE WHEN ? = 'LEVEL' "
                        + "THEN (SELECT coalesce(max(position), -1) + 1 FROM hr_qualification_reference WHERE organization_id = ? AND kind = 'LEVEL') "
                        + "ELSE 0 END)", orgId, kind, label, kind, orgId);
            } else {
                Reference old = reference(orgId, id);
                jdbc.update("UPDATE hr_qualification_reference SET label = ? WHERE id = ?", label, id);
                String column = switch (old.kind()) { case "SCHOOL" -> "school"; case "LEVEL" -> "level"; default -> "specialty"; };
                jdbc.update("UPDATE hr_qualification SET " + column + " = ?, updated_at = now() WHERE organization_id = ? AND " + column + " = ? "
                        + "AND deleted_at IS NULL", label, orgId, old.label());
            }
        } catch (DuplicateKeyException e) {
            throw new IllegalArgumentException("The list already has " + label);
        }
        return lists();
    }

    /** The qualifications that use it keep its name. */
    @Transactional
    public QualificationDtos.Lists deleteReference(UUID id) {
        UUID orgId = org();
        reference(orgId, id);
        jdbc.update("UPDATE hr_qualification_reference SET deleted_at = now() WHERE id = ?", id);
        return lists();
    }

    private record Reference(String kind, String label) {}

    private Reference reference(UUID orgId, UUID id) {
        return jdbc.query("SELECT kind, label FROM hr_qualification_reference WHERE organization_id = ? AND id = ? AND deleted_at IS NULL",
                (rs, i) -> new Reference(rs.getString(1), rs.getString(2)), orgId, id).stream().findFirst()
                .orElseThrow(() -> new ResourceNotFoundException("Entry not found"));
    }

    private void requireEmployee(UUID orgId, UUID id) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM employee WHERE organization_id = ? AND id = ? AND deleted_at IS NULL",
                Integer.class, orgId, id);
        if (n == null || n == 0) throw new ResourceNotFoundException("Employee not found");
    }

    private static String blank(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
