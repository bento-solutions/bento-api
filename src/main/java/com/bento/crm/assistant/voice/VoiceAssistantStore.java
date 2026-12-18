package com.bento.crm.assistant.voice;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** The voice assistant's settings per organization and its usage log. Months are counted in UTC. */
@Repository
public class VoiceAssistantStore {

    private final JdbcTemplate jdbc;
    private final VoiceAssistantProperties props;

    public VoiceAssistantStore(JdbcTemplate jdbc, VoiceAssistantProperties props) {
        this.jdbc = jdbc;
        this.props = props;
    }

    public record Settings(boolean enabled, BigDecimal monthlyBudgetUsd, Set<UUID> userIds) {
    }

    public record Usage(UUID userId, String kind, String model, int inputTokens, int cachedInputTokens,
                        int outputTokens, BigDecimal costUsd) {
    }

    public Settings settings(UUID orgId) {
        List<Settings> rows = jdbc.query(
                "SELECT enabled, monthly_budget_usd FROM voice_assistant_settings WHERE organization_id = ?",
                (rs, i) -> new Settings(rs.getBoolean(1), rs.getBigDecimal(2), Set.of()), orgId);
        Set<UUID> users = new HashSet<>(jdbc.queryForList(
                "SELECT user_id FROM voice_assistant_user WHERE organization_id = ?", UUID.class, orgId));
        if (rows.isEmpty()) {
            return new Settings(false, props.getDefaultMonthlyBudgetUsd(), users);
        }
        return new Settings(rows.get(0).enabled(), rows.get(0).monthlyBudgetUsd(), users);
    }

    @Transactional
    public void save(UUID orgId, Settings settings, UUID by) {
        jdbc.update("""
                INSERT INTO voice_assistant_settings (organization_id, enabled, monthly_budget_usd, updated_at, updated_by)
                VALUES (?, ?, ?, CURRENT_TIMESTAMP, ?)
                ON CONFLICT (organization_id) DO UPDATE SET enabled = EXCLUDED.enabled,
                    monthly_budget_usd = EXCLUDED.monthly_budget_usd, updated_at = CURRENT_TIMESTAMP, updated_by = EXCLUDED.updated_by
                """, orgId, settings.enabled(), settings.monthlyBudgetUsd(), by);
        jdbc.update("DELETE FROM voice_assistant_user WHERE organization_id = ?", orgId);
        for (UUID user : settings.userIds()) {
            jdbc.update("INSERT INTO voice_assistant_user (organization_id, user_id) VALUES (?, ?)", orgId, user);
        }
    }

    public void record(UUID orgId, Usage usage) {
        jdbc.update("""
                INSERT INTO voice_assistant_usage (organization_id, user_id, kind, model, input_tokens,
                    cached_input_tokens, output_tokens, cost_usd) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """, orgId, usage.userId(), usage.kind(), usage.model(), usage.inputTokens(),
                usage.cachedInputTokens(), usage.outputTokens(), usage.costUsd());
    }

    // ── Conversations ──

    public record SavedConversation(UUID id, UUID organizationId, UUID userId, String messages, String state, Instant lastUsed) {
    }

    public void saveConversation(SavedConversation c) {
        jdbc.update("""
                INSERT INTO voice_assistant_conversation (id, organization_id, user_id, messages, state, last_used)
                VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT (id) DO UPDATE SET messages = EXCLUDED.messages, state = EXCLUDED.state, last_used = EXCLUDED.last_used
                """, c.id(), c.organizationId(), c.userId(), c.messages(), c.state(), Timestamp.from(c.lastUsed()));
    }

    /** A conversation by id, only for its own user in the same organization. */
    public SavedConversation loadConversation(UUID id, UUID orgId, UUID userId) {
        List<SavedConversation> rows = jdbc.query(
                "SELECT id, organization_id, user_id, messages, state, last_used FROM voice_assistant_conversation"
                        + " WHERE id = ? AND organization_id = ? AND user_id = ?",
                (rs, i) -> new SavedConversation(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class),
                        rs.getString(4), rs.getString(5), rs.getTimestamp(6).toInstant()), id, orgId, userId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public void deleteConversation(UUID id) {
        jdbc.update("DELETE FROM voice_assistant_conversation WHERE id = ?", id);
    }

    public void deleteConversationsIdleSince(Instant before) {
        jdbc.update("DELETE FROM voice_assistant_conversation WHERE last_used < ?", Timestamp.from(before));
    }

    /** Spent this month (UTC), in US dollars. */
    public BigDecimal spentThisMonth(UUID orgId) {
        BigDecimal spent = jdbc.queryForObject(
                "SELECT COALESCE(SUM(cost_usd), 0) FROM voice_assistant_usage WHERE organization_id = ? AND created_at >= ?",
                BigDecimal.class, orgId, monthStart());
        return spent == null ? BigDecimal.ZERO : spent;
    }

    /** This month's requests and cost per user. */
    public Map<UUID, Map<String, Object>> usageByUserThisMonth(UUID orgId) {
        Map<UUID, Map<String, Object>> out = new LinkedHashMap<>();
        jdbc.query("""
                SELECT user_id, COUNT(*) FILTER (WHERE kind IN ('ask', 'confirm')) AS calls,
                       COALESCE(SUM(input_tokens), 0), COALESCE(SUM(cached_input_tokens), 0),
                       COALESCE(SUM(output_tokens), 0), COALESCE(SUM(cost_usd), 0)
                FROM voice_assistant_usage WHERE organization_id = ? AND created_at >= ?
                GROUP BY user_id ORDER BY 6 DESC
                """, rs -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("modelCalls", rs.getLong(2));
            row.put("inputTokens", rs.getLong(3));
            row.put("cachedInputTokens", rs.getLong(4));
            row.put("outputTokens", rs.getLong(5));
            row.put("costUsd", rs.getBigDecimal(6));
            out.put(rs.getObject(1, UUID.class), row);
        }, orgId, monthStart());
        return out;
    }

    private static Timestamp monthStart() {
        Instant start = YearMonth.now(ZoneOffset.UTC).atDay(1).atStartOfDay().toInstant(ZoneOffset.UTC);
        return Timestamp.from(start);
    }
}
