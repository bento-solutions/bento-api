package com.bento.crm.ai;

import com.lowagie.text.pdf.PdfReader;
import com.lowagie.text.pdf.parser.PdfTextExtractor;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;

import java.io.ByteArrayInputStream;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * The text a file carries by itself, without a model: a PDF's text layer, an Excel workbook's
 * cells, a CSV or text file as it is. Pictures and scanned PDFs have none here; {@link DocumentReader}
 * has a model transcribe those.
 */
public final class FileText {

    private FileText() {}

    /** At most this much of one file is read: enough for a long contract, not a whole archive. */
    public static final int MAX_CHARS = 300_000;
    private static final int MAX_PAGES = 300;
    private static final int MAX_ROWS = 20_000;

    public enum Kind { PDF, SHEET, TEXT, PICTURE, OTHER }

    public record Read(Kind kind, String text, int pages, boolean cut) {
        public boolean hasText() { return text != null && !text.isBlank(); }
    }

    public static Kind kind(String contentType, String fileName) {
        String t = contentType == null ? "" : contentType.toLowerCase(Locale.ROOT);
        String n = fileName == null ? "" : fileName.toLowerCase(Locale.ROOT);
        if (t.equals("application/pdf") || n.endsWith(".pdf")) return Kind.PDF;
        if (t.startsWith("image/")) return Kind.PICTURE;
        if (t.contains("spreadsheet") || t.contains("excel") || n.endsWith(".xlsx") || n.endsWith(".xls")) return Kind.SHEET;
        if (t.startsWith("text/") || n.endsWith(".csv") || n.endsWith(".txt")) return Kind.TEXT;
        return Kind.OTHER;
    }

    public static Read read(byte[] content, String contentType, String fileName) {
        Kind kind = kind(contentType, fileName);
        try {
            return switch (kind) {
                case PDF -> pdf(content);
                case SHEET -> sheet(content);
                case TEXT -> cut(kind, decode(content), 0);
                case PICTURE, OTHER -> new Read(kind, null, 0, false);
            };
        } catch (Exception | LinkageError e) {
            // A damaged or protected file: the caller is told it could not be read.
            return new Read(kind, null, 0, false);
        }
    }

    /** A PDF whose pages carry (almost) no text is a scan: its words are in the picture of each page. */
    public static boolean looksScanned(Read read) {
        return read.kind() == Kind.PDF && (!read.hasText() || read.text().length() < 25L * Math.max(1, read.pages()));
    }

    private static Read pdf(byte[] content) throws Exception {
        PdfReader reader = new PdfReader(content);
        try {
            int pages = reader.getNumberOfPages();
            PdfTextExtractor extractor = new PdfTextExtractor(reader);
            StringBuilder sb = new StringBuilder();
            for (int p = 1; p <= Math.min(pages, MAX_PAGES) && sb.length() < MAX_CHARS; p++) {
                String text = extractor.getTextFromPage(p);
                if (text == null || text.isBlank()) continue;
                if (pages > 1) sb.append("--- page ").append(p).append(" ---\n");
                sb.append(text).append('\n');
            }
            return cut(Kind.PDF, sb.toString(), pages);
        } finally {
            reader.close();
        }
    }

    private static Read sheet(byte[] content) throws Exception {
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(content))) {
            DataFormatter fmt = new DataFormatter(Locale.FRANCE);
            StringBuilder sb = new StringBuilder();
            int rows = 0;
            for (Sheet sheet : wb) {
                if (wb.getNumberOfSheets() > 1) sb.append("--- sheet ").append(sheet.getSheetName()).append(" ---\n");
                for (Row row : sheet) {
                    if (++rows > MAX_ROWS || sb.length() > MAX_CHARS) break;
                    StringBuilder line = new StringBuilder();
                    for (Cell cell : row) {
                        if (!line.isEmpty()) line.append('\t');
                        line.append(fmt.formatCellValue(cell).replace('\t', ' ').replace('\n', ' '));
                    }
                    if (!line.toString().isBlank()) sb.append(line).append('\n');
                }
            }
            return cut(Kind.SHEET, sb.toString(), 0);
        }
    }

    /** UTF-8, or Windows-1252 for files exported by older bank and accounting software. */
    private static String decode(byte[] content) {
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(content)).toString();
        } catch (CharacterCodingException e) {
            return new String(content, java.nio.charset.Charset.forName("windows-1252"));
        }
    }

    static Read cut(Kind kind, String text, int pages) {
        String t = text == null ? "" : text.replace("\r", "").replace("\u0000", "").replaceAll("[ \\t]+\n", "\n").replaceAll("\n{3,}", "\n\n").strip();
        boolean cut = t.length() > MAX_CHARS;
        return new Read(kind, cut ? t.substring(0, MAX_CHARS) : t, pages, cut);
    }
}
