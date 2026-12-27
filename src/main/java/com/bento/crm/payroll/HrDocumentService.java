package com.bento.crm.payroll;

import com.bento.crm.common.context.TenantContext;
import com.bento.crm.common.exception.ResourceNotFoundException;
import com.bento.crm.drive.model.DriveFolder;
import com.bento.crm.drive.service.DriveService;
import com.bento.crm.file.model.StoredFile;
import com.bento.crm.file.repository.StoredFileRepository;
import com.bento.crm.file.service.FileStorageService;
import com.bento.crm.payroll.HrLeaveDtos.Document;
import com.bento.crm.payroll.HrLeaveDtos.DocumentUpdate;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.Resource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * HR plan step 3: each employee's documents (contract, CIN, RIB, diplomas, certificates). The files live in the drive,
 * in the employee's folder under "Salariés", which only HR users (ledger rights) can see.
 */
@Service
@RequiredArgsConstructor
public class HrDocumentService {

    static final Set<String> KINDS = Set.of("CONTRACT", "AMENDMENT", "CIN", "RIB", "DIPLOMA", "CERTIFICATE", "MEDICAL", "OTHER");
    /** What HR keeps: PDFs, images and office documents. */
    private static final Set<String> TYPES = Set.of("application/pdf", "image/png", "image/jpeg", "image/webp", "image/heic",
            "application/msword", "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "application/vnd.ms-excel", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "text/plain");

    private final JdbcTemplate jdbc;
    private final DriveService drive;
    private final FileStorageService files;
    private final StoredFileRepository fileRepository;

    private static UUID org() {
        return TenantContext.getCurrentOrganizationId();
    }

    private static final String SELECT = """
            SELECT d.*, e.first_name || ' ' || e.last_name AS employee_name, f.file_name, f.size_bytes, f.content_type,
                   u.display_name AS by_name
            FROM hr_document d JOIN employee e ON e.id = d.employee_id
            LEFT JOIN stored_file f ON f.id = d.file_id LEFT JOIN app_user u ON u.id = d.uploaded_by
            """;

    /** expiring: only those expired or expiring within 30 days. */
    public List<Document> list(UUID employeeId, String kind, boolean expiring) {
        StringBuilder sql = new StringBuilder(SELECT).append(" WHERE d.organization_id = ? AND d.deleted_at IS NULL");
        List<Object> args = new ArrayList<>(List.of(org()));
        if (employeeId != null) { sql.append(" AND d.employee_id = ?"); args.add(employeeId); }
        if (kind != null && !kind.isBlank()) { sql.append(" AND d.kind = ?"); args.add(kind.trim().toUpperCase(Locale.ROOT)); }
        if (expiring) { sql.append(" AND d.expires_on IS NOT NULL AND d.expires_on <= ?"); args.add(HrLeaveService.today().plusDays(30)); }
        sql.append(" ORDER BY e.last_name, e.first_name, d.created_at DESC");
        return jdbc.query(sql.toString(), (rs, i) -> dto(rs), args.toArray());
    }

    public Document get(UUID id) {
        return jdbc.query(SELECT + " WHERE d.organization_id = ? AND d.id = ? AND d.deleted_at IS NULL", (rs, i) -> dto(rs), org(), id)
                .stream().findFirst().orElseThrow(() -> new ResourceNotFoundException("Document not found"));
    }

    private static Document dto(ResultSet rs) throws SQLException {
        LocalDate expires = rs.getObject("expires_on", LocalDate.class);
        LocalDate today = HrLeaveService.today();
        String expiry = expires == null ? null : expires.isBefore(today) ? "EXPIRED" : !expires.isAfter(today.plusDays(30)) ? "SOON" : null;
        Number size = (Number) rs.getObject("size_bytes");
        Timestamp created = rs.getTimestamp("created_at");
        return new Document(rs.getObject("id", UUID.class), rs.getObject("employee_id", UUID.class), rs.getString("employee_name"),
                rs.getObject("file_id", UUID.class), rs.getString("file_name"), size == null ? null : size.longValue(), rs.getString("content_type"),
                rs.getString("kind"), rs.getString("title"), rs.getObject("issued_on", LocalDate.class), expires, rs.getString("note"),
                rs.getString("by_name"), created == null ? null : created.toInstant(), expiry);
    }

    @Transactional
    public Document upload(UUID employeeId, MultipartFile file, String kind, String title, LocalDate issuedOn, LocalDate expiresOn,
                           String note) {
        UUID orgId = org();
        List<String> name = jdbc.queryForList("SELECT first_name || ' ' || last_name FROM employee WHERE organization_id = ? AND id = ? "
                + "AND deleted_at IS NULL", String.class, orgId, employeeId);
        if (name.isEmpty()) throw new ResourceNotFoundException("Employee not found");
        if (file == null || file.isEmpty()) throw new IllegalArgumentException("Choose a file");
        String type = file.getContentType() == null ? "" : file.getContentType().toLowerCase(Locale.ROOT);
        if (!TYPES.contains(type)) throw new IllegalArgumentException("Keep PDFs, images or office documents");
        DocumentUpdate meta = check(new DocumentUpdate(kind, title == null || title.isBlank() ? file.getOriginalFilename() : title,
                issuedOn, expiresOn, note));
        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException e) {
            throw new IllegalArgumentException("The file could not be read");
        }
        DriveFolder folder = drive.employeeFolder(orgId, employeeId, name.get(0));
        StoredFile stored = files.storeBytes(orgId, bytes, file.getOriginalFilename(), type, "EMPLOYEE", employeeId,
                StoredFile.Source.UPLOAD, folder.getId());
        stored.setUploadedByUserId(PayrollParameterService.currentUser());
        stored.setDescription(meta.title());
        fileRepository.saveAndFlush(stored); // written now: hr_document points at it through JDBC
        UUID id = jdbc.queryForObject("""
                INSERT INTO hr_document (organization_id, employee_id, file_id, kind, title, issued_on, expires_on, note, uploaded_by)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id
                """, UUID.class, orgId, employeeId, stored.getId(), meta.kind(), meta.title(), meta.issuedOn(), meta.expiresOn(), meta.note(),
                PayrollParameterService.currentUser());
        return get(id);
    }

