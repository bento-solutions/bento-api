package com.bento.crm.access;

import com.bento.crm.common.model.Permission;
import com.bento.crm.common.model.UserRole;
import com.bento.crm.support.IntegrationTestBase;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * HR plan step 4a: job roles and access roles decide what a user can do; a user without a job role keeps their Bento
 * role's rights; no one changes their own access, grants what they don't hold, or leaves the organization without
 * someone who can manage access; every change is logged.
 */
class AccessFlowTest extends IntegrationTestBase {

    private JsonNode json(MockHttpServletRequestBuilder req, String token, String body, int expected) throws Exception {
        req.header("Authorization", "Bearer " + token);
        if (body != null) req.contentType(MediaType.APPLICATION_JSON).content(body);
        var res = mockMvc.perform(req).andReturn().getResponse();
        String r = res.getContentAsString();
        assertThat(res.getStatus()).as(r).isEqualTo(expected);
        return r.isEmpty() ? null : objectMapper.readTree(r);
    }

    private int status(MockHttpServletRequestBuilder req, String token) throws Exception {
        return mockMvc.perform(req.header("Authorization", "Bearer " + token)).andReturn().getResponse().getStatus();
    }

    private Map<String, String> jobRoles(String admin) throws Exception {
        Map<String, String> m = new HashMap<>();
        for (JsonNode j : json(get("/access/job-roles"), admin, null, 200)) m.put(j.get("code").asText(), j.get("id").asText());
        return m;
    }

    private static String assign(String jobRoleId, List<String> added, List<String> removed) {
        return "{\"jobRoleId\": \"%s\", \"added\": %s, \"removed\": %s}".formatted(jobRoleId, list(added), list(removed));
    }

    private static String list(List<String> codes) {
        List<String> q = new ArrayList<>();
        codes.forEach(c -> q.add("\"" + c + "\""));
        return "[" + String.join(", ", q) + "]";
    }

    private static List<String> texts(JsonNode array) {
        List<String> out = new ArrayList<>();
        array.forEach(n -> out.add(n.asText()));
        return out;
    }

    @Test
    void theAdministratorJobRoleGrantsExactlyWhatTheAdminRoleDoesAndEveryJobRoleStartsWithSelfService() {
        assertThat(AccessCatalog.permissions(AccessCatalog.jobRole("ADMINISTRATOR").accessRoles()))
                .isEqualTo(Permission.forRole(UserRole.ADMIN));
        AccessCatalog.JOB_ROLES.forEach(j -> {
            assertThat(j.accessRoles()).as(j.code()).contains("SELF_SERVICE");
            j.accessRoles().forEach(code -> assertThat(AccessCatalog.exists(code)).as(code).isTrue());
        });
        assertThat(AccessCatalog.permissions(AccessCatalog.jobRole("EMPLOYEE").accessRoles()))
                .containsExactly(Permission.SELF_SERVICE);
        assertThat(AccessCatalog.permissions(AccessCatalog.jobRole("HR_OFFICER").accessRoles()))
                .contains(Permission.HR_READ, Permission.HR_WRITE, Permission.LEDGER_READ)
                .doesNotContain(Permission.PAYROLL_READ, Permission.LEDGER_WRITE, Permission.PARTNERS_READ);
        // HR and payroll read the ledger, never write it; the finance manager reads the payroll, never writes it.
        for (String job : List.of("HR_MANAGER", "PAYROLL_OFFICER")) {
            assertThat(AccessCatalog.permissions(AccessCatalog.jobRole(job).accessRoles())).as(job)
                    .contains(Permission.LEDGER_READ).doesNotContain(Permission.LEDGER_WRITE, Permission.LEDGER_CLOSE);
        }
        assertThat(AccessCatalog.permissions(AccessCatalog.jobRole("FINANCE_MANAGER").accessRoles()))
                .contains(Permission.PAYROLL_READ, Permission.HR_READ, Permission.LEDGER_WRITE)
                .doesNotContain(Permission.PAYROLL_WRITE, Permission.PAYROLL_SETTINGS_WRITE, Permission.HR_WRITE);
    }

