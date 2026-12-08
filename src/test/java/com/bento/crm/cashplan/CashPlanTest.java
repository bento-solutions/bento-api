package com.bento.crm.cashplan;

import com.bento.crm.common.context.TenantContext;
import com.bento.crm.support.IntegrationTestBase;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

class CashPlanTest extends IntegrationTestBase {

    private static final LocalDate TODAY = LocalDate.now();

    @AfterEach
    void clear() {
        TenantContext.clear();
    }

    private JsonNode json(MockHttpServletRequestBuilder req, String token, String body, int expected) throws Exception {
        req.header("Authorization", "Bearer " + token);
        if (body != null) req.contentType(MediaType.APPLICATION_JSON).content(body);
        var res = mockMvc.perform(req).andReturn().getResponse();
        String r = res.getContentAsString();
        assertThat(res.getStatus()).as(r).isEqualTo(expected);
        return r.isEmpty() ? null : objectMapper.readTree(r);
    }

    private String partner(String token, String type, String name) throws Exception {
        return json(post("/partners"), token, "{\"type\": \"" + type + "\", \"name\": \"" + name + "\"}", 201).get("id").asText();
    }

    private void bank(String token, int opening) throws Exception {
        json(post("/bank/accounts"), token, "{\"name\": \"Compte courant\", \"accountNumber\": \"007780000123456789012345\","
                + " \"openingBalance\": " + opening + ", \"openingDate\": \"" + TODAY.minusDays(1) + "\"}", 201);
    }

    private JsonNode plan(String token, String query) throws Exception {
        return json(get("/bank/cash-plan?" + query), token, null, 200);
    }

    private static List<JsonNode> items(JsonNode plan, String source) {
        List<JsonNode> out = new ArrayList<>();
        for (JsonNode i : plan.get("items")) if (source.equals(i.get("source").asText())) out.add(i);
        return out;
    }

    private static JsonNode gap(JsonNode plan, String code) {
        for (JsonNode g : plan.get("gaps")) if (code.equals(g.get("code").asText())) return g;
        return null;
    }

