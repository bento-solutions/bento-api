package com.bento.crm.access;

import com.bento.crm.common.context.TenantContext;
import com.bento.crm.common.exception.ResourceNotFoundException;
import com.bento.crm.common.model.Permission;
import com.bento.crm.common.model.UserRole;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * HR plan step 4a. A user's rights come from their job role's access roles, plus or minus the access roles an admin
 * added or removed for them. A user without a job role keeps the rights of their Bento role, so nothing changes for
 * anyone until an admin assigns one. The guards: no one changes their own access, no one grants a right they don't
 * hold or changes someone who holds more than they do, and one active user can always still manage access.
 */
@Service
@RequiredArgsConstructor
public class AccessService {

    /** The job role no one can change: it always has every access role, so the organization can't lock itself out. */
    static final String ADMINISTRATOR = "ADMINISTRATOR";

    private final JdbcTemplate jdbc;

    private static UUID org() {
        return TenantContext.getCurrentOrganizationId();
    }

    // ── Rights at sign-in ──

    /** The permissions a user's next access token carries. */
    public Set<Permission> permissions(UUID orgId, UUID userId, UserRole role) {
        List<Row> rows = jdbc.query("""
                SELECT u.id, u.display_name, u.email, u.role, u.is_active, au.job_role_id, au.added_roles, au.removed_roles,
                       jr.code AS job_code, jr.access_roles
                FROM app_user u
                LEFT JOIN access_user au ON au.user_id = u.id AND au.organization_id = u.organization_id
                LEFT JOIN access_job_role jr ON jr.id = au.job_role_id
                WHERE u.organization_id = ? AND u.id = ?""", (rs, i) -> row(rs), orgId, userId);
        if (rows.isEmpty()) return role == null ? EnumSet.noneOf(Permission.class) : Permission.forRole(role);
        Row r = rows.get(0);
        return r.jobRoleId == null ? Permission.forRole(role != null ? role : r.role) : AccessCatalog.permissions(r.accessRoles());
    }

    /**
     * HR step 4: someone who accepted the invitation HR sent from an employee's profile is linked to that employee at
     * their first sign-in, and, if no admin has set their access yet, gets the Employee job role (Pointage only).
     * Logged with no actor: Bento did it on HR's invitation. Runs in the caller's transaction and is not @Transactional
     * itself: the caller (SignInExtras) undoes only this when it fails, and still opens the session.
     */
    public void claimInvitedEmployee(UUID orgId, UUID userId) {
        List<UUID> linked = jdbc.queryForList("""
                UPDATE employee e SET user_id = i.accepted_user_id, updated_at = now() FROM user_invitation i
                WHERE e.invitation_id = i.id AND i.accepted_user_id = ? AND e.organization_id = ? AND e.user_id IS NULL
                    AND e.deleted_at IS NULL
                    AND NOT EXISTS (SELECT 1 FROM employee x WHERE x.organization_id = e.organization_id AND x.user_id = i.accepted_user_id
                                    AND x.deleted_at IS NULL)
                RETURNING e.id""", UUID.class, userId, orgId);
        if (linked.isEmpty()) return;
        Integer set = jdbc.queryForObject("SELECT count(*) FROM access_user WHERE user_id = ?", Integer.class, userId);
        if (set != null && set > 0) return;
        ensureJobRoles(orgId);
        UUID employee = jdbc.queryForObject("SELECT id FROM access_job_role WHERE organization_id = ? AND code = 'EMPLOYEE'", UUID.class, orgId);
        String role = jdbc.queryForObject("SELECT role FROM app_user WHERE id = ?", String.class, userId);
        jdbc.update("INSERT INTO access_user (user_id, organization_id, job_role_id, added_roles, removed_roles, updated_at) "
                + "VALUES (?, ?, ?, '', '', now())", userId, orgId, employee);
        audit(orgId, null, "USER_ACCESS", userId, employee, "ROLE:" + role, "EMPLOYEE");
    }

    /**
     * Someone deactivated comes back through a new invitation: the job role and access roles they had before are dropped,
     * so they return with the invitation's role only. Logged with no actor. Runs in the caller's transaction.
     */
    public void dropAccessOnReturn(UUID orgId, UUID userId, UserRole invitedAs) {
        Row before = find(users(orgId, false), userId);
        if (before.jobRoleId == null) return;
        jdbc.update("DELETE FROM access_user WHERE organization_id = ? AND user_id = ?", orgId, userId);
        audit(orgId, null, "USER_ACCESS", userId, null, describe(before), "ROLE:" + invitedAs.name());
    }