    @Transactional
    public Document update(UUID id, DocumentUpdate r) {
        get(id);
        DocumentUpdate m = check(r);
        jdbc.update("UPDATE hr_document SET kind = ?, title = ?, issued_on = ?, expires_on = ?, note = ?, updated_at = now() WHERE id = ?",
                m.kind(), m.title(), m.issuedOn(), m.expiresOn(), m.note(), id);
        return get(id);
    }

    /** Deletes the file; the record that there was one stays (and a sick leave pointing at it loses its certificate link, a qualification its proof). */
    @Transactional
    public void delete(UUID id) {
        Document d = get(id);
        jdbc.update("UPDATE hr_sick_leave SET document_id = NULL WHERE document_id = ?", id);
        jdbc.update("UPDATE hr_qualification SET document_id = NULL WHERE document_id = ?", id);
        jdbc.update("UPDATE hr_document SET deleted_at = now(), deleted_by = ?, file_id = NULL WHERE id = ?",
                PayrollParameterService.currentUser(), id);
        if (d.fileId() != null) files.delete(d.fileId());
    }

    public Map.Entry<StoredFile, Resource> content(UUID id) {
        Document d = get(id);
        if (d.fileId() == null) throw new ResourceNotFoundException("The file of this document was deleted");
        StoredFile f = fileRepository.findByOrganizationIdAndId(org(), d.fileId())
                .orElseThrow(() -> new ResourceNotFoundException("File not found"));
        return Map.entry(f, files.open(f));
    }

    private static DocumentUpdate check(DocumentUpdate r) {
        String kind = r.kind() == null ? "" : r.kind().trim().toUpperCase(Locale.ROOT);
        if (!KINDS.contains(kind)) throw new IllegalArgumentException("Unknown kind of document: " + r.kind());
        String title = r.title() == null ? "" : r.title().trim();
        if (title.isEmpty()) throw new IllegalArgumentException("Give the document a title");
        if (title.length() > 160) title = title.substring(0, 160);
        if (r.issuedOn() != null && r.expiresOn() != null && r.expiresOn().isBefore(r.issuedOn())) {
            throw new IllegalArgumentException("The document expires before it was issued");
        }
        String note = r.note() == null || r.note().isBlank() ? null : r.note().trim();
        return new DocumentUpdate(kind, title, r.issuedOn(), r.expiresOn(), note);
    }
}
