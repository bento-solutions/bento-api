package com.bento.crm.identity.repository;

import com.bento.crm.identity.model.AppUser;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface AppUserRepository extends JpaRepository<AppUser, UUID> {

    @Query("SELECT u FROM AppUser u WHERE u.organizationId = :organizationId AND lower(u.email) = lower(:email)")
    Optional<AppUser> findByOrganizationIdAndEmail(@Param("organizationId") UUID organizationId, @Param("email") String email);

    @Query(value = "SELECT * FROM app_user u WHERE u.organization_id = :organizationId AND lower(u.email) = lower(:email)", nativeQuery = true)
    Optional<AppUser> findByOrganizationIdAndEmailAcrossOrganizations(@Param("organizationId") UUID organizationId, @Param("email") String email);

    /**
     * Every Membership of one Account, in any Organization. Like {@link #findAllByEmailAcrossOrganizations}
     * it deliberately crosses tenants: it is how a person's Organizations are found at sign-in and
     * in the switcher.
     */
    @Query(value = "SELECT * FROM app_user u WHERE u.account_id = :accountId ORDER BY u.last_active_at DESC NULLS LAST, u.created_at",
            nativeQuery = true)
    List<AppUser> findAllByAccountIdAcrossOrganizations(@Param("accountId") UUID accountId);

    @Query(value = "SELECT * FROM app_user u WHERE u.account_id = :accountId AND u.organization_id = :organizationId",
            nativeQuery = true)
    Optional<AppUser> findByAccountIdAndOrganizationIdAcrossOrganizations(@Param("accountId") UUID accountId,
                                                                           @Param("organizationId") UUID organizationId);


    /**
     * Cross-tenant lookup by email, used only by the login and signup paths.
     *
     * <p>Email is unique per organization, not globally, so this can legitimately return more
     * than one row — the same person may hold accounts in several tenants. Login disambiguates
     * by password; signup uses it to reject an address that is already in use.
     *
     * <p>Deliberately not org-scoped, which is why it is spelled out here rather than being one
     * more caller of a generic finder: it is the only query in the application that is allowed to
     * cross tenants, and it must stay easy to spot in review.
     */
    @Query(value = "SELECT * FROM app_user u WHERE lower(u.email) = lower(:email) ORDER BY u.created_at", nativeQuery = true)
    List<AppUser> findAllByEmailAcrossOrganizations(@Param("email") String email);

    @Query("SELECT u FROM AppUser u WHERE u.organizationId = :organizationId AND u.isActive = true")
    List<AppUser> findActiveByOrganizationId(@Param("organizationId") UUID organizationId);

    /**
     * The Organization's active admins, locked until the transaction ends. Postgres re-checks the
     * condition after waiting on a lock, so an admin demoted by a transaction that committed in the
     * meantime is no longer returned. Rows are locked in id order, so two callers can't each hold
     * one admin and wait for the other's.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT u FROM AppUser u WHERE u.organizationId = :organizationId AND u.role = 'ADMIN' AND u.isActive = true ORDER BY u.id")
    List<AppUser> lockActiveAdmins(@Param("organizationId") UUID organizationId);

    @Query("SELECT u FROM AppUser u WHERE u.organizationId = :organizationId")
    List<AppUser> findByOrganizationId(@Param("organizationId") UUID organizationId);

    @Query("SELECT u FROM AppUser u WHERE u.organizationId = :organizationId")
    Page<AppUser> findByOrganizationId(@Param("organizationId") UUID organizationId, Pageable pageable);

    @Query("SELECT u FROM AppUser u WHERE u.organizationId = :organizationId AND u.id = :id")
    Optional<AppUser> findByOrganizationIdAndId(@Param("organizationId") UUID organizationId, @Param("id") UUID id);

    @Query("SELECT COUNT(u) FROM AppUser u WHERE u.organizationId = :organizationId AND u.id IN :ids")
    long countByOrganizationIdAndIdIn(@Param("organizationId") UUID organizationId, @Param("ids") Collection<UUID> ids);
}
