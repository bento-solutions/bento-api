package com.bento.crm.payroll;

import com.bento.crm.common.context.TenantContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Every night, the same purge as HR's button for the rejected candidates kept past CANDIDATE_RETENTION_MONTHS. An
 * organization that has not set the period keeps everything.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class CandidateRetentionJob {

    private final JdbcTemplate jdbc;
    private final RecruitmentService recruitment;

    @Scheduled(cron = "${app.hr.candidate-retention.cron:0 40 2 * * *}", zone = "Africa/Casablanca")
    public void run() {
        for (UUID orgId : jdbc.queryForList("SELECT DISTINCT organization_id FROM hr_candidate WHERE stage = 'REJECTED' AND purged_at IS NULL",
                UUID.class)) {
            TenantContext.setCurrentOrganizationId(orgId);
            try {
                int n = recruitment.purgeRejected();
                if (n > 0) log.info("{} rejected candidate(s) purged after the retention period, organization {}", n, orgId);
            } catch (RuntimeException e) {
                // One organization's failure does not stop the others; it is tried again the next night.
                log.error("Candidate retention failed for organization {}", orgId, e);
            } finally {
                TenantContext.clear();
            }
        }
    }
}
