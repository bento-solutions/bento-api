package com.bento.crm.proposal;

import com.bento.crm.support.IntegrationTestBase;
import com.fasterxml.jackson.databind.JsonNode;
import com.lowagie.text.pdf.PdfReader;
import com.lowagie.text.pdf.parser.PdfTextExtractor;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** A devis keeps the lines and introduction the sales form sends, gets a number, and prints them. */
class ProposalPdfTest extends IntegrationTestBase {

    @Autowired
    private JdbcTemplate jdbc;

    private static final String PROPOSAL = """
            {
              "partnerId": "%s",
              "title": "Plateforme de pilotage",
              "status": "DRAFT",
              "introduction": "Mise en place du CRM en deux phases.",
              "lines": [
                {"product": "Phase 1", "description": "Devis et échéanciers\\nEncaissements", "qty": 1, "unitPrice": 9000, "total": 9000},
                {"product": "Phase 2", "description": "Portail client", "qty": 2, "unitPrice": 3000, "total": 6000}
              ]
            }
            """;

    @Test
    void devisKeepsItsLinesGetsANumberAndPrintsThem() throws Exception {
        String token = signUpAndLogin();
        String partnerId = createClient(token);

        String created = mockMvc.perform(post("/proposals")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(PROPOSAL.formatted(partnerId)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.proposalNumber").value(org.hamcrest.Matchers.matchesPattern("DEV-\\d{4}-0001")))
                .andExpect(jsonPath("$.introduction").value("Mise en place du CRM en deux phases."))
                .andExpect(jsonPath("$.lines.length()").value(2))
                .andExpect(jsonPath("$.lines[1].unitPrice").value(3000))
                .andReturn().getResponse().getContentAsString();
        JsonNode body = objectMapper.readTree(created);
        String id = body.get("id").asText();
        String number = body.get("proposalNumber").asText();

        // Editing keeps the number.
        mockMvc.perform(patch("/proposals/" + id)
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(PROPOSAL.formatted(partnerId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.proposalNumber").value(number));

        MockHttpServletResponse pdf = mockMvc.perform(get("/proposals/" + id + "/pdf")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn().getResponse();
        assertThat(pdf.getHeader("Content-Disposition")).contains("Devis_" + number + ".pdf");
        String text = new PdfTextExtractor(new PdfReader(pdf.getContentAsByteArray())).getTextFromPage(1)
                .replaceAll("[\\s\\p{Z}]+", " ");
        assertThat(text).contains("DEVIS", number, "Plateforme de pilotage", "Mise en place du CRM en deux phases.",
                "Phase 1", "Encaissements", "Phase 2", "QTÉ", "15 000,00 MAD", "3 000,00 MAD", "18 000,00 MAD",
                "Dix-huit mille dirhams toutes taxes comprises", "Bon pour accord");
    }

    @Test
    void theVatChoiceIsKeptAndDefaultsToWithVat() throws Exception {
        String token = signUpAndLogin();
        String partnerId = createClient(token);
        String plain = PROPOSAL.formatted(partnerId);
        String without = plain.replaceFirst("\\{", "{\"withVat\": false,");
        String with = plain.replaceFirst("\\{", "{\"withVat\": true,");

        // Not sent: with VAT.
        String id = objectMapper.readTree(send(post("/proposals"), token, plain)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.withVat").value(true))
                .andReturn().getResponse().getContentAsString()).get("id").asText();

        send(patch("/proposals/" + id), token, without).andExpect(status().isOk())
                .andExpect(jsonPath("$.withVat").value(false));
        mockMvc.perform(get("/proposals/" + id).header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.withVat").value(false));
        mockMvc.perform(get("/proposals").header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.content[0].withVat").value(false));
        assertThat(pdfText(id, token)).contains("Total à payer", "Quinze mille dirhams (15 000,00 MAD).")
                .doesNotContain("TVA", "TTC", "18 000,00");

        send(patch("/proposals/" + id), token, with).andExpect(status().isOk())
                .andExpect(jsonPath("$.withVat").value(true));
        assertThat(pdfText(id, token)).contains("Total HT", "Total TTC", "18 000,00 MAD");

        send(post("/proposals"), token, without).andExpect(status().isCreated())
                .andExpect(jsonPath("$.withVat").value(false));
    }

    @Test
    void aRowWrittenWithoutTheColumnIsWithVat() throws Exception {
        String token = signUpAndLogin();
        String id = objectMapper.readTree(send(post("/proposals"), token, PROPOSAL.formatted(createClient(token)))
                .andReturn().getResponse().getContentAsString()).get("id").asText();
        java.util.UUID copy = java.util.UUID.randomUUID();
        jdbc.update("INSERT INTO proposal (id, organization_id, partner_id, title, status, created_at, updated_at)"
                + " SELECT ?, organization_id, partner_id, title, status, created_at, updated_at FROM proposal WHERE id = ?",
                copy, java.util.UUID.fromString(id));
        mockMvc.perform(get("/proposals/" + copy).header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.withVat").value(true));
    }

    private ResultActions send(MockHttpServletRequestBuilder request, String token, String body) throws Exception {
        return mockMvc.perform(request.header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private String pdfText(String id, String token) throws Exception {
        byte[] pdf = mockMvc.perform(get("/proposals/" + id + "/pdf").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        return new PdfTextExtractor(new PdfReader(pdf)).getTextFromPage(1).replaceAll("[\\s\\p{Z}]+", " ");
    }

    private String createClient(String token) throws Exception {
        String response = mockMvc.perform(post("/partners")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"type": "CUSTOMER", "name": "Karim", "company_name": "SARL Atlas Paysage", "stage": "NEW"}
                                """))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(response).get("id").asText();
    }
}