    /** The job role code of a user, or null when they keep their Bento role's rights. */
    public String jobRoleCode(UUID orgId, UUID userId) {
        List<String> codes = jdbc.queryForList("""
                SELECT jr.code FROM access_user au JOIN access_job_role jr ON jr.id = au.job_role_id
                WHERE au.organization_id = ? AND au.user_id = ?""", String.class, orgId, userId);
        return codes.isEmpty() ? null : codes.get(0);
    }

    // ── Reading ──

    @Transactional
    public AccessDtos.Overview overview() {
        UUID org = org();
        ensureJobRoles(org);
        UUID me = actor();
        Set<String> mine = actorAuthorities();
        List<AccessDtos.UserAccess> users = new ArrayList<>();
        for (Row r : users(org, false)) {
            Set<String> perms = names(r.permissions());
            users.add(new AccessDtos.UserAccess(r.id, r.name, r.email, r.role.name(), r.active, r.jobRoleId, r.jobCode,
                    r.added, r.removed, List.copyOf(r.jobRoleId == null ? Set.of() : r.accessRoles()), sorted(perms),
                    r.id.equals(me), !r.id.equals(me) && mine.containsAll(perms)));
        }
        List<AccessDtos.AccessRoleView> roles = AccessCatalog.roles().stream()
                .map(a -> new AccessDtos.AccessRoleView(a.code(), a.area(), sorted(names(a.permissions()))))
                .toList();
        return new AccessDtos.Overview(users, jobRoles(org), roles, sorted(mine));
    }

    public List<AccessDtos.JobRole> jobRoles() {
        UUID org = org();
        ensureJobRoles(org);
        return jobRoles(org);
    }

    public List<AccessDtos.AuditEntry> audit(int limit) {
        return jdbc.query("""
                SELECT a.id, a.action, a.actor_id, actor.display_name AS actor_name, a.user_id, target.display_name AS user_name,
                       a.job_role_id, jr.code AS job_code, jr.name AS job_name, a.before_value, a.after_value, a.created_at
                FROM access_audit a
                LEFT JOIN app_user actor ON actor.id = a.actor_id
                LEFT JOIN app_user target ON target.id = a.user_id
                LEFT JOIN access_job_role jr ON jr.id = a.job_role_id
                WHERE a.organization_id = ?
                ORDER BY a.created_at DESC LIMIT ?""", (rs, i) -> new AccessDtos.AuditEntry(
                rs.getObject("id", UUID.class), rs.getString("action"), rs.getObject("actor_id", UUID.class),
                rs.getString("actor_name"), rs.getObject("user_id", UUID.class), rs.getString("user_name"),
                rs.getObject("job_role_id", UUID.class), rs.getString("job_code"), rs.getString("job_name"),
                rs.getString("before_value"), rs.getString("after_value"), rs.getTimestamp("created_at").toInstant()),
                org(), Math.max(1, Math.min(limit, 500)));
    }

    // ── A user's access ──

    @Transactional
    public AccessDtos.UserAccess assign(UUID userId, AccessDtos.AssignRequest req) {
        UUID org = org();
        ensureJobRoles(org);
        UUID me = requireActor();
        if (req == null || req.jobRoleId() == null) throw new IllegalArgumentException("Choose a job role");
        List<Row> all = lockUsers(org);
        Row target = find(all, userId);
        guardTarget(me, target);

        JobRoleRow job = jobRole(org, req.jobRoleId());
        if (job.archived && !job.id.equals(target.jobRoleId)) throw new IllegalArgumentException("This job role is archived");
        Set<String> added = codes(req.added(), "added");
        Set<String> removed = codes(req.removed(), "removed");
        added.removeAll(job.accessRoles);
        removed.retainAll(job.accessRoles);

        Row after = target.with(job.id, job.code, job.accessRoles, List.copyOf(added), List.copyOf(removed));
        guardGrant(after.permissions());
        guardManagerRemains(all, after);

        String before = describe(target);
        jdbc.update("""
                INSERT INTO access_user (user_id, organization_id, job_role_id, added_roles, removed_roles, updated_at, updated_by)
                VALUES (?, ?, ?, ?, ?, now(), ?)
                ON CONFLICT (user_id) DO UPDATE SET job_role_id = EXCLUDED.job_role_id, added_roles = EXCLUDED.added_roles,
                    removed_roles = EXCLUDED.removed_roles, updated_at = now(), updated_by = EXCLUDED.updated_by""",
                userId, org, job.id, join(added), join(removed), me);
        audit(org, me, "USER_ACCESS", userId, job.id, before, describe(after));
        return user(org, userId, me);
    }

