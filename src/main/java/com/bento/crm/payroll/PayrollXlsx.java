package com.bento.crm.payroll;

import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.ss.util.WorkbookUtil;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * An Excel workbook of plain tables: a few title lines, a band naming each group of columns, the headers, one row per
 * record and, when asked, a totals row. Numbers and dates are real cells, identifiers (CIN, CNSS, RIB) stay text.
 */
final class PayrollXlsx {

    enum Kind { TEXT, MONEY, NUMBER, PERCENT, DATE, MONTH }

    /** total: what the totals row shows in this column; null leaves it empty. */
    record Col<T>(String band, String header, Kind kind, Function<T, Object> value, Function<List<T>, BigDecimal> total) {

        static <T> Col<T> of(String band, String header, Kind kind, Function<T, Object> value) {
            return new Col<>(band, header, kind, value, null);
        }

        /** Money whose total is the sum of the rows. */
        static <T> Col<T> money(String band, String header, Function<T, BigDecimal> value) {
            return new Col<>(band, header, Kind.MONEY, value::apply, rows -> rows.stream().map(value)
                    .filter(java.util.Objects::nonNull).reduce(BigDecimal.ZERO, BigDecimal::add));
        }

        /** Money whose total is given. */
        static <T> Col<T> money(String band, String header, Function<T, BigDecimal> value, BigDecimal total) {
            return new Col<>(band, header, Kind.MONEY, value::apply, rows -> total);
        }
    }

    private final XSSFWorkbook wb = new XSSFWorkbook();
    private final boolean rtl;
    private final CellStyle title;
    private final CellStyle band;
    private final CellStyle header;
    private final Map<Kind, CellStyle> plain = new EnumMap<>(Kind.class);
    private final Map<Kind, CellStyle> bold = new EnumMap<>(Kind.class);

    PayrollXlsx(boolean rtl) {
        this.rtl = rtl;
        Font strong = wb.createFont();
        strong.setBold(true);
        Font big = wb.createFont();
        big.setBold(true);
        big.setFontHeightInPoints((short) 14);
        title = wb.createCellStyle();
        title.setFont(big);
        header = wb.createCellStyle();
        header.setFont(strong);
        header.setWrapText(true);
        header.setVerticalAlignment(VerticalAlignment.CENTER);
        header.setFillForegroundColor(IndexedColors.GREY_25_PERCENT.getIndex());
        header.setFillPattern(FillPatternType.SOLID_FOREGROUND);
        header.setBorderBottom(BorderStyle.THIN);
        band = wb.createCellStyle();
        band.setFont(strong);
        band.setBorderLeft(BorderStyle.THIN);
        for (Kind k : Kind.values()) {
            plain.put(k, style(k, null));
            CellStyle total = style(k, strong);
            total.setBorderTop(BorderStyle.THIN);
            bold.put(k, total);
        }
    }

    private CellStyle style(Kind kind, Font font) {
        CellStyle s = wb.createCellStyle();
        if (font != null) s.setFont(font);
        String format = switch (kind) {
            case MONEY -> "#,##0.00";
            case NUMBER, TEXT -> null; // General: 31 stays 31, 1.5 stays 1.5
            case PERCENT -> "0.00%";
            case DATE -> "dd/mm/yyyy";
            case MONTH -> "mm/yyyy";
        };
        if (format != null) s.setDataFormat(wb.createDataFormat().getFormat(format));
        return s;
    }

    /** One sheet; totalLabel null: no totals row. */
    <T> void table(String name, List<String> titles, List<Col<T>> cols, List<T> rows, String totalLabel) {
        Sheet sheet = wb.createSheet(WorkbookUtil.createSafeSheetName(name));
        sheet.setRightToLeft(rtl);
        int r = 0;
        for (String t : titles) {
            Cell c = sheet.createRow(r).createCell(0);
            c.setCellValue(t);
            if (r++ == 0) c.setCellStyle(title);
        }
        r++;
        if (cols.stream().anyMatch(c -> c.band() != null)) {
            Row bands = sheet.createRow(r++);
            for (int i = 0; i < cols.size(); i++) {
                if (cols.get(i).band() == null || i > 0 && cols.get(i).band().equals(cols.get(i - 1).band())) continue;
                Cell c = bands.createCell(i);
                c.setCellValue(cols.get(i).band());
                c.setCellStyle(band);
            }
        }
        int headerAt = r++;
        Row heads = sheet.createRow(headerAt);
        heads.setHeightInPoints(45);
        int[] widths = new int[cols.size()];
        for (int i = 0; i < cols.size(); i++) {
            Cell c = heads.createCell(i);
            c.setCellValue(cols.get(i).header());
            c.setCellStyle(header);
            // The headers wrap: half their length is enough, the figures below decide otherwise.
            widths[i] = Math.max(11, cols.get(i).header().length() / 2 + 3);
        }
        for (T row : rows) {
            Row out = sheet.createRow(r++);
            for (int i = 0; i < cols.size(); i++) {
                Object v = cols.get(i).value().apply(row);
                if (v == null) continue;
                write(out.createCell(i), v, plain.get(cols.get(i).kind()));
                widths[i] = Math.max(widths[i], v instanceof String s ? s.length() + 2 : 13);
            }
        }
        if (!rows.isEmpty()) sheet.setAutoFilter(new CellRangeAddress(headerAt, r - 1, 0, cols.size() - 1));
        if (totalLabel != null) {
            Row out = sheet.createRow(r);
            for (int i = 0; i < cols.size(); i++) {
                Col<T> col = cols.get(i);
                Object v = i == 0 ? totalLabel : col.total() == null ? null : col.total().apply(rows);
                Cell c = out.createCell(i);
                if (v != null) write(c, v, bold.get(col.kind()));
                else c.setCellStyle(bold.get(Kind.TEXT));
            }
        }
        for (int i = 0; i < widths.length; i++) sheet.setColumnWidth(i, Math.min(widths[i], 45) * 256);
        sheet.createFreezePane(1, headerAt + 1);
        sheet.getPrintSetup().setLandscape(true);
    }

    private static void write(Cell c, Object v, CellStyle style) {
        if (v instanceof Number n) c.setCellValue(n.doubleValue());
        else if (v instanceof LocalDate d) c.setCellValue(d);
        else c.setCellValue(v.toString());
        c.setCellStyle(style);
    }

    byte[] bytes() {
        try (wb; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            wb.write(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
