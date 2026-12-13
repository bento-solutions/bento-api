package com.bento.crm.mission;

import com.bento.crm.support.IntegrationTestBase;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** A won deal gets one project, which is a cost center and the parent of the deal's invoices, tasks and tickets. */
class ProjectPerDealTest extends IntegrationTestBase {

    private String token;

    private JsonNode call(MockHttpServletRequestBuilder req, String body, int expected) throws Exception {
        if (body != null) req = req.contentType(MediaType.APPLICATION_JSON).content(body);
        String out = mockMvc.perform(req.header("Authorization", "Bearer " + token))
                .andExpect(status().is(expected)).andReturn().getResponse().getContentAsString();
        return out.isBlank() ? null : objectMapper.readTree(out);
    }

    @Test
    void aWonDealGetsOneProject_withItsCostCenter_invoicesTasksAndTickets() throws Exception {
        token = signUpAndLogin();
        UUID userId = userIdOf(token);
        String partner = call(post("/partners"), """
                {"type": "CUSTOMER", "name": "Atlas Projets SARL", "stage": "NEW"}
                """, 201).get("id").asText();
        String deal = call(post("/deals"), """
                {"partnerId": "%s", "title": "Site web Atlas", "stage": "OPEN", "amount": 12000}
                """.formatted(partner), 201).get("id").asText();

        // An open deal has no project.
        assertThat(call(get("/missions").param("dealId", deal), null, 200).toString()).doesNotContain(deal);

        // Won: the project is made, once.
        call(patch("/deals/" + deal), """
                {"partnerId": "%s", "title": "Site web Atlas", "stage": "CLOSED_WON", "amount": 12000}
                """.formatted(partner), 200);
        String project = call(post("/deals/" + deal + "/mission"), null, 201).get("id").asText();
        assertThat(call(post("/deals/" + deal + "/mission"), null, 201).get("id").asText()).isEqualTo(project);
        JsonNode missions = call(get("/missions").param("dealId", deal), null, 200);
        assertThat(missions.toString().split(deal, -1).length - 1).isEqualTo(1);

        // A second project on the same deal is refused.
        call(post("/missions"), """
                {"partnerId": "%s", "name": "Doublon", "dealId": "%s"}
                """.formatted(partner, deal), 400);

        // The project is a cost center.
        assertThat(call(get("/ledger/cost-centers"), null, 200).toString()).contains(project).contains("PRJ-");

        // The deal's invoice belongs to the project.
        JsonNode invoice = call(post("/invoices"), """
                {"type": "CUSTOMER", "partnerId": "%s", "dealId": "%s", "status": "DRAFT",
                 "lines": [{"description": "Acompte", "qty": 1, "unitPrice": 1000, "vatRate": 0}]}
                """.formatted(partner, deal), 201);
        assertThat(invoice.get("missionId").asText()).isEqualTo(project);

        // A task on the deal belongs to it; a task given the project directly too, and the project lists both.
        JsonNode onDeal = call(post("/tasks"), """
                {"title": "Maquettes", "status": "TODO", "priority": "MEDIUM", "assignedByUserId": "%s",
                 "relatedEntityType": "DEAL", "relatedEntityId": "%s"}
                """.formatted(userId, deal), 201);
        assertThat(onDeal.get("missionId").asText()).isEqualTo(project);
        JsonNode direct = call(post("/tasks"), """
                {"title": "Mise en ligne", "status": "TODO", "priority": "URGENT", "assignedByUserId": "%s",
                 "assignedToUserId": "%s", "missionId": "%s"}
                """.formatted(userId, userId, project), 201);
        assertThat(direct.get("missionId").asText()).isEqualTo(project);
        assertThat(call(get("/tasks").param("missionId", project), null, 200).at("/total_elements").asInt()).isEqualTo(2);

        // An edit that leaves the project out keeps it; null clears it.
        JsonNode kept = call(patch("/tasks/" + direct.get("id").asText()), """
                {"title": "Mise en ligne v2", "status": "IN_PROGRESS", "priority": "URGENT", "assignedByUserId": "%s"}
                """.formatted(userId), 200);
        assertThat(kept.get("missionId").asText()).isEqualTo(project);
        JsonNode cleared = call(patch("/tasks/" + direct.get("id").asText()), """
                {"title": "Mise en ligne v2", "status": "IN_PROGRESS", "priority": "URGENT", "assignedByUserId": "%s", "missionId": null}
                """.formatted(userId), 200);
        assertThat(cleared.hasNonNull("missionId")).isFalse();

        // A ticket can be put on the project, and the project lists it.
        JsonNode ticket = call(post("/tickets"), """
                {"title": "Bug formulaire", "status": "OPEN", "priority": "LOW", "missionId": "%s"}
                """.formatted(project), 201);
        assertThat(ticket.get("missionId").asText()).isEqualTo(project);
        assertThat(call(get("/tickets").param("missionId", project), null, 200).at("/total_elements").asInt()).isEqualTo(1);

        // An unknown project is refused.
        call(post("/tickets"), """
                {"title": "X", "status": "OPEN", "priority": "LOW", "missionId": "%s"}
                """.formatted(UUID.randomUUID()), 400);
    }
}