    /** Takes the job role away: the user keeps the rights of their Bento role again. */
    @Transactional
    public AccessDtos.UserAccess clear(UUID userId) {
        UUID org = org();
        UUID me = requireActor();
        List<Row> all = lockUsers(org);
        Row target = find(all, userId);
        guardTarget(me, target);
        if (target.jobRoleId == null) return user(org, userId, me);
        Row after = target.with(null, null, List.of(), List.of(), List.of());
        guardGrant(after.permissions());
        guardManagerRemains(all, after);
        jdbc.update("DELETE FROM access_user WHERE organization_id = ? AND user_id = ?", org, userId);
        audit(org, me, "USER_ACCESS", userId, null, describe(target), describe(after));
        return user(org, userId, me);
    }

    // ── Job roles ──

    @Transactional
    public AccessDtos.JobRole createJobRole(AccessDtos.JobRoleRequest req) {
        UUID org = org();
        ensureJobRoles(org);
        UUID me = requireActor();
        String name = name(req);
        Set<String> roles = codes(req.accessRoles(), "access");
        guardGrant(AccessCatalog.permissions(roles));
        String code = "CUSTOM_" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
        UUID id = jdbc.queryForObject("""
                INSERT INTO access_job_role (organization_id, code, name, description, access_roles, built_in, updated_by)
                VALUES (?, ?, ?, ?, ?, FALSE, ?) RETURNING id""", UUID.class, org, code, name, trim(req.description()),
                join(roles), me);
        audit(org, me, "JOB_ROLE_CREATED", null, id, null, name + ": " + join(roles));
        return findJob(jobRoles(org), id);
    }

    @Transactional
    public AccessDtos.JobRole updateJobRole(UUID id, AccessDtos.JobRoleRequest req) {
        UUID org = org();
        ensureJobRoles(org);
        UUID me = requireActor();
        JobRoleRow job = jobRole(org, id);
        if (ADMINISTRATOR.equals(job.code)) throw new IllegalArgumentException("The Administrator job role always has every access role");
        if (req == null) throw new IllegalArgumentException("Nothing to change");
        Set<String> roles = codes(req.accessRoles(), "access");
        guardGrant(AccessCatalog.permissions(roles));
        guardGrant(AccessCatalog.permissions(job.accessRoles));
        String name = job.builtIn ? null : name(req);
        changeJobRole(org, me, job, name, job.builtIn ? job.description : trim(req.description()), roles, "JOB_ROLE_CHANGED");
        return findJob(jobRoles(org), id);
    }

    /** A built-in job role gets Bento's default access roles back. */
    @Transactional
    public AccessDtos.JobRole resetJobRole(UUID id) {
        UUID org = org();
        ensureJobRoles(org);
        UUID me = requireActor();
        JobRoleRow job = jobRole(org, id);
        AccessCatalog.JobRoleDefault def = AccessCatalog.jobRole(job.code);
        if (!job.builtIn || def == null) throw new IllegalArgumentException("Only a built-in job role has defaults to go back to");
        Set<String> roles = new LinkedHashSet<>(def.accessRoles());
        guardGrant(AccessCatalog.permissions(roles));
        guardGrant(AccessCatalog.permissions(job.accessRoles));
        changeJobRole(org, me, job, null, job.description, roles, "JOB_ROLE_RESET");
        return findJob(jobRoles(org), id);
    }

    @Transactional
    public void archiveJobRole(UUID id) {
        UUID org = org();
        UUID me = requireActor();
        JobRoleRow job = jobRole(org, id);
        if (job.builtIn) throw new IllegalArgumentException("A built-in job role can't be archived");
        Integer users = jdbc.queryForObject("SELECT count(*) FROM access_user WHERE job_role_id = ?", Integer.class, id);
        if (users != null && users > 0) {
            throw new IllegalStateException("Give its " + users + " user(s) another job role before archiving it");
        }
        jdbc.update("UPDATE access_job_role SET archived = TRUE, updated_at = now(), updated_by = ? WHERE id = ?", me, id);
        audit(org, me, "JOB_ROLE_ARCHIVED", null, id, join(job.accessRoles), null);
    }

