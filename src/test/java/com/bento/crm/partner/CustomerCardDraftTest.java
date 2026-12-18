package com.bento.crm.partner;

import com.bento.crm.support.IntegrationTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** A prospect's record can be saved as a draft before IF and RC are known; a full save still needs them. */
class CustomerCardDraftTest extends IntegrationTestBase {

    @Test
    void aDraftKeepsPartialFiscalDetails_andAFullSaveStillRequiresThem() throws Exception {
        String token = signUpAndLogin();
        String partner = mockMvc.perform(post("/partners")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"type": "PROSPECT", "name": "SARL PANPRIAPE", "stage": "NEW"}
                                """))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        String id = objectMapper.readTree(partner).get("id").asText();
        String url = "/partners/" + id + "/customer-card";

        mockMvc.perform(post(url).header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name": "SARL PANPRIAPE", "ice": "545454656565666", "draft": true}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ice").value("545454656565666"));

        mockMvc.perform(get(url).header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ice").value("545454656565666"));

        mockMvc.perform(post(url).header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name": "SARL PANPRIAPE", "ice": "545454656565666"}
                                """))
                .andExpect(status().isBadRequest());

        mockMvc.perform(post(url).header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name": "SARL PANPRIAPE", "ice": "545454656565666", "if_field": "12345678", "rc": "98765"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rc").value("98765"));
    }

    @Test
    void aProspectCannotBeInvoicedUntilConverted() throws Exception {
        String token = signUpAndLogin();
        String partner = mockMvc.perform(post("/partners")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"type": "PROSPECT", "name": "Prospect SARL", "stage": "NEW"}
                                """))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        String id = objectMapper.readTree(partner).get("id").asText();
        String invoice = """
                {"type": "CUSTOMER", "partnerId": "%s", "status": "DRAFT",
                 "lines": [{"description": "Prestation", "qty": 1, "unitPrice": 1000, "vatRate": 0}]}
                """.formatted(id);

        mockMvc.perform(post("/invoices").header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON).content(invoice))
                .andExpect(status().isBadRequest());

        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch("/partners/" + id)
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"type\": \"CUSTOMER\", \"name\": \"Prospect SARL\", \"stage\": \"NEW\"}"))
                .andExpect(status().is2xxSuccessful());

        mockMvc.perform(post("/invoices").header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON).content(invoice))
                .andExpect(status().is2xxSuccessful());
    }
}
