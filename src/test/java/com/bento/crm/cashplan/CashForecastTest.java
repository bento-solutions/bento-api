package com.bento.crm.cashplan;

import com.bento.crm.support.IntegrationTestBase;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

import java.math.BigDecimal;
import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The cash forecast: realistic and estimated income and expenses, the open-deal weight, VAT and provisions. */
class CashForecastTest extends IntegrationTestBase {

    @Test
    void splitsRealisticAndEstimated_weightsOpenDeals_andAddsVatAndProvisions() throws Exception {
        String jwt = signUpAndLogin();
        LocalDate today = LocalDate.now();
        String customer = id(postJson(jwt, "/partners", "{\"type\": \"CUSTOMER\", \"name\": \"Atlas Distribution\"}"));
        String vendor = id(postJson(jwt, "/partners", "{\"type\": \"VENDOR\", \"name\": \"Immobilière Anfa\"}"));
        postJson(jwt, "/tax-calendar/profiles", "{\"vatRegime\": \"MONTHLY\", \"corporateTax\": true, \"fiscalYearEndMonth\": 12, \"hasEmployees\": false}");

        // An issued invoice of 12,000 TTC due in 20 days: realistic income.
        postJson(jwt, "/invoices", """
                {"type": "CUSTOMER", "partnerId": "%s", "status": "SENT", "invoiceDate": "%s", "dueDate": "%s",
                 "lines": [{"description": "Consulting", "qty": 1, "unitPrice": 10000, "vatRate": 20}]}
                """.formatted(customer, today.minusDays(10), today.plusDays(20)));
        // A supplier bill of 6,000 TTC due in 15 days: realistic expense.
        postJson(jwt, "/invoices", """
                {"type": "VENDOR", "partnerId": "%s", "status": "SENT", "invoiceDate": "%s", "dueDate": "%s", "invoiceNumber": "LOY-1",
                 "lines": [{"description": "Loyer", "qty": 1, "unitPrice": 5000, "vatRate": 20}]}
                """.formatted(vendor, today.minusDays(5), today.plusDays(15)));
        // A won deal (awaiting invoicing) and an open one, both delivered next month, 30 days terms.
        postJson(jwt, "/deals", """
                {"partnerId": "%s", "title": "Installation", "stage": "AWAITING_INVOICING", "amount": 20000,
                 "estimatedDeliveryDate": "%s", "paymentTerms": "30 jours"}
                """.formatted(customer, today.plusDays(20)));
        postJson(jwt, "/deals", """
                {"partnerId": "%s", "title": "Audit", "stage": "OPEN", "amount": 10000,
                 "estimatedDeliveryDate": "%s", "paymentTerms": "30 jours"}
                """.formatted(customer, today.plusDays(20)));

        JsonNode f = json(mockMvc.perform(get("/bank/cash-forecast?months=6").header("Authorization", "Bearer " + jwt))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());

        assertThat(dec(f.at("/groups/REALISTIC_IN/total"))).isEqualByComparingTo("12000");
        assertThat(dec(f.at("/groups/REALISTIC_OUT/total"))).isEqualByComparingTo("6000");
        // Won deal in full (24,000 TTC), open deal at the default 40 % (4,800 TTC).
        assertThat(dec(f.at("/groups/ESTIMATED_IN/total"))).isEqualByComparingTo("28800");
        // VAT due from the calendar and provisions at 5 % of the expenses are estimated expenses.
        assertThat(f.at("/groups/ESTIMATED_OUT/bySource/VAT").isMissingNode()).isFalse();
        assertThat(f.at("/groups/ESTIMATED_OUT/bySource/PROVISION").isMissingNode()).isFalse();
        assertThat(f.path("monthly").size()).isGreaterThanOrEqualTo(6);
        assertThat(f.path("taxDeadlines").size()).isGreaterThan(0);
        // The balance counts invoiced income only: the deals never lift it.
        BigDecimal in = BigDecimal.ZERO, out = BigDecimal.ZERO;
        for (JsonNode m : f.path("monthly")) {
            in = in.add(dec(m.path("realisticIn")));
            out = out.add(dec(m.path("realisticOut"))).add(dec(m.path("estimatedOut")));
        }
        assertThat(dec(f.path("endBalance"))).isEqualByComparingTo(dec(f.path("cash")).add(in).subtract(out));

        // An admin raises the open-deal probability: the estimate follows.
        mockMvc.perform(put("/bank/cash-forecast/settings").header("Authorization", "Bearer " + jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"provisionPercent\": 0, \"openDealProbability\": 100, \"projectDays\": 30, \"isRate\": 20}"))
                .andExpect(status().isOk());
        JsonNode g = json(mockMvc.perform(get("/bank/cash-forecast?months=6").header("Authorization", "Bearer " + jwt))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(dec(g.at("/groups/ESTIMATED_IN/total"))).isEqualByComparingTo("36000");
        assertThat(g.at("/groups/ESTIMATED_OUT/bySource/PROVISION").isMissingNode()).isTrue();
    }

    @Test
    void refusesSillySettings() throws Exception {
        String jwt = signUpAndLogin();
        mockMvc.perform(put("/bank/cash-forecast/settings").header("Authorization", "Bearer " + jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"provisionPercent\": 90, \"openDealProbability\": 40, \"projectDays\": 30, \"isRate\": 20}"))
                .andExpect(status().isBadRequest());
    }

    private String postJson(String jwt, String path, String body) throws Exception {
        return mockMvc.perform(post(path).header("Authorization", "Bearer " + jwt)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().is2xxSuccessful()).andReturn().getResponse().getContentAsString();
    }

    private JsonNode json(String s) throws Exception {
        return objectMapper.readTree(s);
    }

    private String id(String body) throws Exception {
        return json(body).path("id").asText();
    }

    private static BigDecimal dec(JsonNode n) {
        return n.decimalValue();
    }
}
