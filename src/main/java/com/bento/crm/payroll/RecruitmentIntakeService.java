package com.bento.crm.payroll;

import com.bento.crm.common.context.TenantContext;
import com.bento.crm.common.exception.ResourceNotFoundException;
import com.bento.crm.file.model.StoredFile;
import com.bento.crm.file.service.FileStorageService;
import com.bento.crm.payroll.RecruitmentDtos.*;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.Resource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.*;

/**
 * How candidates come in without HR retyping them: a CV read and confirmed, or the public form of an opening. The form is
 * open to anyone with its link, so everything it receives is checked again here, whatever the page already checked.
 */
@Service
@RequiredArgsConstructor
public class RecruitmentIntakeService {

    /** The CV and up to nine documents. */
    static final int MAX_FILES = 10;
    static final int MAX_FILE_MB = 10;
    /** Under the server's own limit for one request (20 MB), with room for the text. */
    static final int MAX_TOTAL_MB = 18;
    private static final long MB = 1024L * 1024;
    private static final String CV = "cv";
    private static final String DOCUMENT = "document-";

    private final JdbcTemplate jdbc;
    private final RecruitmentService recruitment;
    private final CvReader reader;
    private final FileStorageService files;
    private final ObjectMapper mapper;
    private final PlatformTransactionManager transactions;

    private static UUID org() {
        return TenantContext.getCurrentOrganizationId();
    }

    // ── Reading a CV: a proposal, nothing is stored ──

    public CvReading readCv(MultipartFile file) {
        RecruitmentService.mustWrite();
        if (file == null || file.isEmpty()) throw new IllegalArgumentException("Choose a file");
        if (file.getSize() > RecruitmentService.MAX_FILE) throw new IllegalArgumentException("The file is over 10 MB");
        return reader.read(org(), bytes(file), file.getContentType(), file.getOriginalFilename());
    }

    /** The CV already attached to a candidate, for example one who applied through the public form. */
    public CvReading readCv(UUID candidateId) {
        RecruitmentService.mustWrite();
        UUID orgId = org();
        recruitment.openingOf(orgId, candidateId);
        StoredFile cv = recruitment.open(orgId, jdbc.queryForObject("SELECT cv_file_id FROM hr_candidate WHERE id = ?", UUID.class, candidateId)).getKey();
        return reader.read(orgId, files.readAll(cv), cv.getContentType(), cv.getFileName());
    }

    // ── The form HR sets up on an opening ──

    public ApplicationForm form(UUID openingId) {
        if (!RecruitmentService.has("HR_READ")) throw new AccessDeniedException("Only HR sets up the application form");
        UUID orgId = org();
        String status = recruitment.status(orgId, openingId);
        Map<String, Object> o = jdbc.queryForMap("SELECT application_token, application_closed_at FROM hr_opening WHERE id = ?", openingId);
        return new ApplicationForm("OPEN".equals(status) ? recruitment.applicationUrl((String) o.get("application_token")) : null,
                o.get("application_closed_at") != null, questions(openingId), proofs(openingId));
    }

    private List<Question> questions(UUID openingId) {
        return jdbc.query("SELECT * FROM hr_opening_question WHERE opening_id = ? ORDER BY position", (rs, i) -> new Question(
                rs.getObject("id", UUID.class), rs.getString("label"), rs.getString("kind"), options(rs.getString("options")),
                rs.getBoolean("required")), openingId);
    }

    private List<ProofDocument> proofs(UUID openingId) {
        return jdbc.query("SELECT * FROM hr_opening_document WHERE opening_id = ? ORDER BY position", (rs, i) -> new ProofDocument(
                rs.getObject("id", UUID.class), rs.getString("label"), rs.getString("kind"), rs.getBoolean("required")), openingId);
    }

    private List<String> options(String json) {
        if (json == null) return List.of();
        try {
            return mapper.readValue(json, new TypeReference<>() {});
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("The question's choices could not be read", e);
        }
    }

