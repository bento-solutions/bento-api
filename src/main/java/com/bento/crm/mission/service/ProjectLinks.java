package com.bento.crm.mission.service;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

/**
 * Projects (the "mission" table) as the parent of invoices, tasks and tickets: checks a chosen project and
 * finds the project of a deal or a ticket, and each project's cost center. JDBC only, so any service can use
 * it without depending on MissionService.
 */
@Component
@RequiredArgsConstructor
public class ProjectLinks {

    private final JdbcTemplate jdbc;

    /** The chosen project, or an error when it is not one of the organization's live projects. */
    public UUID check(UUID orgId, UUID missionId) {
        if (missionId == null) return null;
        Long n = jdbc.queryForObject("SELECT count(*) FROM mission WHERE organization_id = ? AND id = ? AND deleted_at IS NULL",
                Long.class, orgId, missionId);
        if (n == null || n == 0) throw new IllegalArgumentException("Unknown project");
        return missionId;
    }

    /** The deal's project, or null. */
    public UUID ofDeal(UUID orgId, UUID dealId) {
        if (dealId == null) return null;
        List<UUID> ids = jdbc.queryForList("SELECT id FROM mission WHERE organization_id = ? AND deal_id = ? AND deleted_at IS NULL",
                UUID.class, orgId, dealId);
        return ids.isEmpty() ? null : ids.get(0);
    }

    /** The ticket's project, or null. */
    public UUID ofTicket(UUID orgId, UUID ticketId) {
        if (ticketId == null) return null;
        List<UUID> ids = jdbc.queryForList("SELECT mission_id FROM ticket WHERE organization_id = ? AND id = ? AND mission_id IS NOT NULL",
                UUID.class, orgId, ticketId);
        return ids.isEmpty() ? null : ids.get(0);
    }

    /** The project's own cost center (its oldest active one), or null. */
    public UUID costCenterOf(UUID orgId, UUID missionId) {
        if (missionId == null) return null;
        List<UUID> ids = jdbc.queryForList("SELECT id FROM ledger_cost_center WHERE organization_id = ? AND mission_id = ?"
                + " AND deleted_at IS NULL AND is_active ORDER BY created_at LIMIT 1", UUID.class, orgId, missionId);
        return ids.isEmpty() ? null : ids.get(0);
    }

    /**
     * The project a record keeps after a save: the one sent when the request names one (null there clears it),
     * else the one it had, else the project of the deal (or ticket) it belongs to.
     */
    public UUID resolve(UUID orgId, boolean sent, UUID requested, UUID current, UUID dealId, UUID ticketId) {
        if (sent && requested != null) return check(orgId, requested);
        UUID kept = sent ? null : current;
        if (kept != null) return kept;
        UUID fromDeal = ofDeal(orgId, dealId);
        return fromDeal != null ? fromDeal : ofTicket(orgId, ticketId);
    }

    /** Gives the project a cost center of its own (PRJ- and the start of its id) when it has none. */
    public void ensureCostCenter(UUID orgId, UUID missionId, String name) {
        jdbc.update("""
                INSERT INTO ledger_cost_center (organization_id, code, name, is_active, mission_id)
                SELECT ?, 'PRJ-' || UPPER(SUBSTRING(REPLACE(CAST(? AS text), '-', '') FROM 1 FOR 8)), LEFT(?, 160), TRUE, ?
                WHERE NOT EXISTS (SELECT 1 FROM ledger_cost_center WHERE organization_id = ? AND mission_id = ? AND deleted_at IS NULL)
                ON CONFLICT (organization_id, code) WHERE deleted_at IS NULL DO NOTHING
                """, orgId, missionId, name == null || name.isBlank() ? "Projet" : name, missionId, orgId, missionId);
    }
}