    @Test
    void aJobRoleAndItsAdditionsDecideWhatAUserCanDo() throws Exception {
        String admin = signUpAndLogin();
        JsonNode me = json(get("/auth/me"), admin, null, 200);
        assertThat(texts(me.get("authorities"))).contains("ACCESS_MANAGE", "HR_WRITE", "PAYROLL_WRITE");
        assertThat(me.hasNonNull("job_role")).isFalse();

        // Without a job role a user keeps their Bento role's rights.
        String clerk = tokenForNewUser(orgIdOf(admin), UserRole.SALESPERSON);
        UUID clerkId = userIdOf(clerk);
        assertThat(status(get("/partners"), clerk)).isEqualTo(200);
        assertThat(status(get("/employees"), clerk)).isEqualTo(403);
        assertThat(status(get("/access"), clerk)).isEqualTo(403);

        JsonNode overview = json(get("/access"), admin, null, 200);
        assertThat(overview.get("accessRoles").size()).isEqualTo(AccessCatalog.roles().size());
        assertThat(overview.get("jobRoles").size()).isEqualTo(AccessCatalog.JOB_ROLES.size());
        JsonNode row = null;
        for (JsonNode u : overview.get("users")) if (u.get("id").asText().equals(clerkId.toString())) row = u;
        assertThat(row.hasNonNull("jobRoleId")).isFalse();
        assertThat(row.get("editable").asBoolean()).isTrue();
        assertThat(texts(row.get("permissions"))).contains("PARTNERS_READ");

        // An HR officer sees HR and nothing of the CRM or the payroll.
        Map<String, String> jobs = jobRoles(admin);
        json(put("/access/users/" + clerkId), admin, assign(jobs.get("HR_OFFICER"), List.of(), List.of()), 200);
        String hr = reissue(clerk);
        JsonNode hrMe = json(get("/auth/me"), hr, null, 200);
        assertThat(hrMe.get("job_role").asText()).isEqualTo("HR_OFFICER");
        assertThat(texts(hrMe.get("authorities"))).contains("HR_READ", "SELF_SERVICE").doesNotContain("PARTNERS_READ");
        assertThat(status(get("/employees"), hr)).isEqualTo(200);
        assertThat(status(get("/hr/leave-types"), hr)).isEqualTo(200);
        assertThat(status(get("/partners"), hr)).isEqualTo(403);
        assertThat(status(get("/payroll-runs"), hr)).isEqualTo(403);
        assertThat(status(get("/access"), hr)).isEqualTo(403);

        // Adding Payroll and removing HR, for this user only: payroll yes, employee records read-only.
        JsonNode changed = json(put("/access/users/" + clerkId), admin,
                assign(jobs.get("HR_OFFICER"), List.of("PAYROLL", "SELF_SERVICE"), List.of("HR", "BANK")), 200);
        assertThat(texts(changed.get("added"))).containsExactly("PAYROLL");
        assertThat(texts(changed.get("removed"))).containsExactly("HR");
        String payroll = reissue(clerk);
        assertThat(status(get("/payroll-runs"), payroll)).isEqualTo(200);
        assertThat(status(get("/employees"), payroll)).isEqualTo(200);
        json(post("/employees"), payroll, "{\"firstName\": \"A\", \"lastName\": \"B\", \"hireDate\": \"2026-01-01\", \"monthlyGross\": 5000}", 403);
        json(put("/access/users/" + clerkId), admin, assign(jobs.get("HR_OFFICER"), List.of("NOPE"), List.of()), 400);

        // Taking the job role away gives back the Bento role's rights.
        JsonNode cleared = json(delete("/access/users/" + clerkId), admin, null, 200);
        assertThat(cleared.hasNonNull("jobRoleId")).isFalse();
        assertThat(status(get("/partners"), reissue(clerk))).isEqualTo(200);

        // Every change is in the log.
        JsonNode log = json(get("/access/audit"), admin, null, 200);
        assertThat(log.size()).isEqualTo(3);
        assertThat(log.get(0).get("before").asText()).isEqualTo("HR_OFFICER +PAYROLL -HR");
        assertThat(log.get(0).get("after").asText()).isEqualTo("ROLE:SALESPERSON");
        assertThat(log.get(2).get("before").asText()).isEqualTo("ROLE:SALESPERSON");
        assertThat(log.get(2).get("actorName").asText()).isEqualTo("Test Admin");
    }

