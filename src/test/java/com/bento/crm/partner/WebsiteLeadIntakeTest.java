package com.bento.crm.partner;

import com.bento.crm.brand.repository.BrandRepository;
import com.bento.crm.common.context.TenantContext;
import com.bento.crm.partner.controller.PublicLeadIntakeController;
import com.bento.crm.partner.model.Partner;
import com.bento.crm.partner.repository.PartnerRepository;
import com.bento.crm.support.IntegrationTestBase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.ResultActions;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** A website's server files a visitor who asked for a demo: POST /public/leads. */
class WebsiteLeadIntakeTest extends IntegrationTestBase {

    private static final String SECRET = "test-lead-intake-secret";

    @Autowired
    PublicLeadIntakeController controller;

    @Autowired
    PartnerRepository partners;

    @Autowired
    BrandRepository brands;

    @AfterEach
    void switchOff() {
        configure("", "");
        TenantContext.clear();
    }

    private void configure(String secret, String organizationId) {
        ReflectionTestUtils.setField(controller, "secret", secret);
        ReflectionTestUtils.setField(controller, "organizationId", organizationId);
    }

    /** A fresh organization that website leads are sent to. */
    private UUID intakeOrganization() throws Exception {
        UUID orgId = orgIdOf(signUpAndLogin());
        configure(SECRET, orgId.toString());
        return orgId;
    }

    private static String body(String name, String email, String extra) {
        return """
                {"name": "%s", "email": "%s", "form": "vocaldent-demo",
                 "source_url": "https://lportho.crmbento.com/"%s}
                """.formatted(name, email, extra);
    }

    private ResultActions send(String secret, String json) throws Exception {
        var request = post("/public/leads").contentType(MediaType.APPLICATION_JSON).content(json);
        if (secret != null) {
            request.header(PublicLeadIntakeController.SECRET_HEADER, secret);
        }
        return mockMvc.perform(request);
    }

    private UUID idOf(ResultActions result) throws Exception {
        return UUID.fromString(objectMapper.readTree(result.andReturn().getResponse().getContentAsString()).get("id").asText());
    }

    @Test
    void notConfigured_endpointDoesNotExist() throws Exception {
        send(SECRET, body("Dana Lee", "dana@example.com", "")).andExpect(status().isNotFound());

        // A secret alone names no organization, so it still files nothing.
        configure(SECRET, "");
        send(SECRET, body("Dana Lee", "dana@example.com", "")).andExpect(status().isNotFound());
        configure(SECRET, "not-a-uuid");
        send(SECRET, body("Dana Lee", "dana@example.com", "")).andExpect(status().isNotFound());
    }

    @Test
    void wrongOrMissingSecret_filesNothing() throws Exception {
        UUID orgId = intakeOrganization();

        send("another-secret", body("Dana Lee", "dana@example.com", "")).andExpect(status().isNotFound());
        send(null, body("Dana Lee", "dana@example.com", "")).andExpect(status().isNotFound());

        // Not even a 400: without the secret an invalid request looks like any unknown path.
        send("another-secret", body("", "not-an-email", "")).andExpect(status().isNotFound());

        assertThat(partners.findActiveByOrganizationIdAndEmail(orgId, "dana@example.com")).isEmpty();
    }

