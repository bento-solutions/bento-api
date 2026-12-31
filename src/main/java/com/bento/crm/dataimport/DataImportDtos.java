package com.bento.crm.dataimport;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class DataImportDtos {

    private DataImportDtos() {}

    /**
     * A column of an import file, titled in the reader's language.
     *
     * @param kind    TEXT, EMAIL, CHOICE, DATE, TIME, NUMBER, YES_NO, PERSON or COMPANY
     * @param choices the accepted values of a CHOICE column
     */
    public record ColumnInfo(String key, String label, boolean required, String kind, List<String> choices) {}

    /** @param allowed whether the signed-in person may create these records */
    public record EntityInfo(String entity, boolean allowed, List<ColumnInfo> columns) {}

    /**
     * One line of the file after the check.
     *
     * @param line    its number in the file, the title line being 1
     * @param status  READY, DUPLICATE or ERROR
     * @param message why it is left out, when it is
     * @param values  its cells, by column key
     */
    public record PreviewRow(int line, String status, String message, Map<String, String> values) {}

    /**
     * What an import of this file would do, nothing being created.
     *
     * @param mapping  for each column key, the position of the file's column that fills it (absent: not imported)
     * @param missing  keys of the required columns no column of the file fills yet; while there is one, nothing is checked
     * @param rows     the first lines, the ones left out first
     */
    public record Preview(String entity, String fileName, List<String> headers, List<String> firstRow, Map<String, Integer> mapping,
                          List<String> missing, int total, int ready, int duplicates, int errors, List<PreviewRow> rows) {}

    /**
     * An import that ran.
     *
     * @param created  records it created
     * @param removed  of those, records an undo removed
     * @param kept     of those, records an undo left in place because something else uses them
     * @param status   DONE or UNDONE
     * @param canUndo  whether the signed-in person may remove what is left of it
     */
    public record Job(UUID id, String entity, String fileName, Instant createdAt, UUID ownerId, String ownerName, int totalRows,
                      int created, int duplicates, int errors, boolean hasErrorFile, String status, int removed, int kept,
                      boolean canUndo) {}

    /** A file to download. */
    public record Download(String fileName, String contentType, byte[] content) {}
}
