package com.bento.crm.dataimport;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * What the lines of one file share while they are checked: the organization, its team and its companies (read once),
 * and whatever an importer wants to keep between two lines.
 */
final class ImportContext {

    private final UUID organizationId;
    private final JdbcTemplate jdbc;
    private final Map<String, Object> kept = new HashMap<>();
    private Map<String, List<UUID>> people;
    private Map<String, List<UUID>> companies;

    ImportContext(UUID organizationId, JdbcTemplate jdbc) {
        this.organizationId = organizationId;
        this.jdbc = jdbc;
    }

    UUID organizationId() {
        return organizationId;
    }

    JdbcTemplate jdbc() {
        return jdbc;
    }

    /** Something an importer reads once per file. */
    @SuppressWarnings("unchecked")
    <T> T once(String name, Supplier<T> loader) {
        return (T) kept.computeIfAbsent(name, k -> loader.get());
    }

    /** Active team members whose name or e-mail address is {@code text}. */
    List<UUID> people(String text) {
        if (people == null) {
            people = new HashMap<>();
            jdbc.query("SELECT id, email, display_name FROM app_user WHERE organization_id = ? AND deleted_at IS NULL"
                    + " AND is_active", rs -> {
                UUID id = rs.getObject("id", UUID.class);
                add(people, rs.getString("email"), id);
                add(people, rs.getString("display_name"), id);
            }, organizationId);
        }
        return people.getOrDefault(ImportColumn.norm(text), List.of());
    }

    /** Companies (leads, prospects, customers, suppliers) named {@code text}. */
    List<UUID> companies(String text) {
        if (companies == null) {
            companies = new HashMap<>();
            jdbc.query("SELECT id, name FROM partner WHERE organization_id = ? AND deleted_at IS NULL", rs -> {
                add(companies, rs.getString("name"), rs.getObject("id", UUID.class));
            }, organizationId);
        }
        return companies.getOrDefault(ImportColumn.norm(text), List.of());
    }

    private static void add(Map<String, List<UUID>> map, String name, UUID id) {
        String key = ImportColumn.norm(name);
        if (key.isEmpty()) return;
        List<UUID> ids = map.computeIfAbsent(key, k -> new ArrayList<>());
        if (!ids.contains(id)) ids.add(id);
    }
}