    /**
     * Replaces the questions and documents. Applications already received keep the questions they answered. A form opened
     * before the change and sent after it is refused where a new answer or document is required.
     */
    @Transactional
    public ApplicationForm saveForm(UUID openingId, ApplicationFormRequest r) {
        RecruitmentService.mustWrite();
        UUID orgId = org();
        recruitment.status(orgId, openingId);
        List<Question> questions = r.questions() == null ? List.of() : r.questions();
        List<ProofDocument> proofs = r.documents() == null ? List.of() : r.documents();
        // A line that was already there keeps its id, so a candidate filling the form meanwhile can still send it.
        Set<UUID> before = new HashSet<>(jdbc.queryForList("SELECT id FROM hr_opening_question WHERE opening_id = ?", UUID.class, openingId));
        before.addAll(jdbc.queryForList("SELECT id FROM hr_opening_document WHERE opening_id = ?", UUID.class, openingId));
        jdbc.update("DELETE FROM hr_opening_question WHERE opening_id = ?", openingId);
        jdbc.update("DELETE FROM hr_opening_document WHERE opening_id = ?", openingId);
        int position = 0;
        for (Question q : questions) {
            String label = RecruitmentService.required(q.label(), "Write every question");
            String kind = RecruitmentService.upper(q.kind(), "TEXT");
            if (!RecruitmentDtos.QUESTION_KINDS.contains(kind)) throw new IllegalArgumentException("Unknown kind of question: " + kind);
            List<String> options = !"CHOICE".equals(kind) || q.options() == null ? List.of()
                    : q.options().stream().map(RecruitmentService::blank).filter(Objects::nonNull).distinct().toList();
            if ("CHOICE".equals(kind) && options.size() < 2) throw new IllegalArgumentException("Give at least two choices: " + label);
            jdbc.update("INSERT INTO hr_opening_question (id, organization_id, opening_id, position, label, kind, options, required)"
                            + " VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, ?)", keep(before, q.id()), orgId, openingId, position++, label, kind,
                    options.isEmpty() ? null : json(options), q.required());
        }
        position = 0;
        for (ProofDocument d : proofs) {
            String label = RecruitmentService.required(d.label(), "Name every document");
            String kind = RecruitmentService.upper(d.kind(), "OTHER");
            if (!RecruitmentDtos.PROOF_KINDS.contains(kind)) throw new IllegalArgumentException("Unknown kind of document: " + kind);
            jdbc.update("INSERT INTO hr_opening_document (id, organization_id, opening_id, position, label, kind, required)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?)", keep(before, d.id()), orgId, openingId, position++, label, kind, d.required());
        }
        return form(openingId);
    }

    /** Each id is used once, and only if this opening already had it. */
    private static UUID keep(Set<UUID> before, UUID id) {
        return id != null && before.remove(id) ? id : UUID.randomUUID();
    }