    @Test
    void noOneChangesTheirOwnAccessGrantsWhatTheyLackOrLeavesNoOneToManageAccess() throws Exception {
        String admin = signUpAndLogin();
        UUID adminId = userIdOf(admin);
        Map<String, String> jobs = jobRoles(admin);
        json(put("/access/users/" + adminId), admin, assign(jobs.get("EMPLOYEE"), List.of(), List.of()), 403);

        // An access desk manages access but holds no finance rights, so it can't hand them out or change the admin.
        JsonNode desk = json(post("/access/job-roles"), admin,
                "{\"name\": \"Access desk\", \"accessRoles\": [\"SELF_SERVICE\", \"USERS_AND_ACCESS\"]}", 201);
        assertThat(desk.get("builtIn").asBoolean()).isFalse();
        String deskUser = tokenForNewUser(orgIdOf(admin), UserRole.VIEWER);
        json(put("/access/users/" + userIdOf(deskUser)), admin, assign(desk.get("id").asText(), List.of(), List.of()), 200);
        String deskToken = reissue(deskUser);
        String other = tokenForNewUser(orgIdOf(admin), UserRole.VIEWER);
        json(put("/access/users/" + userIdOf(other)), admin, assign(jobs.get("EMPLOYEE"), List.of(), List.of()), 200);
        json(put("/access/users/" + userIdOf(other)), deskToken, assign(jobs.get("FINANCIAL_ANALYST"), List.of(), List.of()), 403);
        json(put("/access/users/" + userIdOf(other)), deskToken, assign(jobs.get("EMPLOYEE"), List.of("USERS_AND_ACCESS"), List.of()), 200);
        json(put("/access/users/" + adminId), deskToken, assign(jobs.get("EMPLOYEE"), List.of(), List.of()), 403);
        json(post("/access/job-roles"), deskToken, "{\"name\": \"Bank\", \"accessRoles\": [\"BANK\"]}", 403);

        // The Administrator job role can't be changed; built-in job roles can't be archived, and go back to defaults.
        json(put("/access/job-roles/" + jobs.get("ADMINISTRATOR")), admin, "{\"accessRoles\": [\"SELF_SERVICE\"]}", 400);
        json(delete("/access/job-roles/" + jobs.get("HR_OFFICER")), admin, null, 400);
        JsonNode hrOfficer = json(put("/access/job-roles/" + jobs.get("HR_OFFICER")), admin,
                "{\"accessRoles\": [\"SELF_SERVICE\", \"HR\", \"REPORTS\"]}", 200);
        assertThat(hrOfficer.get("changed").asBoolean()).isTrue();
        assertThat(texts(hrOfficer.get("accessRoles"))).containsExactly("SELF_SERVICE", "REPORTS", "HR");
        JsonNode reset = json(post("/access/job-roles/" + jobs.get("HR_OFFICER") + "/reset"), admin, null, 200);
        assertThat(reset.get("changed").asBoolean()).isFalse();
        json(delete("/access/job-roles/" + desk.get("id").asText()), admin, null, 409);

        // A chief with every access role takes over; the admin becomes an employee and others lose access management.
        JsonNode chief = json(post("/access/job-roles"), admin,
                "{\"name\": \"Chief\", \"accessRoles\": " + list(new ArrayList<>(AccessCatalog.jobRole("ADMINISTRATOR").accessRoles())) + "}", 201);
        String chiefUser = tokenForNewUser(orgIdOf(admin), UserRole.VIEWER);
        json(put("/access/users/" + userIdOf(chiefUser)), admin, assign(chief.get("id").asText(), List.of(), List.of()), 200);
        String chiefToken = reissue(chiefUser);
        json(put("/access/users/" + adminId), chiefToken, assign(jobs.get("EMPLOYEE"), List.of(), List.of()), 200);
        json(put("/access/users/" + userIdOf(deskUser)), chiefToken, assign(jobs.get("EMPLOYEE"), List.of(), List.of()), 200);
        json(put("/access/users/" + userIdOf(other)), chiefToken, assign(jobs.get("EMPLOYEE"), List.of(), List.of()), 200);
        assertThat(status(get("/access"), reissue(admin))).isEqualTo(403);

        // Taking Users and access out of the chief's own job role would leave no one to manage access.
        json(put("/access/job-roles/" + chief.get("id").asText()), chiefToken,
                "{\"name\": \"Chief\", \"accessRoles\": [\"SELF_SERVICE\", \"HR\"]}", 409);
        assertThat(status(get("/access"), reissue(chiefUser))).isEqualTo(200);
    }

