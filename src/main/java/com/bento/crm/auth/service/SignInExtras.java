package com.bento.crm.auth.service;

import com.bento.crm.access.AccessService;
import com.bento.crm.identity.dto.UserResponseDto;
import com.bento.crm.payroll.HrTimeService;
import com.bento.crm.payroll.RecruitmentService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.UUID;
import java.util.function.Supplier;

/**
 * What HR adds to a session: linking an invited employee, and which HR screens to show. None of it decides who may
 * sign in, so a failure here is logged and left out (the next refresh tries again) instead of blocking the sign-in.
 *
 * <p>The person's permissions are not an extra: they are read outside this class and a failure there still refuses the
 * session, since guessing them could give someone more rights than their job role.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class SignInExtras {

    private final AccessService accessService;
    /** Providers: the payroll services sit above auth, so this stays out of the start-up graph. */
    private final ObjectProvider<HrTimeService> hrTime;
    private final ObjectProvider<RecruitmentService> recruitment;
    private final JdbcTemplate jdbc;

    /** An employee invited from their profile is linked to it, with the Employee job role, at their first sign-in. */
    public void claimInvitedEmployee(UUID orgId, UUID userId) {
        optional("link the invited employee", userId, null, () -> {
            accessService.claimInvitedEmployee(orgId, userId);
            return null;
        });
    }

    /** The job role's name and the manager flags the screens use. */
    public void describe(UserResponseDto dto, UUID orgId, UUID userId) {
        dto.setJobRole(optional("read the job role", userId, null, () -> accessService.jobRoleCode(orgId, userId)));
        dto.setTeamManager(optional("read the team", userId, false, () -> hrTime.getObject().managesTeam(orgId, userId)));
        dto.setHiringManager(optional("read the openings", userId, false, () -> recruitment.getObject().followsOpenings(orgId, userId)));
    }

    /**
     * PostgreSQL refuses every statement after a failed one until the transaction rolls back, so inside a transaction the
     * work runs behind a savepoint: only its own changes are undone and the session can still be saved. The work must not
     * go through a @Transactional method, which would mark the whole transaction for rollback.
     */
    private <T> T optional(String what, UUID userId, T fallback, Supplier<T> work) {
        boolean inTransaction = TransactionSynchronizationManager.isActualTransactionActive();
        if (inTransaction) jdbc.execute("SAVEPOINT sign_in_extra");
        try {
            T value = work.get();
            if (inTransaction) jdbc.execute("RELEASE SAVEPOINT sign_in_extra");
            return value;
        } catch (RuntimeException e) {
            log.error("Sign-in of user {} goes on without HR extras: could not {}", userId, what, e);
            if (inTransaction) {
                jdbc.execute("ROLLBACK TO SAVEPOINT sign_in_extra");
                jdbc.execute("RELEASE SAVEPOINT sign_in_extra");
            }
            return fallback;
        }
    }
}