    private void changeJobRole(UUID org, UUID me, JobRoleRow job, String name, String description, Set<String> roles,
                               String action) {
        List<Row> all = lockUsers(org);
        // Everyone with this job role gets its new access roles; check that someone can still manage access.
        List<Row> after = all.stream()
                .map(r -> job.id.equals(r.jobRoleId) ? r.with(job.id, job.code, roles, r.added, r.removed) : r)
                .toList();
        if (after.stream().noneMatch(r -> r.active && r.permissions().contains(Permission.ACCESS_MANAGE))) {
            throw new IllegalStateException("No one could manage access any more. Keep Users and access for at least one active user.");
        }
        jdbc.update("""
                UPDATE access_job_role SET name = ?, description = ?, access_roles = ?, updated_at = now(), updated_by = ?
                WHERE id = ?""", name, description, join(roles), me, job.id);
        audit(org, me, action, null, job.id, join(job.accessRoles), join(roles));
    }

    // ── Guards ──

    /** Inviting someone with a Bento role: it may not grant a right the inviter doesn't hold. */
    public void guardRoleGrant(UserRole role) {
        guardGrant(Permission.forRole(role));
    }

    /**
     * Whether the caller could send an invitation with this Bento role: USERS_WRITE, and no right they don't hold. An
     * invitation's link gives whoever opens it that role, so only they get to see it.
     */
    public boolean mayInvite(UserRole role) {
        Set<String> held = actorAuthorities();
        return held.contains(Permission.USERS_WRITE.getAuthority()) && held.containsAll(names(Permission.forRole(role)));
    }

    /** Changing a user's Bento role: neither to a role with rights the actor doesn't hold, nor of a user who has more. */
    public void guardRoleChange(UUID userId, UserRole newRole) {
        Row target = find(users(org(), false), userId);
        if (target.role == newRole) return; // the user form sends the role with every edit
        guardGrant(Permission.forRole(target.role));
        guardGrant(target.permissions());
        guardGrant(Permission.forRole(newRole));
    }

    private void guardTarget(UUID me, Row target) {
        if (target.id.equals(me)) throw new AccessDeniedException("You can't change your own access");
        if (!actorAuthorities().containsAll(names(target.permissions()))) {
            throw new AccessDeniedException("This user has rights you don't have, so you can't change their access");
        }
    }

    /** No one grants a right they don't hold themselves. */
    private void guardGrant(Set<Permission> granted) {
        Set<String> missing = new LinkedHashSet<>(names(granted));
        missing.removeAll(actorAuthorities());
        if (!missing.isEmpty()) {
            throw new AccessDeniedException("You can't grant rights you don't have: " + String.join(", ", sorted(missing)));
        }
    }

    private static void guardManagerRemains(List<Row> all, Row after) {
        boolean remains = all.stream()
                .map(r -> r.id.equals(after.id) ? after : r)
                .anyMatch(r -> r.active && r.permissions().contains(Permission.ACCESS_MANAGE));
        if (!remains) {
            throw new IllegalStateException("No one could manage access any more. Keep Users and access for at least one active user.");
        }
    }

    // ── Helpers ──

    /** Copies Bento's built-in job roles into the organization the first time it needs them. */
    void ensureJobRoles(UUID org) {
        for (AccessCatalog.JobRoleDefault def : AccessCatalog.JOB_ROLES) {
            jdbc.update("""
                    INSERT INTO access_job_role (organization_id, code, access_roles, built_in) VALUES (?, ?, ?, TRUE)
                    ON CONFLICT (organization_id, code) DO NOTHING""", org, def.code(), join(def.accessRoles()));
        }
        // The Administrator job role always follows the catalogue, so a new access role reaches it too.
        jdbc.update("UPDATE access_job_role SET access_roles = ? WHERE organization_id = ? AND code = ? AND access_roles <> ?",
                join(AccessCatalog.jobRole(ADMINISTRATOR).accessRoles()), org, ADMINISTRATOR,
                join(AccessCatalog.jobRole(ADMINISTRATOR).accessRoles()));
    }

