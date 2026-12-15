package com.bento.crm.access;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class AccessDtos {

    private AccessDtos() {
    }

    /** An access role as the screen shows it: its area and the permissions it grants. */
    public record AccessRoleView(String code, String area, List<String> permissions) {
    }

    /**
     * A job role. {@code name} is null on a built-in job role (the screen translates its code). {@code changed} says a
     * built-in job role no longer has Bento's default access roles; {@code defaults} are those defaults.
     */
    public record JobRole(UUID id, String code, String name, String description, List<String> accessRoles,
                          boolean builtIn, boolean archived, boolean locked, boolean changed, List<String> defaults,
                          int users) {
    }

    /**
     * A user's access. Without a job role ({@code jobRoleId} null) the user keeps the rights of their Bento role
     * ({@code role}). {@code accessRoles} are the effective access roles, {@code permissions} what they add up to.
     */
    public record UserAccess(UUID id, String displayName, String email, String role, boolean active, UUID jobRoleId,
                             String jobRoleCode, List<String> added, List<String> removed, List<String> accessRoles,
                             List<String> permissions, boolean self, boolean editable) {
    }

    public record Overview(List<UserAccess> users, List<JobRole> jobRoles, List<AccessRoleView> accessRoles,
                           List<String> myPermissions) {
    }

    /** Gives a user a job role, with access roles added to or removed from its defaults for that user only. */
    public record AssignRequest(UUID jobRoleId, List<String> added, List<String> removed) {
    }

    public record JobRoleRequest(String name, String description, List<String> accessRoles) {
    }

    public record AuditEntry(UUID id, String action, UUID actorId, String actorName, UUID userId, String userName,
                             UUID jobRoleId, String jobRoleCode, String jobRoleName, String before, String after,
                             Instant at) {
    }
}