    @Test
    void demoRequest_becomesANewWebsiteLead() throws Exception {
        UUID orgId = intakeOrganization();
        UUID crmBento = brands.findByOrganizationIdAndNameIgnoreCase(orgId, "CRMbento").orElseThrow().getId();

        UUID id = idOf(send(SECRET, body(" Dana Lee ", "Dana@Example.COM", """
                , "company": "Bright Smile Dental", "phone": "+1 415 555 0100", "interest": "Standard plan",
                  "brand": "crmbento", "message": "Two chairs, we chart on paper today."
                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.created").value(true)));

        Partner lead = partners.findByOrganizationIdAndId(orgId, id).orElseThrow();
        assertThat(lead.getType()).isEqualTo(Partner.PartnerType.LEAD);
        assertThat(lead.getSource()).isEqualTo(Partner.PartnerSource.WEBSITE);
        assertThat(lead.getStage()).isEqualTo(Partner.PartnerStage.NEW);
        assertThat(lead.getName()).isEqualTo("Dana Lee");
        assertThat(lead.getEmail()).isEqualTo("dana@example.com");
        assertThat(lead.getCompanyName()).isEqualTo("Bright Smile Dental");
        assertThat(lead.getPhone()).isEqualTo("+1 415 555 0100");
        assertThat(lead.getBrandId()).isEqualTo(crmBento);
        assertThat(lead.getSourceUrl()).isEqualTo("https://lportho.crmbento.com/");
        assertThat(lead.getNotes()).isEqualTo("Two chairs, we chart on paper today.");
        assertThat(lead.getComments())
                .contains("Website request (vocaldent-demo, https://lportho.crmbento.com/)")
                .contains("Product: crmbento")
                .contains("Interest: Standard plan");
        assertThat(lead.getAssignedToUserId()).isNull();
    }

    @Test
    void unknownBrand_leavesTheLeadWithoutOne_noBrand_takesTheDefault() throws Exception {
        UUID orgId = intakeOrganization();

        UUID unknown = idOf(send(SECRET, body("Dana Lee", "dana@example.com", ", \"brand\": \"Vocaldent\""))
                .andExpect(status().isCreated()));
        UUID unnamed = idOf(send(SECRET, body("Omar Reyes", "omar@example.com", ""))
                .andExpect(status().isCreated()));

        assertThat(partners.findByOrganizationIdAndId(orgId, unknown).orElseThrow().getBrandId()).isNull();
        assertThat(partners.findByOrganizationIdAndId(orgId, unnamed).orElseThrow().getBrandId())
                .isEqualTo(brands.findDefaultByOrganizationId(orgId).orElseThrow().getId());
    }

    @Test
    void samePersonAsksAgain_updatesTheirLeadInsteadOfAddingOne() throws Exception {
        UUID orgId = intakeOrganization();

        UUID first = idOf(send(SECRET, body("Dana Lee", "dana@example.com", ", \"interest\": \"Starter\""))
                .andExpect(status().isCreated()));
        UUID second = idOf(send(SECRET, body("Dana L.", "DANA@example.com",
                ", \"interest\": \"Premium\", \"company\": \"Bright Smile Dental\", \"message\": \"Call me Friday\""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.created").value(false)));

        assertThat(second).isEqualTo(first);
        assertThat(partners.findActiveByOrganizationIdAndEmail(orgId, "dana@example.com")).hasSize(1);
        Partner lead = partners.findByOrganizationIdAndId(orgId, first).orElseThrow();
        assertThat(lead.getName()).isEqualTo("Dana Lee");
        assertThat(lead.getCompanyName()).isEqualTo("Bright Smile Dental");
        assertThat(lead.getNotes()).isEqualTo("Call me Friday");
        assertThat(lead.getComments().lines()).hasSize(2);
        assertThat(lead.getComments()).contains("Interest: Starter").contains("Interest: Premium");
    }

    @Test
    void personAlreadyEnteredByHand_isNotDuplicated() throws Exception {
        String token = signUpAndLogin();
        UUID orgId = orgIdOf(token);
        configure(SECRET, orgId.toString());
        String created = mockMvc.perform(post("/partners").header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"type": "PROSPECT", "name": "Dana Lee", "email": "dana@example.com", "stage": "CONTACTED"}
                                """))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        UUID byHand = UUID.fromString(objectMapper.readTree(created).get("id").asText());

        UUID id = idOf(send(SECRET, body("Dana Lee", "dana@example.com", "")).andExpect(status().isOk()));

        assertThat(id).isEqualTo(byHand);
        Partner partner = partners.findByOrganizationIdAndId(orgId, byHand).orElseThrow();
        assertThat(partner.getType()).isEqualTo(Partner.PartnerType.PROSPECT);
        assertThat(partner.getStage()).isEqualTo(Partner.PartnerStage.CONTACTED);
        assertThat(partner.getComments()).contains("Website request");
    }

    @Test
    void deletedWebsiteLead_comesBackWhenThePersonAsksAgain() throws Exception {
        String token = signUpAndLogin();
        UUID orgId = orgIdOf(token);
        configure(SECRET, orgId.toString());
        UUID id = idOf(send(SECRET, body("Dana Lee", "dana@example.com", "")).andExpect(status().isCreated()));
        mockMvc.perform(delete("/partners/" + id).header("Authorization", "Bearer " + token))
                .andExpect(status().is2xxSuccessful());
        assertThat(partners.findByOrganizationIdAndId(orgId, id)).isEmpty();

        UUID again = idOf(send(SECRET, body("Dana Lee", "dana@example.com", "")).andExpect(status().isOk()));

        assertThat(again).isEqualTo(id);
        assertThat(partners.findByOrganizationIdAndId(orgId, id)).isPresent();
    }

    @Test
    void invalidRequests_areRejected() throws Exception {
        intakeOrganization();

        send(SECRET, body("Dana Lee", "not-an-email", "")).andExpect(status().isBadRequest());
        send(SECRET, body("", "dana@example.com", "")).andExpect(status().isBadRequest());
        send(SECRET, body("Dana Lee", "dana@example.com", ", \"message\": \"" + "x".repeat(2001) + "\""))
                .andExpect(status().isBadRequest());
    }

    @Test
    void leadsLandOnlyInTheConfiguredOrganization() throws Exception {
        UUID other = orgIdOf(signUpAndLogin());
        UUID orgId = intakeOrganization();

        send(SECRET, body("Dana Lee", "dana@example.com", "")).andExpect(status().isCreated());

        assertThat(partners.findActiveByOrganizationIdAndEmail(orgId, "dana@example.com")).hasSize(1);
        assertThat(partners.findActiveByOrganizationIdAndEmail(other, "dana@example.com")).isEmpty();
    }
}
