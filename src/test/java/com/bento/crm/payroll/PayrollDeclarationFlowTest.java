package com.bento.crm.payroll;

import com.bento.crm.common.context.TenantContext;
import com.bento.crm.common.model.UserRole;
import com.bento.crm.support.IntegrationTestBase;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * HR plan step 5 end to end: a validated December payroll declared to the CNSS (préétabli in, BDS file out), the IR
 * summary and its payment, the annual DTS (ex 9421) file, and the rights. The company's identifiers come from the
 * invoice template.
 */
class PayrollDeclarationFlowTest extends IntegrationTestBase {

    @Autowired
    private JdbcTemplate jdbc;

    @AfterEach
    void clear() {
        TenantContext.clear();
        jdbc.update("DELETE FROM payroll_parameter WHERE source_ref = 'TEST'");
        jdbc.update("DELETE FROM payroll_scale WHERE source_ref = 'TEST'");
    }

    private JsonNode json(MockHttpServletRequestBuilder req, String token, String body, int expected) throws Exception {
        req.header("Authorization", "Bearer " + token);
        if (body != null) req.contentType(MediaType.APPLICATION_JSON).content(body);
        var res = mockMvc.perform(req).andReturn().getResponse();
        String r = res.getContentAsString();
        assertThat(res.getStatus()).as(r).isEqualTo(expected);
        return r.isEmpty() || !r.startsWith("{") && !r.startsWith("[") ? null : objectMapper.readTree(r);
    }

    private byte[] bytes(MockHttpServletRequestBuilder req, String token, int expected) throws Exception {
        var res = mockMvc.perform(req.header("Authorization", "Bearer " + token)).andReturn().getResponse();
        assertThat(res.getStatus()).as(res.getContentAsString()).isEqualTo(expected);
        return res.getContentAsByteArray();
    }

    private String employee(String token, String first, String last, String hireDate, String cin, String cnss, String marital, String extra)
            throws Exception {
        return json(post("/employees"), token, """
                {"firstName": "%s", "lastName": "%s", "hireDate": "%s", "monthlyGross": 9100, "cin": "%s", %s "maritalStatus": "%s",
                 "dependents": 2 %s}
                """.formatted(first, last, hireDate, cin, cnss == null ? "" : "\"cnssNumber\": \"" + cnss + "\",", marital, extra), 201)
                .get("id").asText();
    }

    private void testParametersForDecember2026() {
        EngineFixtures.candidateValues().forEach((code, value) -> jdbc.update("""
                INSERT INTO payroll_parameter (code, value, unit, effective_from, effective_to, source_ref, status)
                VALUES (?, ?, 'RATE', DATE '2026-12-01', DATE '2026-12-31', 'TEST', 'CONVENTION')
                """, code, value));
        for (String scale : List.of(PayrollParameters.SENIORITY_SCALE, PayrollParameters.OVERTIME_SCALE)) {
            int pos = 1;
            for (PayrollParameters.Step s : EngineFixtures.candidateScales().get(scale)) {
                jdbc.update("""
                        INSERT INTO payroll_scale (scale, effective_from, effective_to, position, lower_bound, upper_bound, rate, source_ref, status)
                        VALUES (?, DATE '2026-12-01', DATE '2026-12-31', ?, ?, ?, ?, 'TEST', 'CONVENTION')
                        """, scale, pos++, s.lower(), s.upper(), s.rate());
            }
        }
    }

    /** Null fields are left out of the JSON. */
    private static boolean absent(JsonNode n, String field) {
        return !n.has(field) || n.get(field).isNull();
    }

    private static Map<String, JsonNode> by(JsonNode list, String field) {
        Map<String, JsonNode> m = new HashMap<>();
        list.forEach(n -> m.put(n.get(field).asText(), n));
        return m;
    }

