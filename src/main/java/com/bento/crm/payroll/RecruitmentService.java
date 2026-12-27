package com.bento.crm.payroll;

import com.bento.crm.common.context.TenantContext;
import com.bento.crm.common.exception.ResourceNotFoundException;
import com.bento.crm.drive.model.DriveFolder;
import com.bento.crm.drive.service.DriveService;
import com.bento.crm.file.model.StoredFile;
import com.bento.crm.file.repository.StoredFileRepository;
import com.bento.crm.file.service.FileStorageService;
import com.bento.crm.payroll.RecruitmentDtos.*;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.security.SecureRandom;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;

/**
 * HR plan step 6: recruitment. HR (HR_READ / HR_WRITE) sees and manages every opening. A hiring manager, signed in with
 * the account linked to their employee record, sees only the openings they follow: their candidates, CVs and notes, and
 * may add notes and move candidates between stages. Creating openings and candidates, and Hire, stay with HR.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RecruitmentService {

    /** CVs and job descriptions: PDFs, office documents and images. */
    private static final Set<String> FILE_TYPES = Set.of("application/pdf", "image/png", "image/jpeg", "image/webp",
            "application/msword", "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "application/vnd.oasis.opendocument.text", "text/plain");
    static final long MAX_FILE = 10L * 1024 * 1024;
    private static final Set<String> ACTIVE = Set.of("RECEIVED", "SCREENING", "INTERVIEW", "OFFER");

    private final JdbcTemplate jdbc;
    private final HrService hr;
    private final EmployeeService employees;
    private final PayrollSimulationService simulations;
    private final QualificationService qualifications;
    private final DriveService drive;
    private final FileStorageService files;
    private final StoredFileRepository fileRepository;
    private final PayrollParameterService parameters;
    private final ObjectMapper mapper;
    private final PlatformTransactionManager transactions;

    @Value("${app.frontend-url:http://localhost:3000}")
    private String frontendUrl;

    private static UUID org() {
        return TenantContext.getCurrentOrganizationId();
    }

    private static UUID user() {
        return PayrollParameterService.currentUser();
    }

    static boolean has(String authority) {
        Authentication a = SecurityContextHolder.getContext().getAuthentication();
        return a != null && a.getAuthorities().stream().map(GrantedAuthority::getAuthority).anyMatch(authority::equals);
    }

    static LocalDate today() {
        return HrLeaveService.today();
    }

    // ── Who may see what ──

    /** The employee record linked to the signed-in user, or null. */
    private UUID myEmployee(UUID orgId) {
        UUID me = user();
        if (me == null) return null;
        return jdbc.queryForList("SELECT id FROM employee WHERE organization_id = ? AND user_id = ? AND deleted_at IS NULL",
                UUID.class, orgId, me).stream().findFirst().orElse(null);
    }

    /** Whether the user follows an opening as its hiring manager: who sees Recruitment without the HR rights. */
    public boolean followsOpenings(UUID orgId, UUID userId) {
        if (orgId == null || userId == null) return false;
        Integer n = jdbc.queryForObject("""
                SELECT count(*) FROM hr_opening o JOIN employee e ON e.id = o.hiring_manager_id
                WHERE o.organization_id = ? AND o.deleted_at IS NULL AND o.status <> 'DRAFT' AND e.user_id = ? AND e.deleted_at IS NULL
                """, Integer.class, orgId, userId);
        return n != null && n > 0;
    }

    /** HR, or the opening's hiring manager (reading, notes and stages only). */
    void mayFollow(UUID orgId, UUID openingId) {
        if (has("HR_READ")) return;
        UUID mine = myEmployee(orgId);
        UUID manager = jdbc.queryForList("SELECT hiring_manager_id FROM hr_opening WHERE organization_id = ? AND id = ? AND deleted_at IS NULL"
                + " AND status <> 'DRAFT'", UUID.class, orgId, openingId).stream().filter(Objects::nonNull).findFirst().orElse(null);
        if (mine == null || !mine.equals(manager)) throw new AccessDeniedException("Only HR and this opening's hiring manager see it");
    }

    static void mustWrite() {
        if (!has("HR_WRITE")) throw new AccessDeniedException("Only HR can do this");
    }

    // ── Overview ──

    public Overview overview() {
        UUID orgId = org();
        boolean hrRead = has("HR_READ");
        UUID mine = hrRead ? null : myEmployee(orgId);
        if (!hrRead && mine == null) throw new AccessDeniedException("Recruitment is for HR and hiring managers");
        String scope = hrRead ? "" : " AND o.hiring_manager_id = '" + mine + "' AND o.status <> 'DRAFT'";
        Map<String, Object> r = jdbc.queryForMap("""
                SELECT (SELECT count(*) FROM hr_opening o WHERE o.organization_id = ? AND o.deleted_at IS NULL AND o.status = 'OPEN'%1$s) AS open_openings,
                       count(*) FILTER (WHERE c.stage IN ('RECEIVED','SCREENING','INTERVIEW','OFFER')) AS active,
                       count(*) FILTER (WHERE c.stage = 'INTERVIEW') AS interviews,
                       count(*) FILTER (WHERE c.stage = 'OFFER') AS offers,
                       count(*) FILTER (WHERE c.stage = 'HIRED' AND extract(year FROM c.hired_at) = ?) AS hired
                FROM hr_candidate c JOIN hr_opening o ON o.id = c.opening_id AND o.deleted_at IS NULL
                WHERE c.organization_id = ? AND c.deleted_at IS NULL%1$s
                """.formatted(scope), orgId, today().getYear(), orgId);
        return new Overview(num(r.get("open_openings")), num(r.get("active")), num(r.get("interviews")), num(r.get("offers")),
                num(r.get("hired")), hrRead, has("HR_WRITE"));
    }

    private static int num(Object o) {
        return o == null ? 0 : ((Number) o).intValue();
    }

    // ── Openings ──

    private static final String OPENING = """
            SELECT o.*, u.name AS unit_name, g.code AS grade_code, g.name AS grade_name,
                   m.first_name || ' ' || m.last_name AS manager_name, s.name AS simulation_name, f.file_name AS description_file_name
            FROM hr_opening o
            LEFT JOIN hr_org_unit u ON u.id = o.org_unit_id
            LEFT JOIN hr_grade g ON g.id = o.grade_id
            LEFT JOIN employee m ON m.id = o.hiring_manager_id
            LEFT JOIN payroll_simulation s ON s.id = o.simulation_id AND s.deleted_at IS NULL
            LEFT JOIN stored_file f ON f.id = o.description_file_id
            WHERE o.organization_id = ? AND o.deleted_at IS NULL
            """;

    /** status: one status, or all. HR sees every opening; a hiring manager only theirs (and no drafts). */
    public List<Opening> openings(String status) {
        UUID orgId = org();
        StringBuilder sql = new StringBuilder(OPENING);
        List<Object> args = new ArrayList<>(List.of(orgId));
        if (!has("HR_READ")) {
            UUID mine = myEmployee(orgId);
            if (mine == null) throw new AccessDeniedException("Recruitment is for HR and hiring managers");
            sql.append(" AND o.hiring_manager_id = ? AND o.status <> 'DRAFT'");
            args.add(mine);
        }
        if (status != null && !status.isBlank()) {
            sql.append(" AND o.status = ?");
            args.add(status.trim().toUpperCase(Locale.ROOT));
        }
        sql.append(" ORDER BY CASE o.status WHEN 'OPEN' THEN 0 WHEN 'DRAFT' THEN 1 WHEN 'ON_HOLD' THEN 2 WHEN 'FILLED' THEN 3 ELSE 4 END,"
                + " o.target_start NULLS LAST, o.created_at DESC");
        Ctx ctx = ctx(orgId);
        return jdbc.query(sql.toString(), (rs, i) -> opening(rs, ctx, false), args.toArray());
    }

    public Opening opening(UUID id) {
        UUID orgId = org();
        mayFollow(orgId, id);
        return opening(orgId, id, true);
    }

    private Opening opening(UUID orgId, UUID id, boolean withCost) {
        Ctx ctx = ctx(orgId);
        return jdbc.query(OPENING + " AND o.id = ?", (rs, i) -> opening(rs, ctx, withCost), orgId, id).stream().findFirst()
                .orElseThrow(() -> new ResourceNotFoundException("Opening not found"));
    }

    /** What every opening row needs: the org chart, brackets and candidate counts. */
    private record Ctx(UUID orgId, Map<UUID, List<String>> paths, Map<UUID, UUID[]> units, Map<UUID, String> names,
                       Map<UUID, List<HrDtos.Bracket>> brackets, Map<UUID, Map<String, Integer>> counts,
                       Map<UUID, Integer> toReview) {}

    private Ctx ctx(UUID orgId) {
        Map<UUID, UUID[]> units = new HashMap<>();
        jdbc.query("SELECT id, parent_id, manager_employee_id FROM hr_org_unit WHERE organization_id = ? AND deleted_at IS NULL", rs -> {
            units.put(rs.getObject("id", UUID.class), new UUID[]{rs.getObject("parent_id", UUID.class), rs.getObject("manager_employee_id", UUID.class)});
        }, orgId);
        Map<UUID, String> names = new HashMap<>();
        jdbc.query("SELECT id, first_name || ' ' || last_name AS n FROM employee WHERE organization_id = ? AND deleted_at IS NULL",
                rs -> { names.put(rs.getObject("id", UUID.class), rs.getString("n")); }, orgId);
        Map<UUID, Map<String, Integer>> counts = new HashMap<>();
        jdbc.query("SELECT opening_id, stage, count(*) AS n FROM hr_candidate WHERE organization_id = ? AND deleted_at IS NULL GROUP BY 1, 2",
                rs -> { counts.computeIfAbsent(rs.getObject("opening_id", UUID.class), k -> new LinkedHashMap<>()).put(rs.getString("stage"), rs.getInt("n")); },
                orgId);
        Map<UUID, Integer> toReview = new HashMap<>();
        jdbc.query("SELECT opening_id, count(*) AS n FROM hr_candidate WHERE organization_id = ? AND deleted_at IS NULL AND purged_at IS NULL"
                        + " AND applied_at IS NOT NULL AND stage = 'RECEIVED' GROUP BY 1",
                rs -> { toReview.put(rs.getObject("opening_id", UUID.class), rs.getInt("n")); }, orgId);
        return new Ctx(orgId, hr.unitPaths(orgId), units, names, hr.brackets(orgId), counts, toReview);
    }

    /** The unit's manager, or the nearest parent unit's. */
    private static UUID unitManager(Map<UUID, UUID[]> units, UUID unitId) {
        UUID u = unitId;
        for (int depth = 0; u != null && depth < 6; depth++) {
            UUID[] row = units.get(u);
            if (row == null) return null;
            if (row[1] != null) return row[1];
            u = row[0];
        }
        return null;
    }

    private Opening opening(ResultSet rs, Ctx ctx, boolean withCost) throws SQLException {
        UUID id = rs.getObject("id", UUID.class);
        UUID unit = rs.getObject("org_unit_id", UUID.class);
        UUID grade = rs.getObject("grade_id", UUID.class);
        BigDecimal planned = rs.getBigDecimal("planned_salary");
        HrDtos.Bracket bracket = grade == null ? null : HrService.bracketAt(ctx.brackets().getOrDefault(grade, List.of()), today());
        UUID unitManager = unitManager(ctx.units(), unit);
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String s : RecruitmentDtos.STAGES) counts.put(s, ctx.counts().getOrDefault(id, Map.of()).getOrDefault(s, 0));
        Timestamp created = rs.getTimestamp("created_at");
        Number remote = (Number) rs.getObject("remote_days");
        return new Opening(id, rs.getString("title"), unit, rs.getString("unit_name"), unit == null ? List.of() : ctx.paths().getOrDefault(unit, List.of()),
                rs.getObject("hiring_manager_id", UUID.class), rs.getString("manager_name"), unitManager,
                unitManager == null ? null : ctx.names().get(unitManager), grade, rs.getString("grade_code"), rs.getString("grade_name"),
                bracket, planned == null ? null : HrService.bracketStatus(planned, bracket), rs.getString("contract_type"),
                rs.getInt("positions"), counts.get("HIRED"), rs.getString("education"), rs.getString("experience"), rs.getString("skills"),
                rs.getString("languages"), rs.getString("description"), rs.getObject("description_file_id", UUID.class),
                rs.getString("description_file_name"), rs.getBigDecimal("weekly_hours"), rs.getString("time_basis"), rs.getString("schedule"),
                rs.getString("work_mode"), remote == null ? null : remote.intValue(), rs.getString("status"),
                rs.getObject("opened_on", LocalDate.class), rs.getObject("target_start", LocalDate.class), planned,
                rs.getObject("simulation_id", UUID.class), rs.getString("simulation_name"),
                withCost ? cost(ctx.orgId(), planned) : null, rs.getObject("closed_on", LocalDate.class), counts,
                has("HR_WRITE"), created == null ? null : created.toInstant(),
                "OPEN".equals(rs.getString("status")) ? applicationUrl(rs.getString("application_token")) : null,
                ctx.toReview().getOrDefault(id, 0));
    }

    String applicationUrl(String token) {
        return token == null ? null : frontendUrl.replaceAll("/+$", "") + "/apply/" + token;
    }

    private static final SecureRandom RANDOM = new SecureRandom();

    /** 192 random bits, as the drive's share links. */
    static String newToken() {
        byte[] bytes = new byte[24];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /** The planned salary's cost at the organization's rates (single, no dependents, no allowances); null when it can't be worked out. */
    Cost cost(UUID orgId, BigDecimal planned) {
        if (planned == null || planned.signum() <= 0) return null;
        try {
            PayrollCoreDtos.SimulationResult r = simulations.calculate(orgId, new PayrollCoreDtos.SimulationInput("GROSS_TO_NET", planned,
                    null, 0, 0, null, null, null, null, null, null, null, null, today().toString()));
            return new Cost(r.netPay(), r.employerContributions(), r.monthlyCost(), r.annualCost(), r.missing() == null ? List.of() : r.missing());
        } catch (RuntimeException e) {
            return null;
        }
    }

    @Transactional
    public Opening saveOpening(UUID id, OpeningRequest r) {
        mustWrite();
        UUID orgId = org();
        String title = required(r.title(), "Give the opening a title");
        if (r.orgUnitId() != null) exists("hr_org_unit", r.orgUnitId(), "Department not found");
        if (r.hiringManagerId() != null) {
            Integer n = jdbc.queryForObject("SELECT count(*) FROM employee WHERE organization_id = ? AND id = ? AND deleted_at IS NULL"
                    + " AND (exit_date IS NULL OR exit_date > ?)", Integer.class, orgId, r.hiringManagerId(), today());
            if (n == null || n == 0) throw new IllegalArgumentException("The hiring manager must be a current employee");
        }
        if (r.gradeId() != null) exists("hr_grade", r.gradeId(), "Grade not found");
        String contract = r.contractType() == null || r.contractType().isBlank() ? "CDI" : r.contractType().trim().toUpperCase(Locale.ROOT);
        if (!PayrollDtos.CONTRACT_TYPES.contains(contract)) throw new IllegalArgumentException("Unknown contract type: " + contract);
        int positions = r.positions() == null ? 1 : r.positions();
        if (positions < 1 || positions > 500) throw new IllegalArgumentException("Positions are between 1 and 500");
        BigDecimal hours = r.weeklyHours();
        if (hours != null && (hours.signum() <= 0 || hours.compareTo(new BigDecimal("80")) > 0)) {
            throw new IllegalArgumentException("Weekly hours are between 0 and 80");
        }
        String basis = upper(r.timeBasis(), "FULL_TIME");
        if (!RecruitmentDtos.TIME_BASES.contains(basis)) throw new IllegalArgumentException("Full-time or part-time");
        String schedule = upper(r.schedule(), "DAY");
        if (!RecruitmentDtos.SCHEDULES.contains(schedule)) throw new IllegalArgumentException("The schedule is DAY, SHIFT or NIGHT");
        String mode = upper(r.workMode(), null);
        if (mode != null && !Set.of("ONSITE", "REMOTE", "HYBRID").contains(mode)) throw new IllegalArgumentException("Unknown work mode: " + mode);
        Integer remote = "HYBRID".equals(mode) ? r.remoteDays() : null;
        if ("HYBRID".equals(mode) && (remote == null || remote < 1 || remote > 6)) {
            throw new IllegalArgumentException("A hybrid post needs 1 to 6 remote days a week");
        }
        if (r.openedOn() != null && r.targetStart() != null && r.targetStart().isBefore(r.openedOn())) {
            throw new IllegalArgumentException("The target start date cannot be before the opening date");
        }
        BigDecimal planned = r.plannedSalary() == null ? null : r.plannedSalary().setScale(2, RoundingMode.HALF_UP);
        if (planned != null && planned.signum() < 0) throw new IllegalArgumentException("The planned salary cannot be negative");
        if (r.simulationId() != null) {
            Integer n = jdbc.queryForObject("SELECT count(*) FROM payroll_simulation WHERE organization_id = ? AND id = ? AND deleted_at IS NULL",
                    Integer.class, orgId, r.simulationId());
            if (n == null || n == 0) throw new IllegalArgumentException("Simulation not found");
        }
        Object[] values = {title, r.orgUnitId(), r.hiringManagerId(), r.gradeId(), contract, positions, blank(r.education()),
                blank(r.experience()), blank(r.skills()), blank(r.languages()), blank(r.description()), hours, basis, schedule, mode, remote,
                r.openedOn(), r.targetStart(), planned, r.simulationId(), user()};
        if (id == null) {
            List<Object> args = new ArrayList<>(Arrays.asList(values));
            args.add(orgId);
            args.add(user());
            id = jdbc.queryForObject("""
                    INSERT INTO hr_opening (title, org_unit_id, hiring_manager_id, grade_id, contract_type, positions, education, experience,
                        skills, languages, description, weekly_hours, time_basis, schedule, work_mode, remote_days, opened_on, target_start,
                        planned_salary, simulation_id, updated_by, organization_id, created_by)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id
                    """, UUID.class, args.toArray());
        } else {
            String status = status(orgId, id);
            if ("CLOSED".equals(status)) throw new IllegalStateException("A closed opening is not edited: open it again first");
            int hired = hired(id);
            if (positions < hired) throw new IllegalArgumentException(hired + " people are already hired on this opening");
            List<Object> args = new ArrayList<>(Arrays.asList(values));
            args.add(orgId);
            args.add(id);
            jdbc.update("""
                    UPDATE hr_opening SET title = ?, org_unit_id = ?, hiring_manager_id = ?, grade_id = ?, contract_type = ?, positions = ?,
                        education = ?, experience = ?, skills = ?, languages = ?, description = ?, weekly_hours = ?, time_basis = ?,
                        schedule = ?, work_mode = ?, remote_days = ?, opened_on = ?, target_start = ?, planned_salary = ?,
                        simulation_id = ?, updated_by = ?, updated_at = now()
                    WHERE organization_id = ? AND id = ? AND deleted_at IS NULL
                    """, args.toArray());
            // More positions than hires again: a filled opening takes candidates again.
            if ("FILLED".equals(status) && positions > hired) {
                jdbc.update("UPDATE hr_opening SET status = 'OPEN', closed_on = NULL WHERE id = ?", id);
            }
        }
        return opening(orgId, id, true);
    }

    /**
     * DRAFT → OPEN or CLOSED; OPEN ↔ ON_HOLD; OPEN or ON_HOLD → CLOSED; CLOSED → OPEN. FILLED comes from Hire (or by hand
     * once every position is hired). Opening needs a department; a draft keeps its date of opening when it has one.
     */
    @Transactional
    public Opening setStatus(UUID id, StatusRequest r) {
        mustWrite();
        UUID orgId = org();
        String from = status(orgId, id);
        String to = upper(r == null ? null : r.status(), "");
        if (!RecruitmentDtos.OPENING_STATUSES.contains(to)) throw new IllegalArgumentException("Unknown status: " + to);
        if (to.equals(from)) return opening(orgId, id, true);
        Map<String, Object> o = jdbc.queryForMap("SELECT org_unit_id, positions FROM hr_opening WHERE id = ?", id);
        int hired = hired(id);
        int positions = ((Number) o.get("positions")).intValue();
        switch (to) {
            case "OPEN" -> {
                if (o.get("org_unit_id") == null) throw new IllegalArgumentException("Choose the department before opening the post");
                if (hired >= positions) throw new IllegalStateException("Every position is already filled: add a position first");
                jdbc.update("UPDATE hr_opening SET status = 'OPEN', opened_on = coalesce(opened_on, ?), closed_on = NULL, updated_at = now(),"
                        + " updated_by = ? WHERE id = ?", today(), user(), id);
                // Published: the opening gets its public form, unless HR closed the link by hand.
                jdbc.update("UPDATE hr_opening SET application_token = ? WHERE id = ? AND application_token IS NULL AND application_closed_at IS NULL",
                        newToken(), id);
            }
            case "ON_HOLD" -> {
                if (!"OPEN".equals(from)) throw new IllegalStateException("Only an open post is put on hold");
                jdbc.update("UPDATE hr_opening SET status = 'ON_HOLD', updated_at = now(), updated_by = ? WHERE id = ?", user(), id);
            }
            case "FILLED" -> {
                if (hired < positions) throw new IllegalStateException("Hire someone for every position first (" + hired + " of " + positions + ")");
                jdbc.update("UPDATE hr_opening SET status = 'FILLED', closed_on = ?, updated_at = now(), updated_by = ? WHERE id = ?", today(), user(), id);
            }
            case "CLOSED" -> jdbc.update("UPDATE hr_opening SET status = 'CLOSED', closed_on = ?, updated_at = now(), updated_by = ? WHERE id = ?",
                    today(), user(), id);
            default -> throw new IllegalStateException("An opening does not go back to draft");
        }
        return opening(orgId, id, true);
    }

    /** Only a draft, or an opening with no candidate, is deleted; others are closed. */
    @Transactional
    public void deleteOpening(UUID id) {
        mustWrite();
        UUID orgId = org();
        String status = status(orgId, id);
        Integer n = jdbc.queryForObject("SELECT count(*) FROM hr_candidate WHERE opening_id = ? AND deleted_at IS NULL", Integer.class, id);
        if (!"DRAFT".equals(status) && n != null && n > 0) throw new IllegalStateException("This opening has candidates: close it instead");
        UUID file = jdbc.queryForObject("SELECT description_file_id FROM hr_opening WHERE id = ?", UUID.class, id);
        jdbc.update("UPDATE hr_opening SET deleted_at = now(), description_file_id = NULL WHERE id = ?", id);
        if (file != null) files.delete(file);
    }

    String status(UUID orgId, UUID id) {
        return jdbc.queryForList("SELECT status FROM hr_opening WHERE organization_id = ? AND id = ? AND deleted_at IS NULL", String.class, orgId, id)
                .stream().findFirst().orElseThrow(() -> new ResourceNotFoundException("Opening not found"));
    }

    private int hired(UUID openingId) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM hr_candidate WHERE opening_id = ? AND stage = 'HIRED' AND deleted_at IS NULL",
                Integer.class, openingId);
        return n == null ? 0 : n;
    }

    // ── Files: the job description and the CVs, in the opening's drive folder ──

    @Transactional
    public Opening uploadDescription(UUID id, MultipartFile file) {
        mustWrite();
        UUID orgId = org();
        status(orgId, id);
        StoredFile stored = store(orgId, id, file, "Fiche de poste");
        UUID old = jdbc.queryForObject("SELECT description_file_id FROM hr_opening WHERE id = ?", UUID.class, id);
        jdbc.update("UPDATE hr_opening SET description_file_id = ?, updated_at = now() WHERE id = ?", stored.getId(), id);
        if (old != null) files.delete(old);
        return opening(orgId, id, true);
    }

    @Transactional
    public Opening deleteDescription(UUID id) {
        mustWrite();
        UUID orgId = org();
        status(orgId, id);
        UUID old = jdbc.queryForObject("SELECT description_file_id FROM hr_opening WHERE id = ?", UUID.class, id);
        jdbc.update("UPDATE hr_opening SET description_file_id = NULL, updated_at = now() WHERE id = ?", id);
        if (old != null) files.delete(old);
        return opening(orgId, id, true);
    }

    public Map.Entry<StoredFile, Resource> description(UUID id) {
        UUID orgId = org();
        mayFollow(orgId, id);
        UUID file = jdbc.queryForObject("SELECT description_file_id FROM hr_opening WHERE id = ?", UUID.class, id);
        return open(orgId, file);
    }

    private StoredFile store(UUID orgId, UUID openingId, MultipartFile file, String description) {
        if (file == null || file.isEmpty()) throw new IllegalArgumentException("Choose a file");
        if (file.getSize() > MAX_FILE) throw new IllegalArgumentException("The file is over 10 MB");
        String type = file.getContentType() == null ? "" : file.getContentType().toLowerCase(Locale.ROOT);
        if (!FILE_TYPES.contains(type)) throw new IllegalArgumentException("Keep PDFs, Word documents or images");
        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException e) {
            throw new IllegalArgumentException("The file could not be read");
        }
        return store(orgId, openingId, bytes, file.getOriginalFilename(), type, description, user());
    }

    /** by: null for a file a candidate sent. */
    StoredFile store(UUID orgId, UUID openingId, byte[] bytes, String fileName, String type, String description, UUID by) {
        String title = jdbc.queryForObject("SELECT title FROM hr_opening WHERE id = ?", String.class, openingId);
        DriveFolder folder = drive.openingFolder(orgId, openingId, title);
        StoredFile stored = files.storeBytes(orgId, bytes, fileName, type, "RECRUITMENT", openingId,
                StoredFile.Source.UPLOAD, folder.getId());
        stored.setUploadedByUserId(by);
        stored.setDescription(description);
        return fileRepository.saveAndFlush(stored); // written now: the opening and candidate rows point at it through JDBC
    }

    Map.Entry<StoredFile, Resource> open(UUID orgId, UUID fileId) {
        if (fileId == null) throw new ResourceNotFoundException("No file");
        StoredFile f = fileRepository.findByOrganizationIdAndId(orgId, fileId).orElseThrow(() -> new ResourceNotFoundException("File not found"));
        return Map.entry(f, files.open(f));
    }

    // ── Candidates ──

    private static final String CANDIDATE = """
            SELECT c.*, o.title AS opening_title, f.file_name AS cv_name, f.size_bytes AS cv_size,
                   (SELECT count(*) FROM hr_candidate_event ev WHERE ev.candidate_id = c.id AND ev.kind = 'NOTE') AS notes,
                   (SELECT count(*) FROM hr_candidate_document d WHERE d.candidate_id = c.id) AS doc_count,
                   (SELECT count(*) FROM hr_candidate_document d WHERE d.candidate_id = c.id AND d.checked_at IS NOT NULL) AS doc_checked,
                   EXISTS (SELECT 1 FROM hr_candidate t WHERE t.opening_id = c.opening_id AND t.id <> c.id AND t.deleted_at IS NULL
                           AND lower(t.email) = lower(c.email)) AS duplicate
            FROM hr_candidate c JOIN hr_opening o ON o.id = c.opening_id
            LEFT JOIN stored_file f ON f.id = c.cv_file_id
            WHERE c.organization_id = ? AND c.deleted_at IS NULL AND c.purged_at IS NULL
            """;

    public List<Candidate> candidates(UUID openingId) {
        UUID orgId = org();
        mayFollow(orgId, openingId);
        return jdbc.query(CANDIDATE + " AND c.opening_id = ? ORDER BY c.stage_changed_at DESC", (rs, i) -> candidate(rs, List.of(), List.of(), List.of()), orgId, openingId);
    }

    public Candidate candidate(UUID id) {
        UUID orgId = org();
        UUID opening = openingOf(orgId, id);
        mayFollow(orgId, opening);
        return candidate(orgId, id);
    }

    Candidate candidate(UUID orgId, UUID id) {
        List<Event> events = jdbc.query("""
                SELECT ev.*, u.display_name AS by_name FROM hr_candidate_event ev LEFT JOIN app_user u ON u.id = ev.created_by
                WHERE ev.candidate_id = ? ORDER BY ev.created_at DESC
                """, (rs, i) -> new Event(rs.getObject("id", UUID.class), rs.getString("kind"), rs.getString("from_stage"),
                rs.getString("to_stage"), rs.getString("note"), rs.getString("by_name"), rs.getTimestamp("created_at").toInstant()), id);
        List<Answer> answers = jdbc.query("SELECT label, kind, answer FROM hr_candidate_answer WHERE candidate_id = ? ORDER BY position",
                (rs, i) -> new Answer(rs.getString("label"), rs.getString("kind"), rs.getString("answer")), id);
        // Identity and bank papers: HR only. The hiring manager reads the CV and the answers.
        List<CandidateDocument> documents = !has("HR_READ") ? List.of() : jdbc.query("""
                SELECT d.*, f.file_name, f.size_bytes, u.display_name AS by_name FROM hr_candidate_document d
                LEFT JOIN stored_file f ON f.id = d.file_id LEFT JOIN app_user u ON u.id = d.checked_by
                WHERE d.candidate_id = ? ORDER BY d.position
                """, (rs, i) -> {
            Number size = (Number) rs.getObject("size_bytes");
            Timestamp checked = rs.getTimestamp("checked_at");
            return new CandidateDocument(rs.getObject("id", UUID.class), rs.getString("label"), rs.getString("kind"), rs.getString("file_name"),
                    size == null ? null : size.longValue(), checked == null ? null : checked.toInstant(), rs.getString("by_name"));
        }, id);
        return jdbc.query(CANDIDATE + " AND c.id = ?", (rs, i) -> candidate(rs, answers, documents, events), orgId, id).stream().findFirst()
                .orElseThrow(() -> new ResourceNotFoundException("Candidate not found"));
    }

    private Candidate candidate(ResultSet rs, List<Answer> answers, List<CandidateDocument> documents, List<Event> events) throws SQLException {
        Timestamp applied = rs.getTimestamp("applied_at");
        Timestamp consent = rs.getTimestamp("consent_at");
        Number size = (Number) rs.getObject("cv_size");
        Timestamp interview = rs.getTimestamp("interview_at");
        Timestamp hired = rs.getTimestamp("hired_at");
        return new Candidate(rs.getObject("id", UUID.class), rs.getObject("opening_id", UUID.class), rs.getString("opening_title"),
                rs.getString("first_name"), rs.getString("last_name"), rs.getString("email"), rs.getString("phone"), rs.getString("source"),
                rs.getObject("cv_file_id", UUID.class), rs.getString("cv_name"), size == null ? null : size.longValue(), rs.getString("stage"),
                rs.getTimestamp("stage_changed_at").toInstant(), rs.getBigDecimal("expected_salary"), rs.getBigDecimal("offered_salary"),
                interview == null ? null : interview.toInstant(), rs.getString("rejection_reason"), rs.getObject("employee_id", UUID.class),
                hired == null ? null : hired.toInstant(), rs.getInt("notes"), rs.getTimestamp("created_at").toInstant(),
                fromJson(rs.getString("profile")), applied == null ? null : applied.toInstant(), consent == null ? null : consent.toInstant(),
                applied != null && "RECEIVED".equals(rs.getString("stage")), rs.getBoolean("duplicate"), rs.getInt("doc_count"),
                rs.getInt("doc_checked"), answers, documents, events);
    }

    private Profile fromJson(String json) {
        if (json == null) return null;
        try {
            return mapper.readValue(json, Profile.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("The candidate's profile could not be read", e);
        }
    }

    /** Trimmed, without empty lines; null when nothing is left. */
    String toJson(Profile p) {
        if (p == null) return null;
        Profile clean = new Profile(blank(p.city()), blank(p.currentTitle()),
                p.experience() == null ? List.of() : p.experience().stream().filter(Objects::nonNull)
                        .map(x -> new Experience(blank(x.title()), blank(x.company()), blank(x.start()), blank(x.end()), blank(x.description())))
                        .filter(x -> x.title() != null || x.company() != null || x.description() != null).toList(),
                p.education() == null ? List.of() : p.education().stream().filter(Objects::nonNull)
                        .map(x -> new Education(blank(x.degree()), blank(x.school()), blank(x.year())))
                        .filter(x -> x.degree() != null || x.school() != null).toList(),
                words(p.languages()), words(p.skills()));
        if (clean.equals(new Profile(null, null, List.of(), List.of(), List.of(), List.of()))) return null;
        try {
            return mapper.writeValueAsString(clean);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("The candidate's profile could not be saved", e);
        }
    }

    private static List<String> words(List<String> in) {
        return in == null ? List.of() : in.stream().map(RecruitmentService::blank).filter(Objects::nonNull).distinct().toList();
    }

    UUID openingOf(UUID orgId, UUID candidateId) {
        return jdbc.queryForList("SELECT opening_id FROM hr_candidate WHERE organization_id = ? AND id = ? AND deleted_at IS NULL", UUID.class,
                orgId, candidateId).stream().findFirst().orElseThrow(() -> new ResourceNotFoundException("Candidate not found"));
    }

    @Transactional
    public Candidate addCandidate(UUID openingId, CandidateRequest r) {
        mustWrite();
        UUID orgId = org();
        String status = status(orgId, openingId);
        if (!"OPEN".equals(status) && !"ON_HOLD".equals(status)) {
            throw new IllegalStateException("Candidates are added to an open opening (this one is " + status.toLowerCase(Locale.ROOT) + ")");
        }
        Object[] v = checked(orgId, openingId, null, r);
        UUID id = jdbc.queryForObject("""
                INSERT INTO hr_candidate (first_name, last_name, email, phone, source, expected_salary, offered_salary, interview_at,
                    profile, organization_id, opening_id, created_by) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?) RETURNING id
                """, UUID.class, v[0], v[1], v[2], v[3], v[4], v[5], v[6], v[7], toJson(r.profile()), orgId, openingId, user());
        event(orgId, id, "STAGE", null, "RECEIVED", null);
        return candidate(orgId, id);
    }

    @Transactional
    public Candidate updateCandidate(UUID id, CandidateRequest r) {
        mustWrite();
        UUID orgId = org();
        UUID opening = openingOf(orgId, id);
        Object[] v = checked(orgId, opening, id, r);
        jdbc.update("""
                UPDATE hr_candidate SET first_name = ?, last_name = ?, email = ?, phone = ?, source = ?, expected_salary = ?, offered_salary = ?,
                    interview_at = ?, updated_at = now() WHERE id = ?
                """, v[0], v[1], v[2], v[3], v[4], v[5], v[6], v[7], id);
        if (r.profile() != null) jdbc.update("UPDATE hr_candidate SET profile = ?::jsonb WHERE id = ?", toJson(r.profile()), id);
        return candidate(orgId, id);
    }

    private Object[] checked(UUID orgId, UUID openingId, UUID self, CandidateRequest r) {
        String first = required(r.firstName(), "First name is required");
        String last = required(r.lastName(), "Last name is required");
        String email = blank(r.email()) == null ? null : r.email().trim().toLowerCase(Locale.ROOT);
        // Two applications through the public form may share an email: correcting one of them stays possible.
        boolean sameEmail = email != null && self != null && email.equals(jdbc.queryForList(
                "SELECT lower(email) FROM hr_candidate WHERE id = ?", String.class, self).stream().findFirst().orElse(null));
        if (email != null && !sameEmail) {
            Integer n = jdbc.queryForObject("SELECT count(*) FROM hr_candidate WHERE opening_id = ? AND lower(email) = ? AND deleted_at IS NULL"
                    + (self == null ? "" : " AND id <> '" + self + "'"), Integer.class, openingId, email);
            if (n != null && n > 0) throw new IllegalStateException("This person already applied to this opening");
        }
        BigDecimal expected = money(r.expectedSalary(), "expected salary");
        BigDecimal offered = money(r.offeredSalary(), "salary offered");
        return new Object[]{first, last, email, blank(r.phone()), blank(r.source()), expected, offered,
                r.interviewAt() == null ? null : Timestamp.from(r.interviewAt())};
    }

    /** Moves a candidate along the pipeline (HR or the hiring manager). HIRED only through Hire; a hire is not moved. */
    @Transactional
    public Candidate setStage(UUID id, StageRequest r) {
        UUID orgId = org();
        UUID opening = openingOf(orgId, id);
        mayFollow(orgId, opening);
        String to = upper(r == null ? null : r.stage(), "");
        if (!RecruitmentDtos.STAGES.contains(to)) throw new IllegalArgumentException("Unknown stage: " + to);
        if ("HIRED".equals(to)) throw new IllegalArgumentException("Use Hire: it creates the employee");
        String from = jdbc.queryForObject("SELECT stage FROM hr_candidate WHERE id = ?", String.class, id);
        if ("HIRED".equals(from)) throw new IllegalStateException("This candidate is hired: the employee record follows them now");
        if (to.equals(from)) return candidate(orgId, id);
        String reason = "REJECTED".equals(to) ? blank(r.reason()) : null;
        jdbc.update("UPDATE hr_candidate SET stage = ?, stage_changed_at = now(), rejection_reason = ?, updated_at = now() WHERE id = ?",
                to, reason, id);
        event(orgId, id, "STAGE", from, to, reason);
        return candidate(orgId, id);
    }

    @Transactional
    public Candidate addNote(UUID id, NoteRequest r) {
        UUID orgId = org();
        UUID opening = openingOf(orgId, id);
        mayFollow(orgId, opening);
        String note = required(r == null ? null : r.note(), "Write the note");
        event(orgId, id, "NOTE", null, null, note);
        return candidate(orgId, id);
    }

    void event(UUID orgId, UUID candidateId, String kind, String from, String to, String note) {
        jdbc.update("INSERT INTO hr_candidate_event (organization_id, candidate_id, kind, from_stage, to_stage, note, created_by)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?)", orgId, candidateId, kind, from, to, note, user());
    }

    @Transactional
    public Candidate uploadCv(UUID id, MultipartFile file) {
        mustWrite();
        UUID orgId = org();
        UUID opening = openingOf(orgId, id);
        Map<String, Object> c = jdbc.queryForMap("SELECT first_name, last_name, stage, cv_file_id FROM hr_candidate WHERE id = ?", id);
        StoredFile stored = store(orgId, opening, file, "CV " + c.get("first_name") + " " + c.get("last_name"));
        jdbc.update("UPDATE hr_candidate SET cv_file_id = ?, updated_at = now() WHERE id = ?", stored.getId(), id);
        // Once hired, the old file is one of the employee's documents: it stays there.
        if (c.get("cv_file_id") != null && !"HIRED".equals(c.get("stage"))) files.delete((UUID) c.get("cv_file_id"));
        return candidate(orgId, id);
    }

    public Map.Entry<StoredFile, Resource> cv(UUID id) {
        UUID orgId = org();
        UUID opening = openingOf(orgId, id);
        mayFollow(orgId, opening);
        UUID file = jdbc.queryForObject("SELECT cv_file_id FROM hr_candidate WHERE id = ?", UUID.class, id);
        return open(orgId, file);
    }

    /** Removes a candidate who was not hired, with their CV, documents and answers (personal data is not kept without a reason). */
    @Transactional
    public void deleteCandidate(UUID id) {
        mustWrite();
        UUID orgId = org();
        openingOf(orgId, id);
        Map<String, Object> c = jdbc.queryForMap("SELECT stage, cv_file_id FROM hr_candidate WHERE id = ?", id);
        if ("HIRED".equals(c.get("stage"))) throw new IllegalStateException("A hired candidate stays: the employee record points at it");
        jdbc.update("UPDATE hr_candidate SET deleted_at = now(), cv_file_id = NULL, email = NULL, phone = NULL, profile = NULL WHERE id = ?", id);
        List<UUID> gone = clearIntake(id);
        if (c.get("cv_file_id") != null) gone.add((UUID) c.get("cv_file_id"));
        deleteFilesAfterCommit(gone);
    }

    /** Removes what the candidate answered and sent; returns their documents' files, to delete once this is committed. */
    private List<UUID> clearIntake(UUID candidateId) {
        List<UUID> gone = new ArrayList<>(jdbc.queryForList(
                "SELECT file_id FROM hr_candidate_document WHERE candidate_id = ? AND file_id IS NOT NULL", UUID.class, candidateId));
        jdbc.update("DELETE FROM hr_candidate_document WHERE candidate_id = ?", candidateId);
        jdbc.update("DELETE FROM hr_candidate_answer WHERE candidate_id = ?", candidateId);
        return gone;
    }

    // ── Retention (step 7): personal data of candidates not hired is purged after the organization's period ──

    static final String RETENTION = "CANDIDATE_RETENTION_MONTHS";

    /** Last activity: the latest of the candidate's changes, notes and the opening's closing. */
    private static final String DUE = """
            SELECT c.id, c.first_name, c.last_name, c.stage, c.deleted_at IS NOT NULL AS deleted, c.cv_file_id, o.title,
                   GREATEST(c.updated_at::date, c.stage_changed_at::date, COALESCE(o.closed_on, DATE '1900-01-01'),
                            COALESCE((SELECT max(ev.created_at)::date FROM hr_candidate_event ev WHERE ev.candidate_id = c.id),
                                     DATE '1900-01-01')) AS last_activity
            FROM hr_candidate c JOIN hr_opening o ON o.id = c.opening_id
            WHERE c.organization_id = ? AND c.purged_at IS NULL AND c.stage <> 'HIRED'
              AND (c.deleted_at IS NOT NULL OR c.stage = 'REJECTED' OR o.status IN ('FILLED', 'CLOSED') OR o.deleted_at IS NOT NULL)
            """;

    /** The organization's period in months, or null while it has none. */
    BigDecimal retentionMonths(UUID orgId) {
        return parameters.at(orgId, today()).optional(RETENTION);
    }

    /** The candidates due for purge, oldest first; none while no period is set. */
    List<RetentionCandidate> due(UUID orgId, BigDecimal months) {
        if (months == null) return List.of();
        LocalDate cutoff = cutoff(months);
        return jdbc.query("SELECT * FROM (" + DUE + ") x WHERE last_activity < ? ORDER BY last_activity, last_name", (rs, i) ->
                new RetentionCandidate(rs.getObject("id", UUID.class), rs.getString("first_name") + " " + rs.getString("last_name"),
                        rs.getString("title"), rs.getString("stage"), rs.getBoolean("deleted"), rs.getObject("cv_file_id") != null,
                        rs.getObject("last_activity", LocalDate.class)), orgId, cutoff);
    }

    private static LocalDate cutoff(BigDecimal months) {
        return today().minusMonths(months.setScale(0, RoundingMode.DOWN).longValueExact());
    }

    /** GET /recruitment/retention (HR): the period, its source, and who would be purged now. */
    public Retention retention() {
        if (!has("HR_READ")) throw new AccessDeniedException("Only HR can see this");
        UUID orgId = org();
        BigDecimal months = retentionMonths(orgId);
        PayrollDtos.Parameter p = parameters.sheet(today()).parameters().stream().filter(x -> x.code().equals(RETENTION)).findFirst().orElse(null);
        Integer purged = jdbc.queryForObject("SELECT count(*) FROM hr_candidate WHERE organization_id = ? AND purged_at IS NOT NULL",
                Integer.class, orgId);
        return new Retention(months, p == null ? null : p.status(), p == null ? null : p.sourceRef(), p == null ? null : p.sourceUrl(),
                months == null ? null : cutoff(months), purged == null ? 0 : purged, due(orgId, months));
    }

    /**
     * POST /recruitment/retention/purge (HR): anonymises the candidates due. Name, contact, source, salaries, interview and
     * rejection reason are cleared, the CV, documents and answers are deleted and the notes removed; the anonymous row stays so the stage
     * counts are still right. Refused while the organization has no period.
     */
    @Transactional
    public PurgeResult purge() {
        mustWrite();
        UUID orgId = org();
        BigDecimal months = retentionMonths(orgId);
        if (months == null) throw new IllegalStateException("Set the retention period first (Payroll → Settings, CANDIDATE_RETENTION_MONTHS)");
        List<RetentionCandidate> due = due(orgId, months);
        int removed = anonymise(due, user());
        return new PurgeResult(due.size(), removed, retention());
    }

    /**
     * The nightly part (see {@link CandidateRetentionJob}): the rejected candidates of the current organization whose period
     * has passed. Those left on a filled or closed opening without being rejected wait for HR's own purge. Returns how many.
     */
    @Transactional
    public int purgeRejected() {
        UUID orgId = org();
        BigDecimal months = retentionMonths(orgId);
        // Under a month would delete candidates the day after they were rejected: left to HR's own purge.
        if (months == null || months.compareTo(BigDecimal.ONE) < 0) return 0;
        List<RetentionCandidate> due = due(orgId, months).stream().filter(c -> "REJECTED".equals(c.stage())).toList();
        anonymise(due, null);
        return due.size();
    }

    /** Returns how many files go with them. */
    private int anonymise(List<RetentionCandidate> due, UUID by) {
        List<UUID> gone = new ArrayList<>();
        for (RetentionCandidate c : due) {
            UUID cv = jdbc.queryForObject("SELECT cv_file_id FROM hr_candidate WHERE id = ?", UUID.class, c.id());
            jdbc.update("""
                    UPDATE hr_candidate SET first_name = 'Candidat', last_name = 'anonymisé', email = NULL, phone = NULL, source = NULL,
                        cv_file_id = NULL, expected_salary = NULL, offered_salary = NULL, interview_at = NULL, rejection_reason = NULL,
                        profile = NULL, purged_at = now(), purged_by = ?, updated_at = now()
                    WHERE id = ?
                    """, by, c.id());
            jdbc.update("DELETE FROM hr_candidate_event WHERE candidate_id = ? AND kind = 'NOTE'", c.id());
            jdbc.update("UPDATE hr_candidate_event SET note = NULL WHERE candidate_id = ?", c.id());
            gone.addAll(clearIntake(c.id()));
            if (cv != null) gone.add(cv);
        }
        deleteFilesAfterCommit(gone);
        return gone.size();
    }

    /**
     * The stored files go once the rows no longer point at them: deleted before the commit, a later failure would roll the
     * rows back onto files already gone. A file that cannot be deleted afterwards is only logged (the row is already clean).
     */
    private void deleteFilesAfterCommit(List<UUID> ids) {
        if (ids.isEmpty()) return;
        // In a transaction of its own: after the commit, work joining the finished one is never written.
        TransactionTemplate own = new TransactionTemplate(transactions);
        own.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        Runnable run = () -> ids.forEach(f -> {
            try {
                own.executeWithoutResult(t -> files.delete(f));
            } catch (RuntimeException e) {
                log.warn("Candidate file {} could not be deleted: {}", f, e.getMessage());
            }
        });
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            run.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                run.run();
            }
        });
    }

    // ── Hire ──

    /**
     * Creates the employee from the opening (title, department, grade, contract, hours, work mode) and the candidate (name,
     * contact, salary offered). The manager comes from the department in Hierarchies. The candidate becomes HIRED; when
     * every position is hired, the opening is FILLED. The education on the candidate becomes their qualifications. The
     * account invitation, if asked, is sent afterwards (see the controller): it is not part of this transaction.
     */
    @Transactional
    public HireResult hire(UUID id, HireRequest r) {
        mustWrite();
        UUID orgId = org();
        UUID openingId = openingOf(orgId, id);
        // Two people pressing Hire together: the second waits, then sees the first one's hire.
        jdbc.queryForList("SELECT id FROM hr_opening WHERE id = ? FOR UPDATE", UUID.class, openingId);
        jdbc.queryForList("SELECT id FROM hr_candidate WHERE id = ? FOR UPDATE", UUID.class, id);
        Map<String, Object> c = jdbc.queryForMap("SELECT * FROM hr_candidate WHERE id = ?", id);
        String stage = (String) c.get("stage");
        if ("HIRED".equals(stage)) throw new IllegalStateException("This candidate is already hired");
        if ("REJECTED".equals(stage)) throw new IllegalStateException("This candidate was rejected: move them back to a stage first");
        Opening o = opening(orgId, openingId, false);
        if (!"OPEN".equals(o.status())) throw new IllegalStateException("Hire from an open opening (this one is " + o.status().toLowerCase(Locale.ROOT) + ")");
        if (o.hired() >= o.positions()) throw new IllegalStateException("Every position of this opening is filled");
        if (r == null || r.hireDate() == null) throw new IllegalArgumentException("Give the hire date");
        BigDecimal salary = r.salary() != null ? r.salary() : c.get("offered_salary") != null ? (BigDecimal) c.get("offered_salary") : o.plannedSalary();
        if (salary == null || salary.signum() <= 0) throw new IllegalArgumentException("Give the monthly salary");
        Profile known = fromJson(c.get("profile") == null ? null : c.get("profile").toString());
        HrDtos.ProfileRequest profile = new HrDtos.ProfileRequest(known == null ? null : known.city(), null, null, o.weeklyHours(), null, null, o.gradeId(), o.orgUnitId(),
                o.workMode(), o.remoteDays(), null, null, blank(r.bracketReason()), "Recrutement : " + o.title(), o.timeBasis(), o.schedule());
        PayrollDtos.EmployeeRequest req = new PayrollDtos.EmployeeRequest((String) c.get("first_name"), (String) c.get("last_name"),
                blank(r.cin()), null, o.title(), o.orgUnitName(), o.contractType(), r.hireDate(), null, salary, null,
                (String) c.get("email"), (String) c.get("phone"), "Recruté sur l'offre « " + o.title() + " »", 0, null, null, null,
                null, null, null, null, null, profile);
        PayrollDtos.Employee e = employees.save(null, req);
        jdbc.update("UPDATE hr_candidate SET stage = 'HIRED', stage_changed_at = now(), employee_id = ?, hired_at = now(), rejection_reason = NULL,"
                + " updated_at = now() WHERE id = ?", e.id(), id);
        carryDocuments(orgId, id, (UUID) c.get("cv_file_id"), e.id(), e.firstName() + " " + e.lastName());
        qualifications.carry(orgId, e.id(), known == null ? null : known.education());
        event(orgId, id, "STAGE", stage, "HIRED", null);
        String openingStatus = o.status();
        if (o.hired() + 1 >= o.positions()) {
            jdbc.update("UPDATE hr_opening SET status = 'FILLED', closed_on = ?, updated_at = now() WHERE id = ?", today(), openingId);
            openingStatus = "FILLED";
        }
        return new HireResult(candidate(orgId, id), e.id(), e.firstName() + " " + e.lastName(), openingStatus, false, null);
    }

    /** The CV and the documents sent become the employee's: same files, moved to their folder and listed in their documents. */
    private void carryDocuments(UUID orgId, UUID candidateId, UUID cv, UUID employeeId, String employeeName) {
        record Carried(UUID file, String kind, String title) {}
        List<Carried> all = new ArrayList<>(jdbc.query(
                "SELECT file_id, kind, label FROM hr_candidate_document WHERE candidate_id = ? AND file_id IS NOT NULL ORDER BY position",
                (rs, i) -> new Carried(rs.getObject("file_id", UUID.class), rs.getString("kind"), rs.getString("label")), candidateId));
        if (cv != null) all.add(new Carried(cv, "OTHER", "CV"));
        if (all.isEmpty()) return;
        UUID folder = drive.employeeFolder(orgId, employeeId, employeeName).getId();
        for (Carried d : all) {
            jdbc.update("UPDATE stored_file SET owner_entity_type = 'EMPLOYEE', owner_entity_id = ?, folder_id = ?, description = ?"
                    + " WHERE organization_id = ? AND id = ?", employeeId, folder, d.title(), orgId, d.file());
            jdbc.update("INSERT INTO hr_document (organization_id, employee_id, file_id, kind, title, uploaded_by) VALUES (?, ?, ?, ?, ?, ?)",
                    orgId, employeeId, d.file(), d.kind(), d.title(), user());
        }
    }

    // ── Helpers ──

    private void exists(String table, UUID id, String message) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE organization_id = ? AND id = ? AND deleted_at IS NULL",
                Integer.class, org(), id);
        if (n == null || n == 0) throw new IllegalArgumentException(message);
    }

    private static BigDecimal money(BigDecimal v, String what) {
        if (v == null) return null;
        if (v.signum() < 0) throw new IllegalArgumentException("The " + what + " cannot be negative");
        return v.setScale(2, RoundingMode.HALF_UP);
    }

    static String upper(String s, String fallback) {
        return s == null || s.isBlank() ? fallback : s.trim().toUpperCase(Locale.ROOT);
    }

    static String required(String s, String message) {
        String v = blank(s);
        if (v == null) throw new IllegalArgumentException(message);
        return v;
    }

    static String blank(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
