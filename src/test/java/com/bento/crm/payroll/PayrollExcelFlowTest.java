package com.bento.crm.payroll;

import com.bento.crm.apitoken.security.ApiTokenPaths;
import com.bento.crm.common.context.TenantContext;
import com.bento.crm.common.model.UserRole;
import com.bento.crm.support.IntegrationTestBase;
import com.fasterxml.jackson.databind.JsonNode;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * The Excel exports end to end: a month with every payslip figure and totals equal to the screen's, the employees with
 * their family and qualifications, the three languages, and who may have them. The month is the current one, with test
 * rates for it only.
 */
class PayrollExcelFlowTest extends IntegrationTestBase {

    private static final YearMonth MONTH = YearMonth.from(HrLeaveService.today());

    @Autowired
    private JdbcTemplate jdbc;

    @AfterEach
    void clear() {
        TenantContext.clear();
        jdbc.update("DELETE FROM payroll_parameter WHERE source_ref = 'TEST'");
        jdbc.update("DELETE FROM payroll_scale WHERE source_ref = 'TEST'");
    }

    private void testParameters() {
        LocalDate from = MONTH.atDay(1), to = MONTH.atEndOfMonth();
        EngineFixtures.candidateValues().forEach((code, value) -> jdbc.update("""
                INSERT INTO payroll_parameter (code, value, unit, effective_from, effective_to, source_ref, status)
                VALUES (?, ?, 'RATE', ?, ?, 'TEST', 'CONVENTION')
                """, code, value, from, to));
        for (String scale : List.of(PayrollParameters.SENIORITY_SCALE, PayrollParameters.OVERTIME_SCALE)) {
            int pos = 1;
            for (PayrollParameters.Step s : EngineFixtures.candidateScales().get(scale)) {
                jdbc.update("""
                        INSERT INTO payroll_scale (scale, effective_from, effective_to, position, lower_bound, upper_bound, rate, source_ref, status)
                        VALUES (?, ?, ?, ?, ?, ?, ?, 'TEST', 'CONVENTION')
                        """, scale, from, to, pos++, s.lower(), s.upper(), s.rate());
            }
        }
    }

    private JsonNode json(MockHttpServletRequestBuilder req, String token, String body, int expected) throws Exception {
        req.header("Authorization", "Bearer " + token);
        if (body != null) req.contentType(MediaType.APPLICATION_JSON).content(body);
        var res = mockMvc.perform(req).andReturn().getResponse();
        String r = res.getContentAsString(StandardCharsets.UTF_8);
        assertThat(res.getStatus()).as(r).isEqualTo(expected);
        return r.isEmpty() ? null : objectMapper.readTree(r);
    }