    @Test
    void theBentoRoleCannotBeUsedToGrantRightsTheActorLacks() throws Exception {
        String admin = signUpAndLogin();
        UUID adminId = userIdOf(admin);
        JsonNode desk = json(post("/access/job-roles"), admin,
                "{\"name\": \"Access desk\", \"accessRoles\": [\"SELF_SERVICE\", \"USERS_AND_ACCESS\"]}", 201);
        String deskUser = tokenForNewUser(orgIdOf(admin), UserRole.VIEWER);
        json(put("/access/users/" + userIdOf(deskUser)), admin, assign(desk.get("id").asText(), List.of(), List.of()), 200);
        String deskToken = reissue(deskUser);
        String clerk = tokenForNewUser(orgIdOf(admin), UserRole.VIEWER);

        // USERS_WRITE alone makes no one an admin (themselves included), and takes no role from the admin.
        json(patch("/users/" + userIdOf(clerk)), deskToken, "{\"display_name\": \"Clerk\", \"role\": \"ADMIN\"}", 403);
        json(patch("/users/" + userIdOf(deskUser)), deskToken, "{\"display_name\": \"Desk\", \"role\": \"ADMIN\"}", 403);
        json(patch("/users/" + adminId), deskToken, "{\"display_name\": \"Admin\", \"role\": \"VIEWER\"}", 403);
        // Editing a user without changing their role still works.
        assertThat(json(patch("/users/" + userIdOf(clerk)), deskToken, "{\"display_name\": \"Clerk\", \"role\": \"VIEWER\"}", 200)
                .get("role").asText()).isEqualTo("VIEWER");

        // The same for invitations, sent or edited.
        String email = "invited-" + UUID.randomUUID() + "@example.com";
        json(post("/invitations"), deskToken, "{\"email\": \"" + email + "\", \"role\": \"ADMIN\"}", 403);
        String invitation = json(post("/invitations"), admin, "{\"email\": \"" + email + "\", \"role\": \"VIEWER\"}", 201).get("id").asText();
        json(patch("/invitations/" + invitation), deskToken, "{\"email\": \"" + email + "\", \"role\": \"ADMIN\"}", 403);
        json(patch("/invitations/" + invitation), deskToken, "{\"email\": \"" + email + "\", \"role\": \"VIEWER\"}", 200);

        // An admin still does all of it.
        json(patch("/users/" + userIdOf(clerk)), admin, "{\"display_name\": \"Clerk\", \"role\": \"MANAGER\"}", 200);
        json(patch("/invitations/" + invitation), admin, "{\"email\": \"" + email + "\", \"role\": \"ADMIN\"}", 200);
    }

    /** The list's entry for an invitation, with whether the token and the link came with it (always both or neither). */
    private boolean linkShown(JsonNode invitation) {
        assertThat(invitation.hasNonNull("invitation_url")).isEqualTo(invitation.hasNonNull("token"));
        return invitation.hasNonNull("token");
    }

