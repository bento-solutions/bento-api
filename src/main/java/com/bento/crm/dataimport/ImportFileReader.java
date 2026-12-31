package com.bento.crm.dataimport;

import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads the file a person chose (CSV, XLSX or XLS) into its title line and its data lines, every cell as text.
 * Empty lines are dropped; each data line keeps the number it has in the file, so messages point at the right line.
 */
final class ImportFileReader {

    /** Data lines one file may hold. */
    static final int MAX_ROWS = 5000;
    private static final int MAX_COLUMNS = 80;
    private static final int MAX_CELL = 8000;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm");

    private ImportFileReader() {}

    /** @param number the line's number in the file, the title line being 1 */
    record Line(int number, List<String> cells) {
        String cell(int index) {
            return index < 0 || index >= cells.size() ? "" : cells.get(index);
        }
    }

    record Table(List<String> headers, List<Line> lines) {}

    static Table read(String fileName, byte[] bytes) {
        if (bytes == null || bytes.length == 0) throw new ImportException("emptyFile");
        String name = fileName == null ? "" : fileName.toLowerCase(Locale.ROOT);
        List<List<String>> rows;
        if (name.endsWith(".xlsx") || name.endsWith(".xls")) {
            rows = excel(bytes);
        } else if (name.endsWith(".csv") || name.endsWith(".txt") || name.endsWith(".tsv")) {
            rows = csv(decode(bytes));
        } else {
            throw new ImportException("fileType");
        }

        List<String> headers = null;
        List<Line> lines = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            List<String> row = rows.get(i);
            if (row.stream().allMatch(String::isBlank)) continue;
            if (headers == null) {
                headers = new ArrayList<>(row);
                while (!headers.isEmpty() && headers.get(headers.size() - 1).isBlank()) headers.remove(headers.size() - 1);
                if (headers.size() > MAX_COLUMNS) throw new ImportException("tooManyColumns", MAX_COLUMNS);
                continue;
            }
            if (lines.size() >= MAX_ROWS) throw new ImportException("tooManyRows", MAX_ROWS);
            lines.add(new Line(i + 1, row));
        }
        if (headers == null || headers.isEmpty()) throw new ImportException("emptyFile");
        if (lines.isEmpty()) throw new ImportException("noRows");
        return new Table(headers, lines);
    }

    // ── Excel ──

    private static List<List<String>> excel(byte[] bytes) {
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(bytes))) {
            if (wb.getNumberOfSheets() == 0) throw new ImportException("emptyFile");
            Sheet sheet = wb.getSheetAt(0);
            DataFormatter fmt = new DataFormatter(Locale.ROOT);
            List<List<String>> rows = new ArrayList<>();
            int last = sheet.getLastRowNum();
            // Past the limit the count is refused by the caller; nothing more needs reading.
            for (int r = 0; r <= last && rows.size() <= MAX_ROWS + 50; r++) {
                Row row = sheet.getRow(r);
                List<String> cells = new ArrayList<>();
                if (row != null) {
                    for (int c = 0; c < Math.min(Math.max(row.getLastCellNum(), 0), MAX_COLUMNS + 1); c++) {
                        cells.add(clean(text(row.getCell(c), fmt)));
                    }
                }
                rows.add(cells);
            }
            return rows;
        } catch (ImportException e) {
            throw e;
        } catch (Exception e) {
            throw new ImportException("unreadable");
        }
    }

    private static String text(Cell cell, DataFormatter fmt) {
        if (cell == null) return "";
        CellType type = cell.getCellType() == CellType.FORMULA ? cell.getCachedFormulaResultType() : cell.getCellType();
        if (type == CellType.NUMERIC) {
            if (DateUtil.isCellDateFormatted(cell)) {
                double v = cell.getNumericCellValue();
                LocalDateTime at = cell.getLocalDateTimeCellValue();
                // A time alone is a fraction of a day; a day alone has no fraction.
                if (v < 1) return at.toLocalTime().format(TIME);
                if (v == Math.floor(v)) return at.toLocalDate().toString();
                return at.toLocalDate() + " " + at.toLocalTime().format(TIME);
            }
            return BigDecimal.valueOf(cell.getNumericCellValue()).stripTrailingZeros().toPlainString();
        }
        if (type == CellType.BOOLEAN) return cell.getBooleanCellValue() ? "true" : "false";
        if (type == CellType.STRING) return cell.getStringCellValue();
        if (type == CellType.BLANK || type == CellType.ERROR) return "";
        return fmt.formatCellValue(cell);
    }

    // ── CSV ──

    /** UTF-8 when the bytes are valid UTF-8 (with or without a byte order mark), else the Windows encoding Excel saves in. */
    static String decode(byte[] bytes) {
        if (bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xFE) {
            return new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16LE);
        }
        if (bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFE && (bytes[1] & 0xFF) == 0xFF) {
            return new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16BE);
        }
        int offset = bytes.length >= 3 && (bytes[0] & 0xFF) == 0xEF && (bytes[1] & 0xFF) == 0xBB && (bytes[2] & 0xFF) == 0xBF ? 3 : 0;
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes, offset, bytes.length - offset)).toString();
        } catch (CharacterCodingException e) {
            return new String(bytes, Charset.forName("windows-1252"));
        }
    }

    /** A first line "sep=;", which tells Excel the separator of a file and stays in the file with some tools. */
    private static final Pattern SEP_LINE = Pattern.compile("\\A\\uFEFF?\"?sep=([;,\\t|])\"?[;,\\t]*(\\r\\n|\\r|\\n|\\z)", Pattern.CASE_INSENSITIVE);

    static List<List<String>> csv(String text) {
        List<List<String>> rows = new ArrayList<>();
        int start = 0;
        char sep;
        Matcher named = SEP_LINE.matcher(text);
        if (named.find()) {
            sep = named.group(1).charAt(0);
            start = named.end();
            // Kept as an empty line, so the numbers of the lines stay those of the file.
            rows.add(new ArrayList<>());
        } else {
            if (!text.isEmpty() && text.charAt(0) == '\uFEFF') start = 1;
            sep = separator(text);
        }
        List<String> row = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean quoted = false;
        boolean wasQuoted = false;
        int n = text.length();
        for (int i = start; i < n; i++) {
            char ch = text.charAt(i);
            if (quoted) {
                if (ch == '"') {
                    if (i + 1 < n && text.charAt(i + 1) == '"') {
                        cell.append('"');
                        i++;
                    } else {
                        quoted = false;
                    }
                } else {
                    cell.append(ch);
                }
            } else if (ch == '"' && cell.toString().isBlank() && !wasQuoted) {
                cell.setLength(0);
                quoted = true;
                wasQuoted = true;
            } else if (ch == sep) {
                row.add(clean(cell.toString()));
                cell.setLength(0);
                wasQuoted = false;
            } else if (ch == '\n' || ch == '\r') {
                if (ch == '\r' && i + 1 < n && text.charAt(i + 1) == '\n') i++;
                row.add(clean(cell.toString()));
                cell.setLength(0);
                wasQuoted = false;
                rows.add(row);
                row = new ArrayList<>();
                if (rows.size() > MAX_ROWS + 50) return rows;
            } else {
                cell.append(ch);
            }
        }
        if (cell.length() > 0 || !row.isEmpty()) {
            row.add(clean(cell.toString()));
            rows.add(row);
        }
        return rows;
    }

    /** The separator of the title line: the one of ; , tab that appears most outside quotes. */
    private static char separator(String text) {
        int semi = 0, comma = 0, tab = 0;
        boolean quoted = false;
        boolean seen = false;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch == '"') quoted = !quoted;
            else if (!quoted && ch == ';') semi++;
            else if (!quoted && ch == ',') comma++;
            else if (!quoted && ch == '\t') tab++;
            else if (!quoted && (ch == '\n' || ch == '\r')) {
                if (seen) break;
                continue;
            }
            if (!Character.isWhitespace(ch)) seen = true;
        }
        if (tab > semi && tab > comma) return '\t';
        return semi >= comma && semi > 0 ? ';' : ',';
    }

    /**
     * Trims a cell. A leading apostrophe before = + - @ is the guard our own exports put in front of text that a
     * spreadsheet would run as a formula; it is taken off again so a corrected error file imports the original value.
     */
    static String clean(String raw) {
        if (raw == null) return "";
        String s = raw.replace('\u00A0', ' ').strip();
        if (s.length() > 1 && s.charAt(0) == '\'' && "=+-@".indexOf(s.charAt(1)) >= 0) s = s.substring(1);
        return s.length() > MAX_CELL ? s.substring(0, MAX_CELL) : s;
    }
}