    private XSSFWorkbook xlsx(MockHttpServletRequestBuilder req, String token, String body, String keep) throws Exception {
        req.header("Authorization", "Bearer " + token);
        if (body != null) req.contentType(MediaType.APPLICATION_JSON).content(body);
        var res = mockMvc.perform(req).andReturn().getResponse();
        assertThat(res.getStatus()).isEqualTo(200);
        assertThat(res.getContentType()).startsWith("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        assertThat(res.getHeader("Content-Disposition")).startsWith("attachment").contains(".xlsx");
        Files.write(Path.of("target", keep), res.getContentAsByteArray());
        return new XSSFWorkbook(new ByteArrayInputStream(res.getContentAsByteArray()));
    }

    /** The rows under the headers, by header; headers are the first row whose first cell is `first`. */
    private static List<Map<String, Cell>> rows(Sheet s, String first) {
        List<String> headers = null;
        List<Map<String, Cell>> out = new ArrayList<>();
        for (Row r : s) {
            if (headers == null) {
                if (r.getCell(0) == null || r.getCell(0).getCellType() != CellType.STRING || !r.getCell(0).getStringCellValue().equals(first)) continue;
                headers = new ArrayList<>();
                for (Cell c : r) headers.add(c.getStringCellValue());
                assertThat(headers).as("each header once").doesNotHaveDuplicates();
                continue;
            }
            Map<String, Cell> row = new LinkedHashMap<>();
            for (int i = 0; i < headers.size(); i++) row.put(headers.get(i), r.getCell(i));
            out.add(row);
        }
        assertThat(headers).as("headers of " + s.getSheetName()).isNotNull();
        return out;
    }

    private static Map<String, Cell> row(List<Map<String, Cell>> rows, String header, String value) {
        return rows.stream().filter(r -> value.equals(text(r, header))).findFirst().orElseThrow(() -> new AssertionError("No row " + value));
    }

    private static String text(Map<String, Cell> row, String header) {
        assertThat(row).containsKey(header);
        Cell c = row.get(header);
        return c == null || c.getCellType() == CellType.BLANK ? null : c.getStringCellValue();
    }

    /** Fails when the cell is not a real number. */
    private static BigDecimal number(Map<String, Cell> row, String header) {
        assertThat(row).containsKey(header);
        assertThat(row.get(header).getCellType()).as(header).isEqualTo(CellType.NUMERIC);
        return new BigDecimal(String.valueOf(row.get(header).getNumericCellValue())).setScale(2, java.math.RoundingMode.HALF_UP);
    }

    private static LocalDate day(Map<String, Cell> row, String header) {
        assertThat(DateUtil.isCellDateFormatted(row.get(header))).as(header).isTrue();
        return row.get(header).getLocalDateTimeCellValue().toLocalDate();
    }

    private record Staff(String token, String karim, String nadia, String left) {}

    /** Karim: 9 years of seniority, two allowances, transport by his department, housed; Nadia: a loan; Omar has left. */
    private Staff staff() throws Exception {
        testParameters();
        String token = signUpAndLogin();
        String it = costCenter(token, "IT");
        json(put("/payroll-settings"), token, "{\"mode\": \"CALCULATED\"}", 200);
        String month = MONTH.atDay(1).toString();
        json(put("/payroll-settings/parameters/TRANSPORT_EXEMPT_CAP_MONTH"), token,
                "{\"value\": 750, \"effectiveFrom\": \"" + month + "\", \"reason\": \"Test\"}", 200);
        String grade = json(post("/hr/grades"), token, "{\"code\": \"CJ\", \"name\": \"Cadre junior\", \"rank\": 2}", 201).get("id").asText();
        json(put("/hr/grades/" + grade + "/brackets"), token, "{\"effectiveFrom\": \"2020-01-01\", \"min\": 7000, \"max\": 13000}", 200);
        String top = json(post("/hr/org-units"), token, "{\"name\": \"Direction\"}", 201).get("id").asText();
        String unit = json(post("/hr/org-units"), token, "{\"name\": \"Ventes\", \"parentId\": \"" + top + "\"}", 201).get("id").asText();
        String karim = json(post("/employees"), token, """
                {"firstName": "Karim", "lastName": "Alaoui", "cin": "BK100", "cnssNumber": "0100", "hireDate": "%s", "jobTitle": "Vendeur",
                 "monthlyGross": 8000, "dependents": 1, "maritalStatus": "MARRIED", "department": "Ventes", "costCenterId": "%s",
                 "cimrNumber": "C-77", "cimrEmployeeRate": 0.06, "cimrEmployerRate": 0.078,
                 "allowances": [{"label": "Prime de caisse", "amount": 300, "taxable": true, "cnssSubject": true},
                                {"label": "Indemnité de lait", "amount": 150, "taxable": false, "cnssSubject": false}],
                 "profile": {"gradeId": "%s", "orgUnitId": "%s", "housing": "ALLOWANCE", "housingAmount": 1000,
                             "rib": "011780000012345678901234", "bankName": "Banque Test", "insuranceNumber": "P-9"}}
                """.formatted(MONTH.atDay(1).minusYears(9), it, grade, unit), 201).get("id").asText();
        String nadia = json(post("/employees"), token, """
                {"firstName": "Nadia", "lastName": "Tazi", "cin": "BK200", "cnssNumber": "200", "hireDate": "%s", "monthlyGross": 12000,
                 "irHomeLoanInterest": 2000}
                """.formatted(MONTH.atDay(1).minusMonths(14)), 201).get("id").asText();
        String left = json(post("/employees"), token, """
                {"firstName": "Omar", "lastName": "Kettani", "cin": "BK300", "hireDate": "2020-01-01", "exitDate": "%s", "monthlyGross": 9000}
                """.formatted(MONTH.atDay(1).minusDays(1)), 201).get("id").asText();
        for (JsonNode el : json(get("/payroll-elements"), token, null, 200)) {
            if (el.get("code").asText().equals("TRANSPORT")) json(put("/payroll-elements/" + el.get("id").asText() + "/assignments"), token,
                    "[{\"targetType\": \"DEPARTMENT\", \"department\": \"Ventes\", \"value\": 900}]", 200);
        }
        return new Staff(token, karim, nadia, left);
    }

    @Test
    void theMonthHoldsEveryPayslipFigureAndItsTotalsAreTheScreens() throws Exception {
        Staff s = staff();
        String id = json(post("/payroll-calcs"), s.token(), "{\"period\": \"" + MONTH + "\"}", 201).get("id").asText();
        json(put("/payroll-calcs/" + id + "/items"), s.token(), """
                [{"employeeId": "%1$s", "kind": "BONUS_TAXABLE", "label": "Prime Aïd", "amount": 500},
                 {"employeeId": "%1$s", "kind": "OVERTIME_25", "quantity": 4},
                 {"employeeId": "%2$s", "kind": "ADVANCE", "label": "Avance", "amount": 700},
                 {"employeeId": "%2$s", "kind": "UNPAID_LEAVE_DAYS", "quantity": 2}]
                """.formatted(s.karim(), s.nadia()), 200);
        JsonNode run = json(get("/payroll-calcs/" + id), s.token(), null, 200);

        XSSFWorkbook wb = xlsx(get("/payroll-calcs/" + id + "/export.xlsx?lang=fr"), s.token(), null, "payroll-fr.xlsx");
        assertThat(wb.getNumberOfSheets()).isEqualTo(3);
        Sheet sheet = wb.getSheet("Paie");
        assertThat(sheet.getRow(0).getCell(0).getStringCellValue()).isNotBlank();
        assertThat(sheet.getRow(1).getCell(0).getStringCellValue()).contains(String.valueOf(MONTH.getYear()), "Brouillon");
        List<Map<String, Cell>> rows = rows(sheet, "Nom");
        assertThat(rows).as("two employees and the totals").hasSize(3);

        // The totals row is the screen's tiles.
        Map<String, Cell> total = rows.get(2);
        assertThat(text(total, "Nom")).isEqualTo("Total");
        Map<String, String> tiles = Map.of("Salaires bruts (imposable et non imposable)", "grossSalaries", "Total cotisations salariales", "employeeSocial",
                "IR retenu", "incomeTax", "Net à payer", "netPay", "Total charges patronales", "employerSocial",
                "Total avances, prêts et retenues", "advances");
        tiles.forEach((header, field) -> {
            assertThat(number(total, header)).as(header).isEqualByComparingTo(run.get(field).decimalValue());
            assertThat(number(rows.get(0), header).add(number(rows.get(1), header))).as("sum of " + header).isEqualByComparingTo(number(total, header));
        });

        // The detail adds up on each row, and says what the payslip says.
        for (JsonNode slip : run.get("payslips")) {
            Map<String, Cell> r = row(rows, "Nom", slip.get("employeeName").asText());
            BigDecimal gross = add(r, "Salaire de base du mois", "Absences non rémunérées", "Prime d'ancienneté", "Heures sup. +25 %",
                    "Prime de caisse", "Prime Aïd", "Indemnité de logement", "Indemnité de transport (au-delà du plafond)");
            assertThat(gross).as("gross in detail").isEqualByComparingTo(slip.get("gross").decimalValue()).isEqualByComparingTo(number(r, "Brut imposable"));
            assertThat(add(r, "Indemnité de lait (non imposable)", "Indemnité de transport")).isEqualByComparingTo(slip.get("nonTaxable").decimalValue());
            assertThat(add(r, "CNSS (salarié)", "AMO (salarié)", "CIMR (salarié)")).isEqualByComparingTo(number(r, "Total cotisations salariales"));
            assertThat(add(r, "CNSS (patronale)", "AMO (patronale)", "AMO, participation de solidarité", "CIMR (patronale)", "Prestations familiales",
                    "Taxe de formation professionnelle")).isEqualByComparingTo(slip.get("employerTotal").decimalValue());
            assertThat(number(r, "IR avant réduction pour charges de famille").subtract(number(r, "Réduction pour charges de famille")))
                    .isEqualByComparingTo(number(r, "IR retenu"));
            assertThat(number(r, "Net imposable")).isEqualByComparingTo(slip.get("netTaxable").decimalValue());
        }
        Map<String, Cell> k = row(rows, "Nom", "Karim Alaoui");
        assertThat(text(k, "N° CNSS")).as("numbers of people stay text").isEqualTo("0100");
        assertThat(text(k, "Unité (actuelle)")).isEqualTo("Direction / Ventes");
        assertThat(text(k, "Grade (actuel)")).isEqualTo("CJ · Cadre junior");
        assertThat(text(k, "Centre de coût")).startsWith("IT");
        assertThat(day(k, "Date d'embauche")).isEqualTo(MONTH.atDay(1).minusYears(9));
        assertThat(k.get("Net à payer").getCellStyle().getDataFormatString()).isEqualTo("#,##0.00");
        assertThat(number(row(rows, "Nom", "Nadia Tazi"), "Intérêts du prêt logement déduits")).isPositive();
        assertThat(number(row(rows, "Nom", "Nadia Tazi"), "Avance")).isEqualByComparingTo("700");

        // Every line, and the breakdown adding up like the screen's.
        int lines = 0;
        for (JsonNode slip : run.get("payslips")) lines += slip.get("lines").size();
        List<Map<String, Cell>> long_ = rows(wb.getSheet("Lignes de bulletin"), "Salarié");
        assertThat(long_).hasSize(lines);
        assertThat(long_).filteredOn(r -> "CNSS_EMPLOYER".equals(text(r, "Code"))).hasSize(2)
                .allMatch(r -> "Employeur".equals(text(r, "Salarié ou employeur")));
        assertThat(long_).allSatisfy(r -> number(r, "Montant"));
        List<Map<String, Cell>> split = rows(wb.getSheet("Ventilation"), "Centre de coût");
        assertThat(split).hasSize(json(get("/payroll-calcs/" + id + "/breakdown"), s.token(), null, 200).get("rows").size() + 1);
        Map<String, Cell> all = split.get(split.size() - 1);
        assertThat(number(all, "Versé")).isEqualByComparingTo(run.get("grossSalaries").decimalValue());
        assertThat(number(all, "Versé").subtract(number(all, "Retenu"))).isEqualByComparingTo(run.get("netPay").decimalValue());
        assertThat(number(all, "Part patronale")).isEqualByComparingTo(run.get("employerSocial").decimalValue());

        // A validated month, in English and Arabic; an unknown language gives French.
        json(post("/payroll-calcs/" + id + "/validate"), s.token(), null, 200);
        XSSFWorkbook en = xlsx(get("/payroll-calcs/" + id + "/export.xlsx?lang=en"), s.token(), null, "payroll-en.xlsx");
        assertThat(en.getSheet("Payroll").getRow(1).getCell(0).getStringCellValue()).contains("Payroll of", "Validated");
        List<Map<String, Cell>> english = rows(en.getSheet("Payroll"), "Name");
        assertThat(number(english.get(2), "Net to pay")).isEqualByComparingTo(run.get("netPay").decimalValue());
        XSSFWorkbook ar = xlsx(get("/payroll-calcs/" + id + "/export.xlsx?lang=ar"), s.token(), null, "payroll-ar.xlsx");
        assertThat(ar.getSheet("الأجور").isRightToLeft()).isTrue();
        assertThat(number(rows(ar.getSheet("الأجور"), "الاسم").get(2), "الصافي للأداء")).isEqualByComparingTo(run.get("netPay").decimalValue());
        assertThat(xlsx(get("/payroll-calcs/" + id + "/export.xlsx?lang=xx"), s.token(), null, "payroll-xx.xlsx").getSheet("Paie")).isNotNull();

        // Another organization has nothing there.
        json(get("/payroll-calcs/" + id + "/export.xlsx"), signUpAndLogin(), null, 404);
    }

    private static BigDecimal add(Map<String, Cell> row, String... headers) {
        BigDecimal t = BigDecimal.ZERO;
        for (String h : headers) t = t.add(number(row, h));
        return t;
    }

    @Test
    void theEmployeesComeWithTheirPayDataFamilyAndQualifications() throws Exception {
        Staff s = staff();
        String karim = "/employees/" + s.karim();
        json(post(karim + "/family"), s.token(), """
                {"relationship": "SPOUSE", "name": "Salma Idrissi", "cin": "S1", "workStatus": "WORKING", "socialCover": true,
                 "marriages": [{"startedOn": "2015-05-01"}]}""", 201);
        json(post(karim + "/family"), s.token(), "{\"relationship\": \"CHILD\", \"name\": \"Lina\", \"birthDate\": \""
                + MONTH.atDay(1).minusYears(8) + "\"}", 201);
        json(post(karim + "/qualifications"), s.token(), "{\"title\": \"Licence\", \"school\": \"Université\", \"obtainedYear\": 2014, \"category\": \"PERSONAL\"}", 201);

        String chosen = "{\"employeeIds\": [\"%s\", \"%s\", \"%s\"], \"lang\": \"en\"}".formatted(s.nadia(), s.karim(), UUID.randomUUID());
        XSSFWorkbook wb = xlsx(post("/employees/export.xlsx"), s.token(), chosen, "employees-en.xlsx");
        List<Map<String, Cell>> rows = rows(wb.getSheet("Employees"), "Last name");
        assertThat(rows).as("the two chosen, in that order, and the totals").hasSize(3);
        assertThat(rows.stream().map(r -> r.get("Last name").getStringCellValue())).containsExactly("Tazi", "Alaoui", "Total");
        Map<String, Cell> k = rows.get(1);
        assertThat(number(k, "Monthly base salary")).isEqualByComparingTo("8000");
        assertThat(number(k, "Prime de caisse")).isEqualByComparingTo("300");
        assertThat(number(k, "Indemnité de lait (non-taxable)")).isEqualByComparingTo("150");
        assertThat(number(k, "Indemnité de transport")).as("the whole allowance, above the cap or not").isEqualByComparingTo("900");
        assertThat(number(k, "Housing, monthly amount")).isEqualByComparingTo("1000");
        assertThat(k).as("housing once").doesNotContainKey("Indemnité de logement");
        assertThat(text(k, "RIB")).isEqualTo("011780000012345678901234");
        assertThat(text(k, "Policy number")).isEqualTo("P-9");
        assertThat(k.get("CIMR employee rate").getCellStyle().getDataFormatString()).isEqualTo("0.00%");
        assertThat(number(k, "Dependants for income tax")).isEqualByComparingTo("2");
        assertThat(text(k, "Dependants from the family records")).isEqualTo("Yes");
        assertThat(text(k, "Spouse")).isEqualTo("Salma Idrissi");
        assertThat(number(k, "Children")).isEqualByComparingTo("1");
        assertThat(number(k, "Years of seniority")).isEqualByComparingTo("9");
        assertThat(text(k, "Position in the bracket")).isEqualTo("In bracket");
        assertThat(day(k, "Hire date")).isEqualTo(MONTH.atDay(1).minusYears(9));
        assertThat(rows.get(0).get("Spouse")).isNull();
        assertThat(number(rows.get(2), "Monthly base salary")).isEqualByComparingTo("20000");

        // The gross of a full month is what the month calculates without one-off items.
        String id = json(post("/payroll-calcs"), s.token(), "{\"period\": \"" + MONTH + "\"}", 201).get("id").asText();
        String gross = "Gross for a full month (with seniority, before bonuses and overtime)";
        for (JsonNode slip : json(get("/payroll-calcs/" + id), s.token(), null, 200).get("payslips")) {
            assertThat(number(row(rows, "CIN", slip.get("cin").asText()), gross))
                    .isEqualByComparingTo(slip.get("gross").decimalValue().add(slip.get("nonTaxable").decimalValue()));
        }

        List<Map<String, Cell>> family = rows(wb.getSheet("Family"), "Employee");
        assertThat(family).hasSize(2);
        assertThat(text(family.get(0), "Relationship")).isEqualTo("Spouse");
        assertThat(day(family.get(0), "Married on")).isEqualTo(LocalDate.of(2015, 5, 1));
        assertThat(day(family.get(1), "Birth date")).isEqualTo(MONTH.atDay(1).minusYears(8));
        assertThat(text(family.get(1), "Income tax")).isEqualTo("Counts for income tax");
        List<Map<String, Cell>> held = rows(wb.getSheet("Qualifications"), "Employee");
        assertThat(held).hasSize(1);
        assertThat(text(held.get(0), "Diploma or certification")).isEqualTo("Licence");
        assertThat(number(held.get(0), "Year obtained")).isEqualByComparingTo("2014");

        // Without a choice: everyone, those who left included, without a gross for them.
        List<Map<String, Cell>> all = rows(xlsx(post("/employees/export.xlsx"), s.token(), "{\"lang\": \"fr\"}", "employees-fr.xlsx").getSheet("Salariés"), "Nom");
        assertThat(all).hasSize(4);
        Map<String, Cell> omar = row(all, "Nom", "Kettani");
        assertThat(text(omar, "En poste")).isEqualTo("Non");
        assertThat(day(omar, "Date de sortie")).isEqualTo(MONTH.atDay(1).minusDays(1));
        assertThat(omar.get("Brut d'un mois complet (avec ancienneté, avant primes ponctuelles et heures sup.)")).isNull();
        assertThat(xlsx(post("/employees/export.xlsx"), s.token(), "{\"lang\": \"ar\"}", "employees-ar.xlsx").getSheet("الموظفون").isRightToLeft()).isTrue();

        // Another organization gets none of them, even by id.
        XSSFWorkbook other = xlsx(post("/employees/export.xlsx"), signUpAndLogin(), chosen, "employees-other.xlsx");
        assertThat(rows(other.getSheet("Employees"), "Last name")).hasSize(1);
        assertThat(rows(other.getSheet("Family"), "Employee")).isEmpty();
    }

    @Test
    void whoCannotSeeTheDataCannotHaveTheFile() throws Exception {
        Staff s = staff();
        String id = json(post("/payroll-calcs"), s.token(), "{\"period\": \"" + MONTH + "\"}", 201).get("id").asText();
        Map<String, String> jobs = new LinkedHashMap<>();
        for (JsonNode j : json(get("/access/job-roles"), s.token(), null, 200)) jobs.put(j.get("code").asText(), j.get("id").asText());

        // HR without the payroll: the employees, not the payroll's own elements nor the month.
        String hr = as(s.token(), jobs.get("HR_OFFICER"));
        json(get("/payroll-elements"), hr, null, 403);
        json(get("/payroll-calcs/" + id + "/export.xlsx"), hr, null, 403);
        Map<String, Cell> k = row(rows(xlsx(post("/employees/export.xlsx"), hr, "{\"lang\": \"en\"}", "employees-hr.xlsx").getSheet("Employees"),
                "Last name"), "Last name", "Alaoui");
        assertThat(number(k, "Prime de caisse")).as("typed on the employee: HR sees it").isEqualByComparingTo("300");
        assertThat(k).doesNotContainKeys("Indemnité de transport", "Gross for a full month (with seniority, before bonuses and overtime)");

        // The payroll officer has both; someone with neither right has none.
        String payroll = as(s.token(), jobs.get("PAYROLL_OFFICER"));
        xlsx(get("/payroll-calcs/" + id + "/export.xlsx"), payroll, null, "payroll-officer.xlsx");
        assertThat(rows(xlsx(post("/employees/export.xlsx"), payroll, "{\"lang\": \"en\"}", "employees-officer.xlsx").getSheet("Employees"),
                "Last name").get(0)).containsKey("Indemnité de transport");
        String sales = as(s.token(), jobs.get("SALES_REP"));
        json(get("/payroll-calcs/" + id + "/export.xlsx"), sales, null, 403);
        json(post("/employees/export.xlsx"), sales, "{}", 403);

        // API tokens and the assistant: closed whatever their scopes.
        Set<String> scopes = Set.of("payroll:read", "payroll:write");
        assertThat(ApiTokenPaths.allows("POST", "/employees/export.xlsx", scopes)).isFalse();
        assertThat(ApiTokenPaths.allows("GET", "/payroll-calcs/" + id + "/export.xlsx", scopes)).isFalse();
    }

    private String as(String admin, String job) throws Exception {
        assertThat(job).isNotNull();
        String user = tokenForNewUser(orgIdOf(admin), UserRole.MANAGER);
        json(put("/access/users/" + userIdOf(user)), admin, "{\"jobRoleId\": \"" + job + "\"}", 200);
        return reissue(user);
    }
}
