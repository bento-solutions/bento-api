package com.bento.crm.dataimport;

import com.bento.crm.common.context.TenantContext;
import com.bento.crm.common.exception.ResourceNotFoundException;
import com.bento.crm.common.security.CurrentUser;
import com.bento.crm.dataimport.DataImportDtos.ColumnInfo;
import com.bento.crm.dataimport.DataImportDtos.Download;
import com.bento.crm.dataimport.DataImportDtos.EntityInfo;
import com.bento.crm.dataimport.DataImportDtos.Job;
import com.bento.crm.dataimport.DataImportDtos.Preview;
import com.bento.crm.dataimport.DataImportDtos.PreviewRow;
import com.bento.crm.dataimport.EntityImporter.Prepared;
import com.bento.crm.dataimport.EntityImporter.Undone;
import com.bento.crm.dataimport.ImportColumn.Kind;
import com.bento.crm.dataimport.ImportFileReader.Line;
import com.bento.crm.dataimport.ImportFileReader.Table;
import jakarta.persistence.EntityManager;
import lombok.extern.slf4j.Slf4j;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Importing a CSV or XLSX file of records. A file is first checked without creating anything ({@link #preview}),
 * then imported ({@link #run}): the lines that are right are created at once, each through the service that creates
 * the same record by hand; the others are gathered in a file that says why each was left out. Every import is kept
 * with the records it created, so it can be removed again ({@link #undo}).
 *
 * <p>Nothing here is transactional on purpose: each line is created in the transaction of its own service call, so
 * a line that is refused does not take the others with it.
 */
@Slf4j
@Service
public class DataImportService {

    /** Lines a check sends back; the counts always cover the whole file. */
    private static final int PREVIEW_ROWS = 200;
    private static final int HISTORY = 200;
    private static final String READY = "READY";
    private static final String DUPLICATE = "DUPLICATE";
    private static final String ERROR = "ERROR";

    private final Map<String, EntityImporter> importers = new LinkedHashMap<>();
    private final JdbcTemplate jdbc;
    private final EntityManager entityManager;

    public DataImportService(List<EntityImporter> all, JdbcTemplate jdbc, EntityManager entityManager) {
        this.entityManager = entityManager;
        // The order of the side menu.
        for (String entity : List.of("COMPANIES", "CONTACTS", "PRODUCTS", "TASKS", "EVENTS")) {
            all.stream().filter(i -> i.entity().equals(entity)).findFirst().ifPresent(i -> importers.put(entity, i));
        }
        this.jdbc = jdbc;
    }

    // ── What can be imported ──

    public List<EntityInfo> entities(String language) {
        int lang = ImportText.lang(language);
        List<EntityInfo> out = new ArrayList<>();
        for (EntityImporter imp : importers.values()) {
            List<ColumnInfo> columns = new ArrayList<>();
            for (ImportColumn c : imp.columns()) {
                List<String> choices = c.kind() == Kind.YES_NO ? List.of(ImportText.of(lang, "yes"), ImportText.of(lang, "no"))
                        : c.choiceLabels(lang);
                columns.add(new ColumnInfo(c.key(), c.label(lang), c.required(), c.kind().name(), choices));
            }
            out.add(new EntityInfo(imp.entity(), imp.mayImport(), columns));
        }
        return out;
    }

    /** A sample file: the titles of every column and a few invented lines. */
    public Download sample(String entity, String format, String language) {
        int lang = ImportText.lang(language);
        EntityImporter imp = importer(entity, lang);
        List<String> headers = imp.columns().stream().map(c -> c.label(lang)).toList();
        List<List<String>> rows = new ArrayList<>();
        for (List<String> example : imp.examples()) {
            List<String> row = new ArrayList<>();
            for (int i = 0; i < imp.columns().size(); i++) {
                ImportColumn c = imp.columns().get(i);
                String v = i < example.size() ? example.get(i) : "";
                if (c.kind() == Kind.CHOICE && !v.isEmpty()) {
                    ImportColumn.Choice choice = c.choice(v);
                    v = choice == null ? v : choice.labels()[lang];
                } else if (c.kind() == Kind.YES_NO && !v.isEmpty()) {
                    v = ImportText.of(lang, "@YES".equals(v) ? "yes" : "no");
                }
                row.add(v);
            }
            rows.add(row);
        }
        String name = "bento-" + imp.entity().toLowerCase(Locale.ROOT);
        if ("xlsx".equalsIgnoreCase(format)) {
            return new Download(name + ".xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", xlsx(headers, rows));
        }
        return new Download(name + ".csv", "text/csv; charset=UTF-8", csv(headers, rows, false));
    }

    // ── Checking and importing a file ──

    /**
     * Checks a file without creating anything.
     *
     * @param mapping for each column key, the position of the file's column; {@code null} to match the titles
     */
    public Preview preview(String entity, String fileName, byte[] file, Map<String, Integer> mapping, String language) {
        int lang = ImportText.lang(language);
        try {
            EntityImporter imp = allowed(entity, lang);
            Table table = ImportFileReader.read(fileName, file);
            Map<String, Integer> map = mapping == null ? match(imp, table) : checked(imp, table, mapping);
            List<String> missing = missing(imp, map);
            List<String> first = table.lines().get(0).cells();
            if (!missing.isEmpty()) {
                return new Preview(imp.entity(), clean(fileName), table.headers(), first, map, missing, table.lines().size(), 0, 0, 0, List.of());
            }
            Counts counts = new Counts();
            List<PreviewRow> rows = new ArrayList<>();
            walk(imp, table, map, lang, (row, status, message, prepared) -> {
                counts.add(status);
                // Every line left out is kept, to show them first; lines that are ready only as far as the page shows.
                if (!READY.equals(status) || rows.size() < PREVIEW_ROWS * 2) rows.add(new PreviewRow(row.number(), status, message, row.values()));
            });
            rows.sort(Comparator.comparingInt((PreviewRow r) -> rank(r.status())).thenComparingInt(PreviewRow::line));
            return new Preview(imp.entity(), clean(fileName), table.headers(), first, map, List.of(), table.lines().size(),
                    counts.ready, counts.duplicates, counts.errors, rows.size() > PREVIEW_ROWS ? List.copyOf(rows.subList(0, PREVIEW_ROWS)) : rows);
        } catch (ImportException e) {
            throw new IllegalArgumentException(ImportText.of(lang, e));
        }
    }

    /** Imports a file: creates the lines that are right, and keeps the others in the import's error file. */
    public Job run(String entity, String fileName, byte[] file, Map<String, Integer> mapping, String language) {
        int lang = ImportText.lang(language);
        try {
            EntityImporter imp = allowed(entity, lang);
            Table table = ImportFileReader.read(fileName, file);
            Map<String, Integer> map = mapping == null ? match(imp, table) : checked(imp, table, mapping);
            List<String> missing = missing(imp, map);
            if (!missing.isEmpty()) {
                throw new ImportException("missingColumn", imp.columns().stream().filter(c -> c.key().equals(missing.get(0))).findFirst().orElseThrow());
            }

            UUID org = TenantContext.getCurrentOrganizationId();
            UUID id = UUID.randomUUID();
            // Written first, so the records of an import that stops half-way can still be found and removed.
            jdbc.update("INSERT INTO data_import (id, organization_id, entity, file_name, total_rows, created_by) VALUES (?, ?, ?, ?, ?, ?)",
                    id, org, imp.entity(), clean(fileName), table.lines().size(), CurrentUser.idOrNull());

            Counts counts = new Counts();
            List<List<String>> refused = new ArrayList<>();
            Map<Integer, Line> lines = new HashMap<>();
            for (Line l : table.lines()) lines.put(l.number(), l);
            walk(imp, table, map, lang, (row, status, message, prepared) -> {
                String outcome = status;
                String reason = message;
                if (READY.equals(status)) {
                    try {
                        UUID created = imp.create(prepared.request());
                        jdbc.update("INSERT INTO data_import_record (import_id, entity_id, row_number) VALUES (?, ?, ?)", id, created, row.number());
                        // Nothing read so far is needed again; a long file must not pile its records up in the session.
                        entityManager.clear();
                    } catch (IllegalArgumentException | IllegalStateException | ResourceNotFoundException e) {
                        // What the service says when it refuses the same record typed by hand.
                        outcome = ERROR;
                        reason = ImportText.of(lang, "refused", e.getMessage());
                    } catch (RuntimeException e) {
                        log.warn("Import {} line {} could not be saved", id, row.number(), e);
                        outcome = ERROR;
                        reason = ImportText.of(lang, "failed");
                    }
                }
                counts.add(outcome);
                if (ERROR.equals(outcome)) {
                    List<String> cells = new ArrayList<>(lines.get(row.number()).cells());
                    while (cells.size() < table.headers().size()) cells.add("");
                    cells = new ArrayList<>(cells.subList(0, table.headers().size()));
                    cells.add(reason);
                    refused.add(cells);
                }
            });

            byte[] errorFile = null;
            if (!refused.isEmpty()) {
                List<String> headers = new ArrayList<>(table.headers());
                headers.add(ImportText.of(lang, "errorColumn"));
                errorFile = csv(headers, refused, true);
            }
            jdbc.update("UPDATE data_import SET created_count = ?, duplicate_count = ?, error_count = ?, error_file = ? WHERE id = ?",
                    counts.ready, counts.duplicates, counts.errors, errorFile, id);
            return job(org, id);
        } catch (ImportException e) {
            throw new IllegalArgumentException(ImportText.of(lang, e));
        }
    }

    private interface Sink {
        void line(ImportRow row, String status, String message, Prepared prepared);
    }

    private static final class Counts {
        int ready;
        int duplicates;
        int errors;

        void add(String status) {
            if (READY.equals(status)) ready++;
            else if (DUPLICATE.equals(status)) duplicates++;
            else errors++;
        }
    }

    /** Reads every line through the column choices and says what it is: ready, a duplicate, or in error. */
    private void walk(EntityImporter imp, Table table, Map<String, Integer> map, int lang, Sink sink) {
        ImportContext ctx = new ImportContext(TenantContext.getCurrentOrganizationId(), jdbc);
        Map<String, Integer> seen = new HashMap<>();
        for (Line line : table.lines()) {
            Map<String, String> raw = new LinkedHashMap<>();
            for (ImportColumn c : imp.columns()) {
                Integer index = map.get(c.key());
                if (index != null) raw.put(c.key(), line.cell(index));
            }
            ImportRow row = new ImportRow(line.number(), imp.columns(), raw, ctx);
            Prepared prepared;
            try {
                prepared = imp.prepare(row, ctx);
            } catch (ImportException e) {
                row.problem(e.code(), e.args());
                prepared = null;
            }
            if (prepared == null || !row.problems().isEmpty()) {
                List<String> reasons = new ArrayList<>();
                for (ImportException p : row.problems()) reasons.add(ImportText.of(lang, p));
                sink.line(row, ERROR, String.join(" ; ", reasons), null);
            } else if (prepared.exists()) {
                sink.line(row, DUPLICATE, ImportText.of(lang, "duplicateExisting"), null);
            } else if (seen.containsKey(prepared.key())) {
                sink.line(row, DUPLICATE, ImportText.of(lang, "duplicateInFile", seen.get(prepared.key())), null);
            } else {
                seen.put(prepared.key(), line.number());
                sink.line(row, READY, null, prepared);
            }
        }
    }

    private static int rank(String status) {
        return ERROR.equals(status) ? 0 : DUPLICATE.equals(status) ? 1 : 2;
    }

    /** Each column goes to the first column of the file whose title names it. */
    private static Map<String, Integer> match(EntityImporter imp, Table table) {
        Map<String, Integer> map = new LinkedHashMap<>();
        List<Integer> taken = new ArrayList<>();
        for (ImportColumn c : imp.columns()) {
            for (int i = 0; i < table.headers().size(); i++) {
                if (!taken.contains(i) && c.named(table.headers().get(i))) {
                    map.put(c.key(), i);
                    taken.add(i);
                    break;
                }
            }
        }
        return map;
    }

    private static Map<String, Integer> checked(EntityImporter imp, Table table, Map<String, Integer> mapping) {
        Map<String, Integer> map = new LinkedHashMap<>();
        for (ImportColumn c : imp.columns()) {
            Integer index = mapping.get(c.key());
            if (index == null) continue;
            if (index < 0 || index >= table.headers().size()) throw new ImportException("badMapping");
            map.put(c.key(), index);
        }
        return map;
    }

    private static List<String> missing(EntityImporter imp, Map<String, Integer> map) {
        return imp.columns().stream().filter(c -> c.required() && !map.containsKey(c.key())).map(ImportColumn::key).toList();
    }

    private EntityImporter importer(String entity, int lang) {
        EntityImporter imp = entity == null ? null : importers.get(entity.toUpperCase(Locale.ROOT));
        if (imp == null) throw new IllegalArgumentException(ImportText.of(lang, "unknownEntity"));
        return imp;
    }

    /** The importer, for someone who may create its records by hand. */
    private EntityImporter allowed(String entity, int lang) {
        EntityImporter imp = importer(entity, lang);
        if (!imp.mayImport()) throw new AccessDeniedException(ImportText.of(lang, "notAllowed"));
        return imp;
    }

    // ── History ──

    private static final String SELECT = """
            SELECT i.*, i.error_file IS NOT NULL AS has_errors, u.display_name AS owner_name
            FROM data_import i LEFT JOIN app_user u ON u.id = i.created_by
            """;

    /** The organization's imports, the latest first. */
    public List<Job> list(boolean mine) {
        UUID org = TenantContext.getCurrentOrganizationId();
        if (mine) {
            return jdbc.query(SELECT + " WHERE i.organization_id = ? AND i.created_by = ? ORDER BY i.created_at DESC LIMIT " + HISTORY,
                    (rs, n) -> job(rs), org, CurrentUser.idOrNull());
        }
        return jdbc.query(SELECT + " WHERE i.organization_id = ? ORDER BY i.created_at DESC LIMIT " + HISTORY, (rs, n) -> job(rs), org);
    }

    private Job job(UUID org, UUID id) {
        return jdbc.query(SELECT + " WHERE i.organization_id = ? AND i.id = ?", (rs, n) -> job(rs), org, id).stream().findFirst()
                .orElseThrow(() -> new ResourceNotFoundException("Import not found"));
    }

    private Job job(ResultSet rs) throws SQLException {
        String entity = rs.getString("entity");
        String status = rs.getString("status");
        int created = rs.getInt("created_count");
        int removed = rs.getInt("removed_count");
        EntityImporter imp = importers.get(entity);
        Timestamp at = rs.getTimestamp("created_at");
        return new Job(rs.getObject("id", UUID.class), entity, rs.getString("file_name"), at.toInstant(),
                rs.getObject("created_by", UUID.class), rs.getString("owner_name"), rs.getInt("total_rows"), created,
                rs.getInt("duplicate_count"), rs.getInt("error_count"), rs.getBoolean("has_errors"), status, removed,
                rs.getInt("kept_count"), imp != null && "DONE".equals(status) && created > removed && imp.mayUndo());
    }

    /** The lines an import left out, with the reason of each in a last column. */
    public Download errorFile(UUID id) {
        UUID org = TenantContext.getCurrentOrganizationId();
        Job job = job(org, id);
        byte[] content = jdbc.queryForObject("SELECT error_file FROM data_import WHERE organization_id = ? AND id = ?", byte[].class, org, id);
        if (content == null) throw new ResourceNotFoundException("This import has no lines in error");
        String base = job.fileName().replaceAll("\\.[A-Za-z0-9]{1,5}$", "");
        return new Download(base + "-errors.csv", "text/csv; charset=UTF-8", content);
    }

    /**
     * Removes the records an import created, each as it is deleted by hand. A record something else uses by now
     * (a company with an invoice, a product on a quote) is left in place and counted as kept; the import stays
     * open so the rest can be removed later.
     */
    public Job undo(UUID id, String language) {
        int lang = ImportText.lang(language);
        UUID org = TenantContext.getCurrentOrganizationId();
        Job job = job(org, id);
        EntityImporter imp = importers.get(job.entity());
        if (imp == null) throw new IllegalArgumentException(ImportText.of(lang, "unknownEntity"));
        if (!imp.mayUndo()) throw new AccessDeniedException(ImportText.of(lang, "undoNotAllowed"));
        if (!"DONE".equals(job.status())) throw new IllegalArgumentException(ImportText.of(lang, "alreadyUndone"));

        List<UUID> records = jdbc.queryForList("SELECT entity_id FROM data_import_record WHERE import_id = ? AND NOT removed ORDER BY row_number DESC",
                UUID.class, id);
        int kept = 0;
        for (UUID record : records) {
            Undone result;
            try {
                result = imp.undo(record);
            } catch (RuntimeException e) {
                log.warn("Import {}: record {} could not be removed", id, record, e);
                result = Undone.KEPT;
            }
            if (result == Undone.KEPT) kept++;
            else jdbc.update("UPDATE data_import_record SET removed = TRUE WHERE import_id = ? AND entity_id = ?", id, record);
        }
        jdbc.update("""
                UPDATE data_import SET removed_count = (SELECT count(*) FROM data_import_record r WHERE r.import_id = data_import.id AND r.removed),
                    kept_count = ?, status = CASE WHEN ? = 0 THEN 'UNDONE' ELSE status END, undone_at = now(), undone_by = ?
                WHERE organization_id = ? AND id = ?
                """, kept, kept, CurrentUser.idOrNull(), org, id);
        return job(org, id);
    }

    // ── Files ──

    /** The name alone, without the folders some browsers send along. */
    private static String clean(String fileName) {
        String name = fileName == null ? "" : fileName.replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1).replaceAll("[\\p{Cntrl}]", "").strip();
        if (name.isEmpty()) name = "import";
        return name.length() > 255 ? name.substring(name.length() - 255) : name;
    }

    /**
     * A CSV that Excel opens as is: UTF-8 with a byte order mark, semicolons, every cell quoted.
     *
     * @param guard put an apostrophe in front of text a spreadsheet would run as a formula (the cells of an error file
     *              come from someone's file); {@link ImportFileReader#clean} takes it off again on the way back in
     */
    private static byte[] csv(List<String> headers, List<List<String>> rows, boolean guard) {
        StringBuilder b = new StringBuilder("\uFEFF");
        line(b, headers, guard);
        for (List<String> row : rows) line(b, row, guard);
        return b.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static void line(StringBuilder b, List<String> cells, boolean guard) {
        for (int i = 0; i < cells.size(); i++) {
            String s = cells.get(i) == null ? "" : cells.get(i);
            if (guard && !s.isEmpty() && "=+-@\t\r".indexOf(s.charAt(0)) >= 0) s = "'" + s;
            b.append(i == 0 ? "" : ";").append('"').append(s.replace("\"", "\"\"")).append('"');
        }
        b.append("\r\n");
    }

    private static byte[] xlsx(List<String> headers, List<List<String>> rows) {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.createSheet("Import");
            Font bold = wb.createFont();
            bold.setBold(true);
            CellStyle title = wb.createCellStyle();
            title.setFont(bold);
            // Text cells: a phone number keeps its leading zero and a date stays as written.
            CellStyle text = wb.createCellStyle();
            text.setDataFormat(wb.createDataFormat().getFormat("@"));
            Row head = sheet.createRow(0);
            for (int c = 0; c < headers.size(); c++) {
                head.createCell(c).setCellValue(headers.get(c));
                head.getCell(c).setCellStyle(title);
                sheet.setColumnWidth(c, 24 * 256);
                sheet.setDefaultColumnStyle(c, text);
            }
            for (int r = 0; r < rows.size(); r++) {
                Row row = sheet.createRow(r + 1);
                for (int c = 0; c < rows.get(r).size(); c++) {
                    row.createCell(c).setCellValue(rows.get(r).get(c));
                    row.getCell(c).setCellStyle(text);
                }
            }
            sheet.createFreezePane(0, 1);
            wb.write(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