    private List<AccessDtos.JobRole> jobRoles(UUID org) {
        Map<UUID, Integer> counts = new HashMap<>();
        jdbc.query("SELECT job_role_id, count(*) AS n FROM access_user WHERE organization_id = ? GROUP BY job_role_id",
                rs -> {
                    counts.put(rs.getObject("job_role_id", UUID.class), rs.getInt("n"));
                }, org);
        List<AccessDtos.JobRole> out = new ArrayList<>();
        for (JobRoleRow j : jobRoleRows(org)) {
            AccessCatalog.JobRoleDefault def = j.builtIn ? AccessCatalog.jobRole(j.code) : null;
            List<String> defaults = def == null ? List.of() : List.copyOf(AccessCatalog.effective(def.accessRoles(), List.of(), List.of()));
            boolean changed = def != null && !Set.copyOf(defaults).equals(Set.copyOf(j.accessRoles));
            out.add(new AccessDtos.JobRole(j.id, j.code, j.name, j.description,
                    List.copyOf(AccessCatalog.effective(j.accessRoles, List.of(), List.of())), j.builtIn, j.archived,
                    ADMINISTRATOR.equals(j.code), changed, defaults, counts.getOrDefault(j.id, 0)));
        }
        return out;
    }

    private List<JobRoleRow> jobRoleRows(UUID org) {
        List<JobRoleRow> rows = jdbc.query("""
                SELECT id, code, name, description, access_roles, built_in, archived FROM access_job_role
                WHERE organization_id = ?""", (rs, i) -> new JobRoleRow(rs.getObject("id", UUID.class), rs.getString("code"),
                rs.getString("name"), rs.getString("description"), split(rs.getString("access_roles")),
                rs.getBoolean("built_in"), rs.getBoolean("archived")), org);
        List<String> order = AccessCatalog.JOB_ROLES.stream().map(AccessCatalog.JobRoleDefault::code).toList();
        rows.sort((a, b) -> {
            int ia = order.indexOf(a.code), ib = order.indexOf(b.code);
            if (ia >= 0 || ib >= 0) return Integer.compare(ia < 0 ? Integer.MAX_VALUE : ia, ib < 0 ? Integer.MAX_VALUE : ib);
            return Objects.toString(a.name, "").compareToIgnoreCase(Objects.toString(b.name, ""));
        });
        return rows;
    }

    private JobRoleRow jobRole(UUID org, UUID id) {
        return jobRoleRows(org).stream().filter(j -> j.id.equals(id)).findFirst()
                .orElseThrow(() -> new ResourceNotFoundException("Job role not found"));
    }

    private List<Row> users(UUID org, boolean lock) {
        String sql = """
                SELECT u.id, u.display_name, u.email, u.role, u.is_active, au.job_role_id, au.added_roles, au.removed_roles,
                       jr.code AS job_code, jr.access_roles
                FROM app_user u
                LEFT JOIN access_user au ON au.user_id = u.id AND au.organization_id = u.organization_id
                LEFT JOIN access_job_role jr ON jr.id = au.job_role_id
                WHERE u.organization_id = ?
                ORDER BY lower(u.display_name)""";
        if (lock) {
            // Two admins changing each other's access at the same moment can't both leave the organization without one.
            jdbc.queryForList("SELECT id FROM app_user WHERE organization_id = ? ORDER BY id FOR UPDATE", UUID.class, org);
        }
        return jdbc.query(sql, (rs, i) -> row(rs), org);
    }

    /** The active users who hold a permission, through their job role or else their Bento role. */
    public Set<UUID> activeUsersWith(UUID org, Permission permission) {
        return users(org, false).stream().filter(r -> r.active && r.permissions().contains(permission))
                .map(r -> r.id).collect(Collectors.toSet());
    }

    private List<Row> lockUsers(UUID org) {
        return users(org, true);
    }

    private AccessDtos.UserAccess user(UUID org, UUID userId, UUID me) {
        Row r = find(users(org, false), userId);
        Set<String> perms = names(r.permissions());
        return new AccessDtos.UserAccess(r.id, r.name, r.email, r.role.name(), r.active, r.jobRoleId, r.jobCode, r.added,
                r.removed, List.copyOf(r.jobRoleId == null ? Set.of() : r.accessRoles()), sorted(perms), r.id.equals(me),
                !r.id.equals(me) && actorAuthorities().containsAll(perms));
    }

    private static Row find(List<Row> all, UUID id) {
        return all.stream().filter(r -> r.id.equals(id)).findFirst()
                .orElseThrow(() -> new ResourceNotFoundException("User not found"));
    }

    private static AccessDtos.JobRole findJob(List<AccessDtos.JobRole> all, UUID id) {
        return all.stream().filter(j -> j.id().equals(id)).findFirst()
                .orElseThrow(() -> new ResourceNotFoundException("Job role not found"));
    }

