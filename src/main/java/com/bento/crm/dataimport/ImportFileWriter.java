package com.bento.crm.dataimport;

import java.nio.charset.StandardCharsets;
import java.util.List;

/** Writes the text files the import hands out: the sample of each kind of record and the lines an import left out. */
final class ImportFileWriter {

    private ImportFileWriter() {}

    /**
     * A ".csv" that Excel opens in columns on a double-click, on every PC: UTF-16 (little endian, with its byte order
     * mark), cells separated by tabs, every cell quoted.
     * <p>
     * Excel splits an ordinary CSV on the PC's own list separator, a comma on some and a semicolon on others, so neither
     * opens everywhere; and a first line "sep=;" makes it read the rest as the Windows encoding, which breaks accents and
     * Arabic. A UTF-16 file is always split on tabs with its letters intact, and Excel saves it back the same way.
     * {@link ImportFileReader} reads it like any other file.
     *
     * @param guard put an apostrophe in front of text a spreadsheet would run as a formula (the cells of an error file
     *              come from someone's file); {@link ImportFileReader#clean} takes it off again on the way back in
     */
    static byte[] csv(List<String> headers, List<List<String>> rows, boolean guard) {
        StringBuilder b = new StringBuilder("\uFEFF");
        line(b, headers, guard);
        for (List<String> row : rows) line(b, row, guard);
        return b.toString().getBytes(StandardCharsets.UTF_16LE);
    }

    /** Whether the bytes are a file of {@link #csv}: files stored before it are written again on their way out. */
    static boolean written(byte[] bytes) {
        return bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xFE;
    }

    private static void line(StringBuilder b, List<String> cells, boolean guard) {
        for (int i = 0; i < cells.size(); i++) {
            // A tab inside a cell would start a new column in a spreadsheet, quoted or not.
            String s = cells.get(i) == null ? "" : cells.get(i).replace('\t', ' ');
            if (guard && !s.isEmpty() && "=+-@\r".indexOf(s.charAt(0)) >= 0) s = "'" + s;
            b.append(i == 0 ? "" : "\t").append('"').append(s.replace("\"", "\"\"")).append('"');
        }
        b.append("\r\n");
    }
}