    private JsonNode listed(String token, String invitationId) throws Exception {
        for (JsonNode i : json(get("/invitations"), token, null, 200)) if (i.get("id").asText().equals(invitationId)) return i;
        throw new AssertionError("Invitation " + invitationId + " is not listed");
    }

    @Test
    void anInvitationLinkIsOnlyShownToSomeoneWhoCouldHaveSentTheInvitation() throws Exception {
        String admin = signUpAndLogin();
        String adminEmail = "next-admin-" + UUID.randomUUID() + "@example.com";
        String viewerEmail = "next-viewer-" + UUID.randomUUID() + "@example.com";
        JsonNode forAdmin = json(post("/invitations"), admin, "{\"email\": \"" + adminEmail + "\", \"role\": \"ADMIN\"}", 201);
        JsonNode forViewer = json(post("/invitations"), admin, "{\"email\": \"" + viewerEmail + "\", \"role\": \"VIEWER\"}", 201);
        String adminInvitation = forAdmin.get("id").asText();
        String viewerInvitation = forViewer.get("id").asText();

        // The admin gets the links, when sending and in the list.
        assertThat(linkShown(forAdmin)).isTrue();
        assertThat(listed(admin, adminInvitation).get("token").asText()).isEqualTo(forAdmin.get("token").asText());
        assertThat(linkShown(listed(admin, viewerInvitation))).isTrue();

        // A manager (USERS_READ, not USERS_WRITE) sees who was invited, but no link, not even a viewer's.
        String manager = tokenForNewUser(orgIdOf(admin), UserRole.MANAGER);
        JsonNode seen = listed(manager, adminInvitation);
        assertThat(linkShown(seen)).isFalse();
        assertThat(seen.get("email").asText()).isEqualTo(adminEmail);
        assertThat(seen.get("role").asText()).isEqualTo("ADMIN");
        assertThat(seen.get("status").asText()).isEqualTo("PENDING");
        assertThat(seen.hasNonNull("expires_at")).isTrue();
        assertThat(linkShown(listed(manager, viewerInvitation))).isFalse();
        String raw = mockMvc.perform(get("/invitations").header("Authorization", "Bearer " + manager))
                .andReturn().getResponse().getContentAsString();
        assertThat(raw).doesNotContain(forAdmin.get("token").asText(), forViewer.get("token").asText());

        // USERS_WRITE without an admin's rights: the viewer's link, never the admin's, whichever way it is asked for.
        JsonNode desk = json(post("/access/job-roles"), admin,
                "{\"name\": \"Access desk\", \"accessRoles\": " + list(List.of("SELF_SERVICE", "COLLABORATION", "REPORTS", "SALES", "SUPPORT",
                "WHATSAPP", "USERS_AND_ACCESS")) + "}", 201);
        String deskUser = tokenForNewUser(orgIdOf(admin), UserRole.VIEWER);
        json(put("/access/users/" + userIdOf(deskUser)), admin, assign(desk.get("id").asText(), List.of(), List.of()), 200);
        String deskToken = reissue(deskUser);
        assertThat(linkShown(listed(deskToken, viewerInvitation))).isTrue();
        assertThat(linkShown(json(post("/invitations/" + viewerInvitation + "/resend"), deskToken, null, 200))).isTrue();
        assertThat(linkShown(listed(deskToken, adminInvitation))).isFalse();
        assertThat(linkShown(json(patch("/invitations/" + adminInvitation), deskToken,
                "{\"email\": \"" + adminEmail + "\", \"role\": \"ADMIN\"}", 200))).isFalse();
        assertThat(linkShown(json(post("/invitations/" + adminInvitation + "/resend"), deskToken, null, 200))).isFalse();
        // The resend made a new link, which the admin still gets.
        assertThat(linkShown(listed(admin, adminInvitation))).isTrue();
    }
}
