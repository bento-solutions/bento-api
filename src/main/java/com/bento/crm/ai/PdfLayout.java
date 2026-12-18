package com.bento.crm.ai;

import com.lowagie.text.pdf.PdfReader;
import com.lowagie.text.pdf.parser.FinalText;
import com.lowagie.text.pdf.parser.ParsedText;
import com.lowagie.text.pdf.parser.ParsedTextImpl;
import com.lowagie.text.pdf.parser.PdfTextExtractor;
import com.lowagie.text.pdf.parser.TextAssembler;
import com.lowagie.text.pdf.parser.Word;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/**
 * A PDF's own text, page by page, laid out as on the page: each piece of text sits at the column
 * its position gives it, so the cells of a table stay under their headers. A text model cannot see
 * the page; this is how it tells the debit column from the credit column of a bank statement.
 * Scans and pictures carry no text and come out empty.
 */
public final class PdfLayout {

    private PdfLayout() {}

    public static final int MAX_PAGES = 60;
    private static final int MAX_COLUMNS = 240;

    /** One string per page, in order; a page without text is an empty string. Empty list: not a readable PDF. */
    public static List<String> pages(byte[] content) {
        PdfReader reader = null;
        try {
            reader = new PdfReader(content);
            int pages = Math.min(reader.getNumberOfPages(), MAX_PAGES);
            List<String> out = new ArrayList<>();
            for (int p = 1; p <= pages; p++) {
                Collector collector = new Collector();
                new PdfTextExtractor(reader, collector).getTextFromPage(p);
                out.add(layout(collector.pieces));
            }
            return out;
        } catch (Exception | LinkageError e) {
            // Damaged or protected: the caller says it could not be read.
            return List.of();
        } finally {
            if (reader != null) reader.close();
        }
    }

    /** True when the pages carry (almost) no text: a scan, whose words are in the picture of each page. */
    public static boolean looksScanned(List<String> pages) {
        long chars = pages.stream().mapToLong(p -> p.replaceAll("\\s", "").length()).sum();
        return chars < 25L * Math.max(1, pages.size());
    }

    record Piece(float x, float end, float y, String text) {}

    static String layout(List<Piece> pieces) {
        List<Piece> kept = pieces.stream().filter(p -> !p.text().isBlank()).toList();
        if (kept.isEmpty()) return "";
        // One column of the grid is the usual width of a character on this page.
        List<Float> widths = new ArrayList<>();
        for (Piece p : kept) {
            if (p.end() > p.x()) widths.add((p.end() - p.x()) / p.text().length());
        }
        Collections.sort(widths);
        float unit = widths.isEmpty() ? 5f : Math.max(2f, widths.get(widths.size() / 2));

        List<Piece> sorted = new ArrayList<>(kept);
        sorted.sort(Comparator.comparing((Piece p) -> -p.y()).thenComparing(Piece::x));
        List<List<Piece>> lines = new ArrayList<>();
        float lineY = Float.NaN;
        for (Piece p : sorted) {
            // Pieces within a third of a line of each other are on the same line.
            if (lines.isEmpty() || Math.abs(lineY - p.y()) > unit * 0.8f) {
                lines.add(new ArrayList<>());
                lineY = p.y();
            }
            lines.get(lines.size() - 1).add(p);
        }
        float left = (float) kept.stream().mapToDouble(Piece::x).min().orElse(0);
        StringBuilder sb = new StringBuilder();
        for (List<Piece> line : lines) {
            line.sort(Comparator.comparing(Piece::x));
            StringBuilder row = new StringBuilder();
            float lastEnd = Float.NaN;
            for (Piece p : line) {
                int column = Math.min(MAX_COLUMNS, Math.round((p.x() - left) / unit));
                boolean gap = !Float.isNaN(lastEnd) && p.x() - lastEnd > unit * 0.3f;
                if (row.length() < column) {
                    row.append(" ".repeat(column - row.length()));
                } else if (gap && !row.isEmpty() && row.charAt(row.length() - 1) != ' ') {
                    row.append(' ');
                }
                row.append(p.text().replace(' ', ' '));
                lastEnd = p.end();
            }
            sb.append(row.toString().stripTrailing()).append('\n');
        }
        return sb.toString().stripTrailing();
    }

    /** Receives every piece of text the page draws, with where it is drawn. */
    private static final class Collector implements TextAssembler {
        final List<Piece> pieces = new ArrayList<>();
        private final Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());

        private void add(ParsedTextImpl t) {
            if (t == null || t.getText() == null || !seen.add(t)) return;
            pieces.add(new Piece(t.getStartPoint().get(0), t.getEndPoint().get(0), t.getStartPoint().get(1), t.getText()));
        }

        @Override public void process(FinalText completed, String contextName) {}
        @Override public void process(Word completed, String contextName) { add(completed); }
        @Override public void process(ParsedText completed, String contextName) { add(completed); }
        @Override public void renderText(FinalText finalText) {}
        @Override public void renderText(ParsedTextImpl parsedText) { add(parsedText); }
        @Override public FinalText endParsingContext(String containingElementName) { return new FinalText(""); }
        @Override public String getWordId() { return ""; }
        @Override public void setPage(int page) {}
        @Override public void reset() {}
    }
}