    @Test
    void decemberIsDeclaredToTheCnssAndTheDgi() throws Exception {
        testParametersForDecember2026();
        String admin = signUpAndLogin();
        UUID orgId = orgIdOf(admin);
        String viewer = tokenForNewUser(orgId, UserRole.VIEWER);
        json(put("/payroll-settings"), admin, "{\"mode\": \"CALCULATED\"}", 200);

        // The company's identifiers: none yet, then from the invoice template (one source), plus the DGI commune here.
        JsonNode employer = json(get("/payroll-declarations/employer"), admin, null, 200);
        assertThat(employer.get("missing")).extracting(JsonNode::asText).contains("fiscalId", "cnss", "communeCode");
        json(put("/invoice-template"), admin, """
                {"legalName": "Atlas Test SARL", "address": "12 rue de Fès, Casablanca", "ice": "001525874000045", "ifNumber": "40123456",
                 "rc": "412345", "patente": "35501234", "cnss": "1234567"}
                """, 200);
        json(put("/payroll-declarations/employer/commune"), admin, "{\"communeCode\": \"999.99.99\"}", 400);
        assertThat(json(get("/payroll-declarations/communes?q=casablanca"), admin, null, 200)).isNotEmpty();
        employer = json(put("/payroll-declarations/employer/commune"), admin, "{\"communeCode\": \"141.00.00\"}", 200);
        assertThat(employer.get("missing")).isEmpty();
        assertThat(employer.get("cnssValid").asBoolean()).isTrue();
        assertThat(employer.get("communeName").asText()).contains("CASABLANCA");
        json(put("/payroll-declarations/employer/commune"), viewer, "{\"communeCode\": \"141.00.00\"}", 403);

        // Salma and Omar are on the CNSS list; Khadija joined on 8 December (an entrant, known by her CIN); Omar left in November.
        String panier = ", \"allowances\": [{\"label\": \"Prime de panier\", \"amount\": 400, \"taxable\": false, \"cnssSubject\": false}]";
        String salma = employee(admin, "Salma", "Berrada", "2025-01-01", "BE100200", "123456785", "MARRIED", panier);
        String khadija = employee(admin, "Khadija", "Amrani", "2026-12-08", "BE700285", null, "SINGLE", "");

        // Nothing to declare before the payroll is validated.
        JsonNode cnss = json(get("/payroll-declarations/cnss/2026-12"), admin, null, 200);
        assertThat(cnss.get("warnings")).extracting(JsonNode::asText).contains("PAYROLL_NOT_VALIDATED", "NO_PREETABLI");
        json(post("/payroll-declarations/cnss/2026-12/prepare"), admin, null, 400);
        json(put("/payroll-declarations/cnss/2026-12/status"), admin, "{\"status\": \"FILED\"}", 400);

        String run = json(post("/payroll-calcs"), admin, "{\"period\": \"2026-12\"}", 201).get("id").asText();
        mockMvc.perform(post("/hr/time/2026-12/confirm").header("Authorization", "Bearer " + admin));
        json(post("/payroll-calcs/" + run + "/validate"), admin, null, 200);

        // The CNSS préétabli of December: refused for another month, kept for this one, and the lines prepared from it.
        String pre = CnssBdsTest.preetabli("202612",
                CnssBdsTest.a02("202612", "123456785", "BERRADA SALMA", "02", "060000", "000000", "060000"),
                CnssBdsTest.a02("202612", "112345676", "TAZI OMAR", "00", "000000", "000000", "000000"));
        String november = CnssBdsTest.preetabli("202611");
        mockMvc.perform(multipart("/payroll-declarations/cnss/2026-12/preetabli")
                        .file(new MockMultipartFile("file", "AFFEBDS_1234567_202611.txt", "text/plain", november.getBytes(StandardCharsets.US_ASCII)))
                        .header("Authorization", "Bearer " + admin))
                .andExpect(r -> assertThat(r.getResponse().getStatus()).isEqualTo(400));
        mockMvc.perform(multipart("/payroll-declarations/cnss/2026-12/preetabli")
                        .file(new MockMultipartFile("file", "x.txt", "text/plain", "hello".getBytes()))
                        .header("Authorization", "Bearer " + admin))
                .andExpect(r -> assertThat(r.getResponse().getStatus()).isEqualTo(400));
        String body = mockMvc.perform(multipart("/payroll-declarations/cnss/2026-12/preetabli")
                        .file(new MockMultipartFile("file", "AFFEBDS_1234567_202612.txt", "text/plain", pre.getBytes(StandardCharsets.US_ASCII)))
                        .header("Authorization", "Bearer " + admin))
                .andReturn().getResponse().getContentAsString();
        cnss = objectMapper.readTree(body);
        assertThat(cnss.get("prepared").asBoolean()).as(body).isTrue();
        assertThat(cnss.get("preetabli").get("insured").asInt()).isEqualTo(2);
        assertThat(cnss.get("preetabli").get("affiliateMatches").asBoolean()).isTrue();
        Map<String, JsonNode> lines = by(cnss.get("lines"), "name");
        JsonNode s = lines.get("BERRADA SALMA");
        assertThat(s.get("entrant").asBoolean()).isFalse();
        assertThat(s.get("days").asInt()).isEqualTo(26);
        assertThat(s.get("salaryCapped").decimalValue()).isEqualByComparingTo("6000");
        assertThat(s.get("salaryReal").decimalValue()).isEqualByComparingTo("9100"); // the panier is not subject to CNSS
        assertThat(s.get("afNet").decimalValue()).isEqualByComparingTo("600");
        JsonNode k = lines.get("AMRANI KHADIJA");
        assertThat(k.get("entrant").asBoolean()).isTrue();
        assertThat(k.get("cin").asText()).isEqualTo("BE700285");
        assertThat(k.get("days").asInt()).isBetween(19, 21); // 24 days of 31, on 26
        JsonNode o = lines.get("TAZI OMAR");
        assertThat(o.get("onPayroll").asBoolean()).isFalse();
        assertThat(o.get("problem").asText()).isEqualTo("NEEDS_SITUATION");
        assertThat(cnss.get("fileReady").asBoolean()).isFalse();
        json(get("/payroll-declarations/cnss/2026-12/file"), admin, null, 400);

        // Omar left: SO with 0 days. A wrong situation or too many days is refused; someone without payroll rights can do nothing.
        json(put("/payroll-declarations/cnss/lines/" + o.get("id").asText()), admin, "{\"days\": 0, \"situation\": \"IT\"}", 400);
        json(put("/payroll-declarations/cnss/lines/" + o.get("id").asText()), admin, "{\"days\": 27, \"situation\": null}", 400);
        json(put("/payroll-declarations/cnss/lines/" + o.get("id").asText()), viewer, "{\"days\": 0, \"situation\": \"SO\"}", 403);
        cnss = json(put("/payroll-declarations/cnss/lines/" + o.get("id").asText()), admin, "{\"days\": 0, \"situation\": \"SO\"}", 200);
        assertThat(cnss.get("fileReady").asBoolean()).isTrue();
        json(get("/payroll-declarations/cnss/2026-12"), viewer, null, 403); // no payroll right
        bytes(get("/payroll-declarations/cnss/2026-12/file"), viewer, 403);

        var file = mockMvc.perform(get("/payroll-declarations/cnss/2026-12/file").header("Authorization", "Bearer " + admin)).andReturn().getResponse();
        assertThat(file.getStatus()).isEqualTo(200);
        assertThat(file.getHeader("Content-Disposition")).contains("DS_1234567_122026.txt");
        String[] records = new String(file.getContentAsByteArray(), StandardCharsets.US_ASCII).split("\n");
        assertThat(records).extracting(r -> r.substring(0, 3)).containsExactly("B00", "B01", "B02", "B02", "B03", "B04", "B05", "B06");
        assertThat(records).allSatisfy(r -> assertThat(r).hasSize(260));
        assertThat(records[3].substring(135, 137)).isEqualTo("SO");
        assertThat(records[5].substring(85, 93)).isEqualTo("BE700285");

        // Filed, then paid; once filed the lines are locked until it is set back to prepare.
        json(put("/payroll-declarations/cnss/2026-12/status"), admin, "{\"status\": \"PAID\", \"paidOn\": \"2026-12-15\"}", 400); // not filed
        JsonNode st = json(put("/payroll-declarations/cnss/2026-12/status"), admin, "{\"status\": \"FILED\", \"filedOn\": \"2026-12-15\"}", 200);
        assertThat(st.get("status").asText()).isEqualTo("FILED");
        assertThat(st.get("dueDate").asText()).isEqualTo("2027-01-10");
        json(put("/payroll-declarations/cnss/lines/" + o.get("id").asText()), admin, "{\"days\": 0, \"situation\": \"SO\"}", 400);
        json(put("/payroll-declarations/cnss/2026-12/status"), admin, "{\"status\": \"FILED\", \"filedOn\": \"2099-01-01\"}", 400);
        st = json(put("/payroll-declarations/cnss/2026-12/status"), admin, "{\"status\": \"PAID\", \"paidOn\": \"2026-12-16\", \"paymentReference\": \"DAMANCOM-42\"}", 200);
        assertThat(st.get("status").asText()).isEqualTo("PAID");
        // Filed and paid: the month can no longer be reopened.
        assertThat(json(post("/payroll-calcs/" + run + "/reopen"), admin, null, 409).get("detail").asText()).contains("CNSS_BDS");

        // IR: the month's summary and its PDF; the payment needs its method and is kept for the DTS.
        JsonNode ir = json(get("/payroll-declarations/ir/2026-12"), admin, null, 200);
        assertThat(ir.get("employees").asInt()).isEqualTo(2);
        assertThat(ir.get("ir").decimalValue()).isPositive();
        assertThat(ir.get("state").get("dueDate").asText()).isEqualTo("2027-01-31");
        byte[] pdf = bytes(get("/payroll-declarations/ir/2026-12/pdf"), admin, 200);
        assertThat(new String(pdf, 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");
        json(put("/payroll-declarations/ir/2026-12/status"), admin, "{\"status\": \"PAID\", \"paidOn\": \"2026-12-16\"}", 400); // method
        json(put("/payroll-declarations/ir/2026-12/status"), admin, "{\"status\": \"PAID\", \"paidOn\": \"2026-12-16\", \"paymentMethod\": \"XX\"}", 400);
        st = json(put("/payroll-declarations/ir/2026-12/status"), admin, """
                {"status": "PAID", "paidOn": "2026-12-16", "paymentMethod": "SIR", "paymentReference": "SIR-2026-12", "receiptNumber": "Q-7788"}
                """, 200);
        assertThat(st.get("principal").decimalValue()).isEqualByComparingTo(ir.get("ir").decimalValue()); // the IR withheld by default

        // Nobody is affiliated to the CIMR: there is nothing to pay.
        JsonNode cimr = json(get("/payroll-declarations/cimr/2026-12"), admin, null, 200);
        assertThat(cimr.get("rows")).isEmpty();
        assertThat(cimr.get("state").get("amount").decimalValue()).isEqualByComparingTo("0");
        json(put("/payroll-declarations/cimr/2026-12/status"), admin, "{\"status\": \"PAID\", \"paidOn\": \"2026-12-16\"}", 400);

        // The year's calendar.
        JsonNode year = json(get("/payroll-declarations?year=2026"), admin, null, 200);
        JsonNode dec = year.get("months").get(11);
        assertThat(dec.get("cnss").get("status").asText()).isEqualTo("PAID");
        assertThat(dec.get("ir").get("status").asText()).isEqualTo("PAID");
        assertThat(year.get("months").get(10).get("cnss").get("payrollValidated").asBoolean()).isFalse();
        assertThat(year.get("dts").get("dueDate").asText()).isEqualTo("2027-02-28");

        // DTS: the panier needs its DGI nature before the file; then the XML carries it, with the IR payment.
        JsonNode dts = json(get("/payroll-declarations/dts/2026"), admin, null, 200);
        assertThat(dts.get("fileReady").asBoolean()).isFalse();
        JsonNode exempt = dts.get("exempts").get(0);
        assertThat(exempt.get("label").asText()).contains("panier");
        assertThat(absent(exempt, "natureCode")).isTrue();
        Map<String, JsonNode> rows = by(dts.get("rows"), "name");
        JsonNode salmaRow = rows.values().stream().filter(r -> r.get("employeeId").asText().equals(salma)).findFirst().orElseThrow();
        assertThat(salmaRow.get("maritalCode").asText()).isEqualTo("M");
        assertThat(salmaRow.get("rateCode").asText()).startsWith("TPP.");
        assertThat(salmaRow.get("problems")).extracting(JsonNode::asText).contains("EXEMPT_NATURE");
        assertThat(dts.get("monthsNotValidated")).hasSize(11);
        assertThat(dts.get("payments")).hasSize(1);
        json(get("/payroll-declarations/dts/2026/file"), admin, null, 400);
        json(put("/payroll-declarations/exempt-natures/" + exempt.get("lineCode").asText()), admin, "{\"natureCode\": \"NAT_ELEM_EXO_26\"}", 400);
        json(put("/payroll-declarations/exempt-natures/" + exempt.get("lineCode").asText()), admin, "{\"natureCode\": \"NAT_ELEM_EXO_14\"}", 204);
        dts = json(get("/payroll-declarations/dts/2026"), admin, null, 200);
        assertThat(dts.get("fileReady").asBoolean()).as(dts.toString()).isTrue();
        var xml = mockMvc.perform(get("/payroll-declarations/dts/2026/file").header("Authorization", "Bearer " + admin)).andReturn().getResponse();
        assertThat(xml.getStatus()).isEqualTo(200);
        assertThat(xml.getHeader("Content-Disposition")).contains("DTS_40123456_2026.xml");
        String x = xml.getContentAsString(StandardCharsets.UTF_8);
        assertThat(x).contains("<identifiantFiscal>40123456</identifiantFiscal>", "<code>141.00.00</code>", "<numCNI>BE100200</numCNI>",
                "<numCNI>BE700285</numCNI>", "<code>NAT_ELEM_EXO_14</code>", "<numQuittance>Q-7788</numQuittance>", "<code>SIR</code>");
        json(put("/payroll-declarations/dts/2026/status"), admin, "{\"status\": \"PAID\", \"paidOn\": \"2026-12-16\"}", 400);
        st = json(put("/payroll-declarations/dts/2026/status"), admin, "{\"status\": \"FILED\"}", 200);
        assertThat(st.get("status").asText()).isEqualTo("FILED");
        assertThat(absent(st, "fileGeneratedAt")).isFalse();

        // Set back to prepare: the payment is forgotten, the lines can change again.
        st = json(put("/payroll-declarations/cnss/2026-12/status"), admin, "{\"status\": \"TO_PREPARE\"}", 200);
        assertThat(absent(st, "paidOn")).isTrue();
        json(put("/payroll-declarations/cnss/lines/" + o.get("id").asText()), admin, "{\"days\": 0, \"situation\": \"SO\"}", 200);
        // The CNSS is back to prepare, but the year's DTS is still filed.
        assertThat(json(post("/payroll-calcs/" + run + "/reopen"), admin, null, 409).get("detail").asText())
                .contains("DTS_ANNUAL").doesNotContain("CNSS_BDS");
        assertThat(khadija).isNotBlank();
    }
}