    private String json(Object o) {
        try {
            return mapper.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A new link; the one before, if any, stops working. */
    @Transactional
    public ApplicationForm newLink(UUID openingId) {
        RecruitmentService.mustWrite();
        if (!"OPEN".equals(recruitment.status(org(), openingId))) throw new IllegalStateException("Open the post first: only an open post takes applications");
        jdbc.update("UPDATE hr_opening SET application_token = ?, application_closed_at = NULL, updated_at = now() WHERE id = ?",
                RecruitmentService.newToken(), openingId);
        return form(openingId);
    }

    @Transactional
    public ApplicationForm closeLink(UUID openingId) {
        RecruitmentService.mustWrite();
        recruitment.status(org(), openingId);
        jdbc.update("UPDATE hr_opening SET application_token = NULL, application_closed_at = now(), updated_at = now() WHERE id = ?", openingId);
        return form(openingId);
    }

    // ── The consent notice ──

    public Consent consent() {
        if (!RecruitmentService.has("HR_READ")) throw new AccessDeniedException("Only HR can see this");
        return consent(org());
    }

    private Consent consent(UUID orgId) {
        Map<String, Object> own = jdbc.queryForList("SELECT consent_en AS en, consent_fr AS fr, consent_ar AS ar FROM hr_recruitment_settings"
                + " WHERE organization_id = ?", orgId).stream().findFirst().orElse(Map.of());
        List<String> custom = new ArrayList<>();
        Map<String, String> text = new HashMap<>();
        for (String lang : List.of("en", "fr", "ar")) {
            String mine = (String) own.get(lang);
            if (mine != null) custom.add(lang);
            text.put(lang, mine != null ? mine : ConsentTexts.DEFAULTS.get(lang));
        }
        return new Consent(text.get("en"), text.get("fr"), text.get("ar"), custom);
    }

    @Transactional
    public Consent saveConsent(ConsentRequest r) {
        RecruitmentService.mustWrite();
        jdbc.update("""
                INSERT INTO hr_recruitment_settings (organization_id, consent_en, consent_fr, consent_ar, updated_by) VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (organization_id) DO UPDATE SET consent_en = EXCLUDED.consent_en, consent_fr = EXCLUDED.consent_fr,
                    consent_ar = EXCLUDED.consent_ar, updated_by = EXCLUDED.updated_by, updated_at = now()
                """, org(), own("en", r.en()), own("fr", r.fr()), own("ar", r.ar()), PayrollParameterService.currentUser());
        return consent(org());
    }

    /** The default text saved as it is stays the default. */
    private static String own(String lang, String text) {
        String t = RecruitmentService.blank(text);
        return t == null || t.equals(ConsentTexts.DEFAULTS.get(lang)) ? null : t;
    }

    // ── What candidates sent ──

    @Transactional
    public Candidate check(UUID candidateId, UUID documentId, boolean checked) {
        RecruitmentService.mustWrite();
        UUID orgId = org();
        recruitment.openingOf(orgId, candidateId);
        int n = jdbc.update("UPDATE hr_candidate_document SET checked_at = CASE WHEN ? THEN now() END, checked_by = ?"
                        + " WHERE organization_id = ? AND candidate_id = ? AND id = ?", checked,
                checked ? PayrollParameterService.currentUser() : null, orgId, candidateId, documentId);
        if (n == 0) throw new ResourceNotFoundException("Document not found");
        return recruitment.candidate(orgId, candidateId);
    }

    public Map.Entry<StoredFile, Resource> document(UUID candidateId, UUID documentId) {
        if (!RecruitmentService.has("HR_READ")) throw new AccessDeniedException("Only HR opens a candidate's documents");
        UUID orgId = org();
        recruitment.openingOf(orgId, candidateId);
        UUID file = jdbc.queryForList("SELECT file_id FROM hr_candidate_document WHERE organization_id = ? AND candidate_id = ? AND id = ?"
                + " AND file_id IS NOT NULL", UUID.class, orgId, candidateId, documentId).stream().findFirst().orElse(null);
        return recruitment.open(orgId, file);
    }

    // ── The public side: the link is the only credential ──

    private record Target(UUID orgId, UUID openingId) {}

    /** Unknown, closed, on hold or filled: the same answer, so a link tells nothing. */
    private Target target(String token) {
        if (token == null || !token.matches("[A-Za-z0-9_-]{20,64}")) throw closed();
        return jdbc.query("SELECT organization_id, id FROM hr_opening WHERE application_token = ? AND status = 'OPEN' AND deleted_at IS NULL",
                (rs, i) -> new Target(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)), token).stream().findFirst().orElseThrow(RecruitmentIntakeService::closed);
    }

    private static ResourceNotFoundException closed() {
        return new ResourceNotFoundException("This application form is closed");
    }

    public PublicOpening publicOpening(String token) {
        Target t = target(token);
        return jdbc.queryForObject("SELECT * FROM hr_opening WHERE id = ?", (rs, i) -> new PublicOpening(rs.getString("title"),
                rs.getString("description"), rs.getString("education"), rs.getString("experience"), rs.getString("skills"),
                rs.getString("languages"), rs.getString("contract_type"), rs.getString("time_basis"), rs.getString("work_mode"),
                questions(t.openingId()), proofs(t.openingId()), consent(t.orgId()), MAX_FILE_MB, MAX_TOTAL_MB), t.openingId());
    }

    private record Received(byte[] content, String name, String type) {}

    /** Everything is checked before anything is stored. Nothing about the opening's other candidates is ever said back. */
    public void apply(String token, Application a, Map<String, List<MultipartFile>> parts) {
        Target t = target(token);
        if (a == null) throw new IllegalArgumentException("The application is empty");
        if (!a.consent()) throw new IllegalArgumentException("Accept the notice about your data to apply");
        String language = a.language() == null ? "fr" : a.language().trim().toLowerCase(Locale.ROOT);
        if (!Set.of("en", "fr", "ar").contains(language)) language = "fr";
        List<Question> questions = questions(t.openingId());
        List<ProofDocument> proofs = proofs(t.openingId());
        Map<UUID, String> answers = answers(questions, a.answers() == null ? Map.of() : a.answers());
        Map<String, Received> received = files(proofs, parts);
        Consent consent = consent(t.orgId());
        String accepted = switch (language) { case "en" -> consent.en(); case "ar" -> consent.ar(); default -> consent.fr(); };

        // The visitor may be signed in to Bento, even with another organization: the opening's own is the one written to.
        UUID previous = TenantContext.currentOrganizationIdOrNull();
        TenantContext.setCurrentOrganizationId(t.orgId());
        String lang = language;
        try {
            new TransactionTemplate(transactions).executeWithoutResult(tx -> save(t, a, lang, accepted, questions, answers, proofs, received));
        } finally {
            if (previous == null) TenantContext.clear(); else TenantContext.setCurrentOrganizationId(previous);
        }
    }

    private void save(Target t, Application a, String language, String consent, List<Question> questions, Map<UUID, String> answers,
                      List<ProofDocument> proofs, Map<String, Received> received) {
        String first = text(a.firstName()), last = text(a.lastName());
        String profile = recruitment.toJson(new Profile(text(a.city()), null, null, null, null, null));
        // The same email may already be on this opening: HR sees it marked, the visitor is not told.
        UUID id = jdbc.queryForObject("""
                INSERT INTO hr_candidate (organization_id, opening_id, first_name, last_name, email, phone, profile, applied_at, consent_at,
                    consent_language, consent_text) VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, now(), now(), ?, ?) RETURNING id
                """, UUID.class, t.orgId(), t.openingId(), first, last, a.email().trim().toLowerCase(Locale.ROOT), text(a.phone()), profile,
                language, consent);
        jdbc.update("INSERT INTO hr_candidate_event (organization_id, candidate_id, kind, to_stage) VALUES (?, ?, 'STAGE', 'RECEIVED')", t.orgId(), id);
        int position = 0;
        for (Question q : questions) {
            String answer = answers.get(q.id());
            if (answer != null) {
                jdbc.update("INSERT INTO hr_candidate_answer (organization_id, candidate_id, position, label, kind, answer) VALUES (?, ?, ?, ?, ?, ?)",
                        t.orgId(), id, position++, q.label(), q.kind(), answer);
            }
        }
        String name = first + " " + last;
        jdbc.update("UPDATE hr_candidate SET cv_file_id = ? WHERE id = ?", store(t, received.get(CV), "CV " + name), id);
        position = 0;
        for (ProofDocument d : proofs) {
            Received f = received.get(DOCUMENT + d.id());
            if (f != null) {
                jdbc.update("INSERT INTO hr_candidate_document (organization_id, candidate_id, position, label, kind, file_id) VALUES (?, ?, ?, ?, ?, ?)",
                        t.orgId(), id, position++, d.label(), d.kind(), store(t, f, d.label() + " " + name));
            }
        }
    }

    private UUID store(Target t, Received f, String description) {
        return recruitment.store(t.orgId(), t.openingId(), f.content(), f.name(), f.type(), description, null).getId();
    }

    private static Map<UUID, String> answers(List<Question> questions, Map<UUID, String> given) {
        Map<UUID, String> out = new HashMap<>();
        for (Question q : questions) {
            String v = RecruitmentService.blank(text(given.get(q.id())));
            if (v == null) {
                if (q.required()) throw new IllegalArgumentException("Answer every required question: " + q.label());
                continue;
            }
            boolean ok = switch (q.kind()) {
                case "TEXT" -> v.length() <= 500;
                case "YES_NO" -> v.equals("YES") || v.equals("NO");
                case "NUMBER" -> v.length() <= 30 && number(v);
                case "DATE" -> v.length() == 10 && date(v);
                case "CHOICE" -> q.options().contains(v);
                default -> v.length() <= 3000;
            };
            if (!ok) throw new IllegalArgumentException("Check the answer to: " + q.label());
            out.put(q.id(), v);
        }
        return out;
    }

    private static boolean number(String v) {
        try {
            new BigDecimal(v);
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static boolean date(String v) {
        try {
            LocalDate.parse(v);
            return true;
        } catch (DateTimeParseException e) {
            return false;
        }
    }

    /** Only the parts asked for, one file each, within the limits, and of a kind recognised from their content. */
    private static Map<String, Received> files(List<ProofDocument> proofs, Map<String, List<MultipartFile>> parts) {
        Set<String> expected = new HashSet<>(Set.of(CV));
        proofs.forEach(d -> expected.add(DOCUMENT + d.id()));
        int count = parts.values().stream().mapToInt(List::size).sum();
        if (count > MAX_FILES) throw new IllegalArgumentException("Send at most " + MAX_FILES + " files");
        long total = 0;
        Map<String, Received> out = new HashMap<>();
        for (Map.Entry<String, List<MultipartFile>> e : parts.entrySet()) {
            if (!expected.contains(e.getKey())) throw new IllegalArgumentException("A file that was not asked for was sent: reload the page");
            if (e.getValue().size() != 1) throw new IllegalArgumentException("Send one file for each document");
            MultipartFile f = e.getValue().get(0);
            if (f.isEmpty()) continue;
            if (f.getSize() > MAX_FILE_MB * MB) throw new IllegalArgumentException("Each file is at most " + MAX_FILE_MB + " MB");
            total += f.getSize();
            if (total > MAX_TOTAL_MB * MB) throw new IllegalArgumentException("The files are over " + MAX_TOTAL_MB + " MB together");
            byte[] content = bytes(f);
            String type = UploadSniffer.typeOf(content);
            if (type == null) throw new IllegalArgumentException("Send PDFs, Word documents (.docx) or images (JPG, PNG, WebP)");
            out.put(e.getKey(), new Received(content, f.getOriginalFilename(), type));
        }
        if (!out.containsKey(CV)) throw new IllegalArgumentException("Attach your CV");
        for (ProofDocument d : proofs) {
            if (d.required() && !out.containsKey(DOCUMENT + d.id())) throw new IllegalArgumentException("Attach every required document: " + d.label());
        }
        return out;
    }

    /** Trimmed, without the NUL character PostgreSQL refuses. */
    private static String text(String v) {
        return v == null ? null : v.replace("\u0000", "").trim();
    }

    private static byte[] bytes(MultipartFile f) {
        try {
            return f.getBytes();
        } catch (IOException e) {
            throw new IllegalArgumentException("The file could not be read");
        }
    }
}
