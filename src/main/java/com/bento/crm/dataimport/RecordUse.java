package com.bento.crm.dataimport;

import com.bento.crm.common.model.RelatedEntityType;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Whether anything points at a record. Undoing an import must not take a company away from under an invoice
 * raised since, so a record something else uses is left in place.
 *
 * <p>The tables are read from the database's own foreign keys rather than listed here, so a module added later is
 * covered without touching this class. Rows that go away with the record itself (ON DELETE CASCADE: a company's
 * contacts, its activity) do not count.
 */
@Component
@RequiredArgsConstructor
class RecordUse {

    private record Ref(String table, String column) {}

    private final JdbcTemplate jdbc;
    private final Map<String, List<Ref>> foreignKeys = new ConcurrentHashMap<>();
    private volatile List<String> linkTables;

    /**
     * @param table the record's table
     * @param link  how tasks, events and tickets point at such a record, or {@code null} when they cannot
     */
    boolean inUse(String table, UUID id, RelatedEntityType link) {
        for (Ref ref : foreignKeys.computeIfAbsent(table, this::references)) {
            Boolean used = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM " + ref.table() + " WHERE " + ref.column() + " = ?)",
                    Boolean.class, id);
            if (Boolean.TRUE.equals(used)) return true;
        }
        if (link != null) {
            for (String t : linkTables()) {
                Boolean used = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM " + t
                        + " WHERE related_entity_type = ? AND related_entity_id = ? AND deleted_at IS NULL)", Boolean.class, link.name(), id);
                if (Boolean.TRUE.equals(used)) return true;
            }
        }
        return false;
    }

    /** Whether a row of {@code table} points at the record through {@code column}: for links that go with their record when it is deleted. */
    boolean hasRows(String table, String column, UUID id) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM " + table + " WHERE " + column + " = ?)", Boolean.class, id));
    }

    private List<Ref> references(String table) {
        return jdbc.query("""
                SELECT quote_ident(t.relname) AS tbl, quote_ident(a.attname) AS col
                FROM pg_constraint c
                JOIN pg_class t ON t.oid = c.conrelid
                JOIN pg_namespace n ON n.oid = t.relnamespace AND n.nspname = current_schema()
                JOIN unnest(c.conkey) AS k(attnum) ON TRUE
                JOIN pg_attribute a ON a.attrelid = c.conrelid AND a.attnum = k.attnum
                WHERE c.contype = 'f' AND c.confrelid = to_regclass(?) AND c.confdeltype <> 'c'
                  AND a.attname <> 'organization_id'
                """, (rs, i) -> new Ref(rs.getString("tbl"), rs.getString("col")), table);
    }

    /** Tables holding the polymorphic pointer of tasks, events and tickets, and a soft delete. */
    private List<String> linkTables() {
        List<String> tables = linkTables;
        if (tables == null) {
            tables = jdbc.queryForList("""
                    SELECT quote_ident(c.table_name) FROM information_schema.columns c
                    WHERE c.table_schema = current_schema() AND c.column_name = 'related_entity_id'
                      AND EXISTS (SELECT 1 FROM information_schema.columns x WHERE x.table_schema = c.table_schema
                                  AND x.table_name = c.table_name AND x.column_name = 'related_entity_type')
                      AND EXISTS (SELECT 1 FROM information_schema.columns x WHERE x.table_schema = c.table_schema
                                  AND x.table_name = c.table_name AND x.column_name = 'deleted_at')
                    """, String.class);
            linkTables = tables;
        }
        return tables;
    }
}