    private static Row row(java.sql.ResultSet rs) throws java.sql.SQLException {
        String role = rs.getString("role");
        return new Row(rs.getObject("id", UUID.class), rs.getString("display_name"), rs.getString("email"),
                role == null ? UserRole.VIEWER : UserRole.valueOf(role), rs.getBoolean("is_active"),
                rs.getObject("job_role_id", UUID.class), rs.getString("job_code"), split(rs.getString("access_roles")),
                split(rs.getString("added_roles")), split(rs.getString("removed_roles")));
    }

    private void audit(UUID org, UUID actor, String action, UUID userId, UUID jobRoleId, String before, String after) {
        jdbc.update("""
                INSERT INTO access_audit (organization_id, actor_id, action, user_id, job_role_id, before_value, after_value)
                VALUES (?, ?, ?, ?, ?, ?, ?)""", org, actor, action, userId, jobRoleId, before, after);
    }

    /** "FINANCIAL_ANALYST +PAYROLL -BANK", or "ROLE:ADMIN" for a user who keeps their Bento role. */
    private static String describe(Row r) {
        if (r.jobRoleId == null) return "ROLE:" + r.role.name();
        StringBuilder s = new StringBuilder(r.jobCode);
        r.added.forEach(a -> s.append(" +").append(a));
        r.removed.forEach(a -> s.append(" -").append(a));
        return s.toString();
    }

    private static Set<String> codes(Collection<String> in, String what) {
        Set<String> out = new LinkedHashSet<>();
        if (in == null) return out;
        for (String c : in) {
            if (c == null || c.isBlank()) continue;
            if (!AccessCatalog.exists(c)) throw new IllegalArgumentException("Unknown " + what + " role " + c);
            out.add(c);
        }
        return out;
    }

    private static String name(AccessDtos.JobRoleRequest req) {
        String n = req == null ? null : trim(req.name());
        if (n == null) throw new IllegalArgumentException("Give the job role a name");
        if (n.length() > 120) throw new IllegalArgumentException("The name is too long (120 characters at most)");
        return n;
    }

    private static String trim(String s) {
        if (s == null) return null;
        String t = s.strip();
        return t.isEmpty() ? null : (t.length() > 500 ? t.substring(0, 500) : t);
    }

    static List<String> split(String csv) {
        if (csv == null || csv.isBlank()) return List.of();
        return Arrays.stream(csv.split(",")).map(String::strip).filter(s -> !s.isEmpty()).toList();
    }

    static String join(Collection<String> codes) {
        return String.join(",", codes);
    }

    private static Set<String> names(Set<Permission> permissions) {
        return permissions.stream().map(Permission::getAuthority).collect(Collectors.toCollection(LinkedHashSet::new));
    }

    private static List<String> sorted(Collection<String> s) {
        return s.stream().sorted().toList();
    }

    private static UUID actor() {
        Authentication a = SecurityContextHolder.getContext().getAuthentication();
        if (a == null || a.getPrincipal() == null) return null;
        try {
            return UUID.fromString(a.getPrincipal().toString());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** Access is managed by a signed-in person, not by an API token. */
    private static UUID requireActor() {
        UUID me = actor();
        if (me == null) throw new AccessDeniedException("Access is managed by a signed-in user");
        return me;
    }

    private static Set<String> actorAuthorities() {
        Authentication a = SecurityContextHolder.getContext().getAuthentication();
        if (a == null) return Set.of();
        return a.getAuthorities().stream().map(GrantedAuthority::getAuthority).collect(Collectors.toSet());
    }

    private record JobRoleRow(UUID id, String code, String name, String description, List<String> accessRoles,
                              boolean builtIn, boolean archived) {
    }

    private record Row(UUID id, String name, String email, UserRole role, boolean active, UUID jobRoleId, String jobCode,
                       List<String> jobAccessRoles, List<String> added, List<String> removed) {

        Set<String> accessRoles() {
            return AccessCatalog.effective(jobAccessRoles, added, removed);
        }

        Set<Permission> permissions() {
            return jobRoleId == null ? Permission.forRole(role) : AccessCatalog.permissions(accessRoles());
        }

        Row with(UUID jobRoleId, String jobCode, Collection<String> jobAccessRoles, List<String> added, List<String> removed) {
            return new Row(id, name, email, role, active, jobRoleId, jobCode, List.copyOf(jobAccessRoles), added, removed);
        }
    }
}
