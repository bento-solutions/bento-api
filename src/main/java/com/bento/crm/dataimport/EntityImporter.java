package com.bento.crm.dataimport;

import java.util.List;
import java.util.UUID;

/**
 * Imports one kind of record. An importer only reads a line and hands it to the service that creates the same
 * record by hand, so an imported record passes the same checks and has the same effects as one typed in.
 */
interface EntityImporter {

    /** What an undo did with one record. */
    enum Undone {
        REMOVED,
        /** Already deleted by someone. */
        GONE,
        /** Still used by something created since; left in place. */
        KEPT
    }

    /**
     * A line that can be created.
     *
     * @param key     what makes two lines the same record (compared within the file)
     * @param exists  the record is already in Bento
     * @param request what {@link #create} is given
     */
    record Prepared(String key, boolean exists, Object request) {}

    /** COMPANIES, CONTACTS, PRODUCTS, TASKS or EVENTS. */
    String entity();

    List<ImportColumn> columns();

    /** Lines of the sample file, in the order of {@link #columns}; a choice is written as its stored value. */
    List<List<String>> examples();

    /** Whether the signed-in person may create these records by hand. */
    boolean mayImport();

    /** Whether the signed-in person may delete these records by hand. */
    boolean mayUndo();

    /** Checks one line; problems are noted on the row. {@code null} when the line has a problem. */
    Prepared prepare(ImportRow row, ImportContext ctx);

    /** Creates the record and returns its id. */
    UUID create(Object request);

    Undone undo(UUID id);
}