    private static BigDecimal sumOf(List<JsonNode> items) {
        return items.stream().map(i -> i.get("amount").decimalValue()).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private static List<JsonNode> ofCategory(List<JsonNode> items, String category) {
        return items.stream().filter(i -> category.equals(i.path("category").asText())).toList();
    }

    @Test
    void employeesFeedThePayrollComputedFromThemAndReplaceTheSalaryGuesses() throws Exception {
        String token = signUpAndLogin();
        bank(token, 100000);
        java.time.YearMonth now = java.time.YearMonth.from(TODAY);
        // Salma stays; Omar, two dependents, leaves at the end of this month.
        json(post("/employees"), token, "{\"firstName\": \"Salma\", \"lastName\": \"Bennani\", \"hireDate\": \"2025-01-01\", \"monthlyGross\": 10000}", 201);
        JsonNode omar = json(post("/employees"), token, "{\"firstName\": \"Omar\", \"lastName\": \"Alaoui\", \"hireDate\": \"2025-01-01\", \"monthlyGross\": 6000,"
                + " \"dependents\": 2, \"exitDate\": \"" + now.atEndOfMonth() + "\"}", 201);
        assertThat(omar.get("dependents").asInt()).isEqualTo(2);
        json(post("/employees"), token, "{\"firstName\": \"Ali\", \"lastName\": \"Tazi\", \"hireDate\": \"2025-01-01\", \"dependents\": 7}", 400);
        // A salary expense marked as a fixed charge: the employees replace it.
        json(post("/expenses"), token, """
                {"expenseDate": "%s", "category": "SALARIES", "description": "Salaires", "amount": 15000,
                 "paymentMethod": "BANK_TRANSFER", "costCenterId": "%s", "fixedCharge": true}
                """.formatted(TODAY.minusDays(3), costCenter(token)), 201);

        // No payroll run: computed. Salma net 8,903.64, IR 601.56; Omar net 5,595.60, no IR after his dependents.
        JsonNode p = plan(token, "months=2&pipeline=false");
        List<JsonNode> pay = items(p, "PAYROLL");
        List<JsonNode> net = ofCategory(pay, "NET_PAY");
        assertThat(net.get(0).get("date").asText()).isEqualTo(now.atEndOfMonth().toString());
        assertThat(net.get(0).get("amount").decimalValue()).isEqualByComparingTo("-14499.24");
        assertThat(net.get(0).get("label").asText()).isEqualTo(now.toString());
        assertThat(net.get(1).get("date").asText()).isEqualTo(now.plusMonths(1).atEndOfMonth().toString());
        assertThat(net.get(1).get("amount").decimalValue()).isEqualByComparingTo("-8903.64");
        List<JsonNode> cnss = ofCategory(pay, "CNSS");
        assertThat(cnss.get(0).get("date").asText()).isEqualTo(now.plusMonths(1).atDay(10).toString());
        assertThat(cnss.get(0).get("amount").decimalValue()).isEqualByComparingTo("-3914.40");
        assertThat(cnss.get(0).get("label").asText()).isEqualTo(now.toString());
        List<JsonNode> ir = ofCategory(pay, "IR_SALARIES");
        assertThat(ir.get(0).get("date").asText()).isEqualTo(now.plusMonths(1).atEndOfMonth().toString());
        assertThat(ir.get(0).get("amount").decimalValue()).isEqualByComparingTo("-601.56");
        assertThat(ofCategory(items(p, "FIXED_CHARGE"), "SALARIES")).isEmpty();
        assertThat(gap(p, "PAYROLL_WITHOUT_RUN")).isNull();
        assertThat(p.get("totals").get("payroll").decimalValue()).isEqualByComparingTo(sumOf(pay).negate());

        // The calculation behind it, as the run form gets it.
        JsonNode c = json(get("/payroll-runs/compute?period=" + now), token, null, 200);
        assertThat(c.get("payslips")).hasSize(2);
        assertThat(c.get("grossSalaries").decimalValue()).isEqualByComparingTo("16000");
        assertThat(c.get("employeeSocial").decimalValue()).isEqualByComparingTo("899.20");
        assertThat(c.get("incomeTax").decimalValue()).isEqualByComparingTo("601.56");
        assertThat(c.get("employerSocial").decimalValue()).isEqualByComparingTo("3015.20");
        assertThat(c.get("rulesYear").asInt()).isEqualTo(2026);
        json(get("/payroll-runs/compute?period=2026-13"), token, null, 400);

        // This month's own run is used as entered.
        JsonNode run = json(post("/payroll-runs"), token, """
                {"period": "%s", "grossSalaries": 16500, "employeeSocial": 742.5, "incomeTax": 1700, "otherDeductions": 0,
                 "employerSocial": 3465}
                """.formatted(now), 201);
        net = ofCategory(items(plan(token, "months=2&pipeline=false"), "PAYROLL"), "NET_PAY");
        assertThat(net.get(0).get("amount").decimalValue()).isEqualByComparingTo("-14057.5");
        assertThat(net.get(0).get("refType").asText()).isEqualTo("PAYROLL_RUN");
        assertThat(net.get(0).get("refId").asText()).isEqualTo(run.get("id").asText());
        assertThat(net.get(1).get("amount").decimalValue()).isEqualByComparingTo("-8903.64");
    }

    @Test
    void aFixedExpenseRepeatsMonthlyUntilItIsUnmarked() throws Exception {
        String token = signUpAndLogin();
        bank(token, 50000);
        LocalDate date = TODAY.minusDays(10);
        JsonNode rent = json(post("/expenses"), token, """
                {"expenseDate": "%s", "category": "RENT", "description": "Loyer bureau", "amount": 6000, "vatAmount": 1000,
                 "paymentMethod": "BANK_TRANSFER", "costCenterId": "%s", "fixedCharge": true}
                """.formatted(date, costCenter(token)), 201);
        assertThat(rent.get("fixedCharge").asBoolean()).isTrue();
        assertThat(rent.get("fixedFrequency").asText()).isEqualTo("MONTHLY");

        JsonNode p = plan(token, "months=3&pipeline=false");
        assertThat(p.get("cash").get("bank").decimalValue()).isEqualByComparingTo("50000");
        List<JsonNode> fixed = items(p, "FIXED_CHARGE");
        assertThat(fixed).hasSize(3);
        assertThat(fixed.get(0).get("date").asText()).isEqualTo(date.plusMonths(1).toString());
        assertThat(fixed.get(0).get("amount").decimalValue()).isEqualByComparingTo("-6000");
        assertThat(fixed.get(0).get("vat").decimalValue()).isEqualByComparingTo("-1000");
        assertThat(fixed.get(0).get("category").asText()).isEqualTo("RENT");
        assertThat(fixed.get(0).get("refType").asText()).isEqualTo("EXPENSE");
        assertThat(p.get("totals").get("fixedCharges").decimalValue()).isEqualByComparingTo("18000");
        assertThat(p.get("weeks").get(0).get("weekStart").asText())
                .isEqualTo(TODAY.with(TemporalAdjusters.previousOrSame(java.time.DayOfWeek.MONDAY)).toString());

        // A save from a client that does not know the fields keeps them.
        JsonNode saved = json(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put("/expenses/" + rent.get("id").asText()), token, """
                {"expenseDate": "%s", "category": "RENT", "description": "Loyer bureau", "amount": 6000, "vatAmount": 1000,
                 "paymentMethod": "BANK_TRANSFER", "costCenterId": "%s"}
                """.formatted(date, costCenter(token)), 200);
        assertThat(saved.get("fixedCharge").asBoolean()).isTrue();

        // Quarterly with an end date, then not a fixed charge any more.
        json(patch("/expenses/" + rent.get("id").asText() + "/fixed-charge"), token,
                "{\"fixedCharge\": true, \"fixedFrequency\": \"QUARTERLY\", \"fixedUntil\": \"" + date.plusMonths(4) + "\"}", 200);
        assertThat(items(plan(token, "months=12&pipeline=false"), "FIXED_CHARGE")).hasSize(1);
        json(patch("/expenses/" + rent.get("id").asText() + "/fixed-charge"), token,
                "{\"fixedCharge\": true, \"fixedUntil\": \"" + date.minusDays(1) + "\"}", 400);
        JsonNode off = json(patch("/expenses/" + rent.get("id").asText() + "/fixed-charge"), token, "{\"fixedCharge\": false}", 200);
        assertThat(off.get("fixedCharge").asBoolean()).isFalse();
        assertThat(off.path("fixedFrequency").isMissingNode() || off.get("fixedFrequency").isNull()).isTrue();
        assertThat(items(plan(token, "months=3&pipeline=false"), "FIXED_CHARGE")).isEmpty();
    }

    @Test
    void aFixedSupplierBillRepeatsWithItsPaymentDelayAndOnlyBillsCanBeFixed() throws Exception {
        String token = signUpAndLogin();
        String vendor = partner(token, "VENDOR", "Maroc Telecom");
        String customer = partner(token, "CUSTOMER", "Atlas");
        LocalDate billed = TODAY.minusDays(5);
        String body = """
                {"type": "VENDOR", "partnerId": "%s", "status": "SENT", "invoiceDate": "%s", "dueDate": "%s",
                 "lines": [{"description": "Internet", "qty": 1, "unitPrice": 1000, "vatRate": 0}]%s}
                """;
        JsonNode bill = json(post("/invoices"), token, body.formatted(vendor, billed, billed.plusDays(30),
                ", \"fixedCharge\": true, \"fixedCategory\": \"telecom\""), 201);
        assertThat(bill.get("fixedCharge").asBoolean()).isTrue();
        assertThat(bill.get("fixedCategory").asText()).isEqualTo("TELECOM");

        JsonNode p = plan(token, "months=2&pipeline=false");
        assertThat(items(p, "PAYABLE")).hasSize(1);
        List<JsonNode> fixed = items(p, "FIXED_CHARGE");
        // Next month's bill, paid 30 days after it like this one.
        assertThat(fixed).hasSize(1);
        assertThat(fixed.get(0).get("date").asText()).isEqualTo(billed.plusMonths(1).plusDays(30).toString());
        assertThat(fixed.get(0).get("category").asText()).isEqualTo("TELECOM");

        // Saving the bill without the fields keeps them.
        JsonNode saved = json(patch("/invoices/" + bill.get("id").asText()), token,
                body.formatted(vendor, billed, billed.plusDays(30), ""), 200);
        assertThat(saved.get("fixedCharge").asBoolean()).isTrue();

        JsonNode invoice = json(post("/invoices"), token, """
                {"type": "CUSTOMER", "partnerId": "%s", "status": "DRAFT",
                 "lines": [{"description": "Conseil", "qty": 1, "unitPrice": 1000, "vatRate": 0.2}]}
                """.formatted(customer), 201);
        json(patch("/invoices/" + invoice.get("id").asText() + "/fixed-charge"), token, "{\"fixedCharge\": true}", 400);
        json(patch("/invoices/" + bill.get("id").asText() + "/fixed-charge"), token, "{\"fixedCharge\": false}", 200);
        assertThat(items(plan(token, "months=2&pipeline=false"), "FIXED_CHARGE")).isEmpty();
    }

    @Test
    void thePipelineItsVatAndTheBillsColourTheWeeks() throws Exception {
        String token = signUpAndLogin();
        bank(token, 1000);
        String customer = partner(token, "CUSTOMER", "Riad Fes");
        String vendor = partner(token, "VENDOR", "Sous-traitant");
        LocalDate finish = TODAY.plusDays(20);
        json(post("/deals"), token, """
                {"partnerId": "%s", "title": "Renovation riad", "stage": "OPEN", "amount": 10000,
                 "estimatedDeliveryDate": "%s", "paymentTerms": "60 jours fin de mois"}
                """.formatted(customer, finish), 201);
        json(post("/deals"), token, """
                {"partnerId": "%s", "title": "Sans date", "stage": "OPEN", "amount": 5000}
                """.formatted(customer), 201);
        json(post("/invoices"), token, """
                {"type": "VENDOR", "partnerId": "%s", "status": "SENT", "dueDate": "%s",
                 "lines": [{"description": "Travaux", "qty": 1, "unitPrice": 5000, "vatRate": 0}]}
                """.formatted(vendor, TODAY.plusDays(7)), 201);
        json(post("/tax-calendar/profiles"), token, "{\"vatRegime\": \"MONTHLY\"}", 201);

        JsonNode p = plan(token, "months=12&band=1000");
        LocalDate paid = finish.plusDays(60).with(TemporalAdjusters.lastDayOfMonth());
        List<JsonNode> pipeline = items(p, "PIPELINE");
        assertThat(pipeline).hasSize(1);
        assertThat(pipeline.get(0).get("amount").decimalValue()).isEqualByComparingTo("12000");
        assertThat(pipeline.get(0).get("date").asText()).isEqualTo(paid.toString());
        assertThat(pipeline.get(0).get("refType").asText()).isEqualTo("DEAL");
        assertThat(pipeline.get(0).get("basisDate").asText()).isEqualTo(finish.toString());
        JsonNode undated = gap(p, "DEALS_WITHOUT_DATE");
        assertThat(undated.get("count").asInt()).isEqualTo(1);
        assertThat(undated.get("amount").decimalValue()).isEqualByComparingTo("6000");

        // The deal's 2000 of VAT is due with the declaration of the month it is paid in.
        String period = paid.getYear() + "-" + String.format("%02d", paid.getMonthValue());
        JsonNode vat = items(p, "VAT").stream().filter(i -> i.get("label").asText().equals(period)).findFirst().orElseThrow();
        assertThat(vat.get("amount").decimalValue()).isEqualByComparingTo("-2000");
        // IS, IR and CNSS were never paid: their amounts are unknown.
        assertThat(gap(p, "TAX_AMOUNT_UNKNOWN")).isNotNull();

        // 1000 in the bank, a 5000 bill next week: red until the deal is paid, green after.
        JsonNode coverage = p.get("coverage");
        assertThat(coverage.get("status").asText()).isEqualTo("RED");
        assertThat(coverage.get("lowestBalance").decimalValue()).isEqualByComparingTo("-4000");
        assertThat(coverage.get("firstRedWeek").isNull()).isFalse();
        JsonNode weeks = p.get("weeks");
        assertThat(weeks.get(weeks.size() - 1).get("status").asText()).isEqualTo("GREEN");
        assertThat(p.get("totals").get("netWorkingCapital").decimalValue()).isEqualByComparingTo(
                p.get("cash").get("total").decimalValue().subtract(new BigDecimal("5000")));

        // Without the pipeline: no deal, still counted in the totals, and red to the end.
        JsonNode without = plan(token, "months=12&pipeline=false");
        assertThat(without.get("pipelineIncluded").asBoolean()).isFalse();
        assertThat(items(without, "PIPELINE")).isEmpty();
        assertThat(without.get("totals").get("pipeline").decimalValue()).isEqualByComparingTo("12000");
        JsonNode last = without.get("weeks").get(without.get("weeks").size() - 1);
        assertThat(last.get("status").asText()).isEqualTo("RED");

        json(get("/bank/cash-plan?months=30"), token, null, 400);
    }

    @Test
    void paymentTermsAreReadFromText() {
        LocalDate d = LocalDate.of(2026, 1, 10);
        assertThat(CashPlanService.payDate(d, null, 30)).isEqualTo(LocalDate.of(2026, 2, 9));
        assertThat(CashPlanService.payDate(d, "30 jours", 30)).isEqualTo(LocalDate.of(2026, 2, 9));
        assertThat(CashPlanService.payDate(d, "60 jours fin de mois", 30)).isEqualTo(LocalDate.of(2026, 3, 31));
        assertThat(CashPlanService.payDate(d, "45j FDM", 30)).isEqualTo(LocalDate.of(2026, 2, 28));
        assertThat(CashPlanService.payDate(d, "À réception", 30)).isEqualTo(d);
        assertThat(CashPlanService.payDate(d, "Net 15 days", 30)).isEqualTo(LocalDate.of(2026, 1, 25));
        assertThat(CashPlanService.payDate(d, "selon contrat", 30)).isEqualTo(LocalDate.of(2026, 2, 9));
    }

    @Test
    void aWeekIsRedBlueOrGreenAgainstTheBand() {
        BigDecimal band = new BigDecimal("1000");
        assertThat(CashPlanService.status(new BigDecimal("-1000.01"), band)).isEqualTo("RED");
        assertThat(CashPlanService.status(new BigDecimal("-1000"), band)).isEqualTo("BLUE");
        assertThat(CashPlanService.status(new BigDecimal("1000"), band)).isEqualTo("BLUE");
        assertThat(CashPlanService.status(new BigDecimal("1000.01"), band)).isEqualTo("GREEN");
    }
}
