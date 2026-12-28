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
        testParameters(MONTH);
    }

    private void testParameters(YearMonth month) {
        LocalDate from = month.atDay(1), to = month.atEndOfMonth();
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

    /** Same, for a sheet that repeats its headers under several groups: "group / header". The first row under the headers starts the data. */
    private static List<Map<String, Cell>> grouped(Sheet s, String first) {
        for (int n = 1; n <= s.getLastRowNum(); n++) {
            Row heads = s.getRow(n);
            if (heads == null || heads.getCell(0) == null || !first.equals(heads.getCell(0).toString())) continue;
            List<String> keys = new ArrayList<>();
            String group = "";
            for (Cell c : heads) {
                Cell band = s.getRow(n - 1) == null ? null : s.getRow(n - 1).getCell(c.getColumnIndex());
                if (band != null) group = band.getStringCellValue();
                keys.add(group.isEmpty() ? c.getStringCellValue() : group + " / " + c.getStringCellValue());
            }
            assertThat(keys).as("each header once per group").doesNotHaveDuplicates();
            List<Map<String, Cell>> out = new ArrayList<>();
            for (int d = n + 1; d <= s.getLastRowNum(); d++) {
                Map<String, Cell> row = new LinkedHashMap<>();
                for (int i = 0; i < keys.size(); i++) row.put(keys.get(i), s.getRow(d).getCell(i));
                out.add(row);
            }
            return out;
        }
        throw new AssertionError("No headers in " + s.getSheetName());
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

    // ── Contributions and income tax ──

    private static final String CONTRIBUTIONS = "/payroll-declarations/contributions.xlsx";
    /** The other calculated month and the typed one, in the same year as MONTH. */
    private static final YearMonth DRAFT = MONTH.getMonthValue() == 1 ? MONTH.plusMonths(1) : MONTH.minusMonths(1);
    private static final YearMonth TYPED = MONTH.getMonthValue() <= 6 ? MONTH.plusMonths(3) : MONTH.minusMonths(3);

    private static List<Map<String, Cell>> of(List<Map<String, Cell>> rows, YearMonth month) {
        return rows.stream().filter(r -> r.get("Month") != null && r.get("Month").getCellType() == CellType.NUMERIC
                && day(r, "Month").equals(month.atDay(1))).toList();
    }

    private static Map<String, Cell> due(XSSFWorkbook wb, YearMonth month, String contribution) {
        return row(of(rows(wb.getSheet("Due and paid"), "Month"), month), "Contribution", contribution);
    }

    @Test
    void theContributionsOfTheYearAreThePayrollsAndTheDeclarations() throws Exception {
        Staff s = staff();
        testParameters(DRAFT);
        json(put("/payroll-settings/parameters/TRANSPORT_EXEMPT_CAP_MONTH"), s.token(),
                "{\"value\": 750, \"effectiveFrom\": \"" + DRAFT.atDay(1) + "\", \"reason\": \"Test\"}", 200);
        String id = json(post("/payroll-calcs"), s.token(), "{\"period\": \"" + MONTH + "\"}", 201).get("id").asText();
        json(post("/payroll-calcs/" + id + "/validate"), s.token(), null, 200);
        json(post("/payroll-calcs"), s.token(), "{\"period\": \"" + DRAFT + "\"}", 201);
        json(post("/payroll-runs"), s.token(), """
                {"period": "%s", "grossSalaries": 20000, "employeeSocial": 1100, "incomeTax": 900, "employerSocial": 3300}
                """.formatted(TYPED), 201);
        JsonNode run = json(get("/payroll-calcs/" + id), s.token(), null, 200);
        String year = CONTRIBUTIONS + "?lang=en&period=" + MONTH.getYear();

        XSSFWorkbook wb = xlsx(get(year + "&family=true"), s.token(), null, "contributions-year.xlsx");
        List<Map<String, Cell>> detail = rows(wb.getSheet("Detail"), "Name");
        boolean omar = DRAFT.isBefore(MONTH);
        // Karim has six contributions and the solidarity one, the others no CIMR; Omar left just before MONTH; and the totals.
        assertThat(detail).hasSize(2 * (7 + 6) + (omar ? 6 : 0) + 1);
        List<Map<String, Cell>> month = of(detail, MONTH);
        assertThat(sum(month, "Employee amount")).as("as on the payroll month")
                .isEqualByComparingTo(run.get("employeeSocial").decimalValue().add(run.get("incomeTax").decimalValue()));
        assertThat(sum(month, "Employer amount")).isEqualByComparingTo(run.get("employerSocial").decimalValue());
        for (JsonNode slip : run.get("payslips")) {
            List<Map<String, Cell>> mine = month.stream().filter(r -> slip.get("employeeName").asText().equals(text(r, "Name"))).toList();
            Map<String, Cell> cnss = row(mine, "Contribution", "CNSS");
            assertThat(number(cnss, "Employee amount")).isEqualByComparingTo(slip.get("cnssEmployee").decimalValue());
            assertThat(number(cnss, "Contribution base")).as("above the ceiling").isEqualByComparingTo(number(cnss, "Monthly ceiling"));
            assertThat(text(cnss, "Ceiling applied")).isEqualTo("Yes");
            Map<String, Cell> amo = row(mine, "Contribution", "AMO");
            assertThat(number(amo, "Contribution base")).isEqualByComparingTo(slip.get("grossCnss").decimalValue());
            assertThat(number(amo, "Employer amount").add(number(row(mine, "Contribution", "AMO, solidarity"), "Employer amount")))
                    .isEqualByComparingTo(slip.get("amoEmployer").decimalValue());
            Map<String, Cell> ir = row(mine, "Contribution", "Income tax (IR)");
            assertThat(number(ir, "Net taxable")).isEqualByComparingTo(slip.get("netTaxable").decimalValue());
            assertThat(number(ir, "Income tax before the family deduction").subtract(number(ir, "Family deduction")))
                    .isEqualByComparingTo(number(ir, "Income tax due")).isEqualByComparingTo(slip.get("ir").decimalValue());
            assertThat(amo.get("Net taxable")).as("the tax columns are the tax's only").isNull();
        }
        Map<String, Cell> karim = row(person(month, "Karim Alaoui"), "Contribution", "CIMR");
        assertThat(text(karim, "CIMR number")).isEqualTo("C-77");
        assertThat(karim.get("Employer rate").getNumericCellValue()).isEqualTo(0.078);
        assertThat(karim.get("Employer rate").getCellStyle().getDataFormatString()).isEqualTo("0.00%");

        // Nothing paid yet: due as the declarations screen has it, the draft month only provisional.
        String cnssPath = "/payroll-declarations/cnss/" + MONTH, irPath = "/payroll-declarations/ir/" + MONTH;
        BigDecimal cnssDue = json(get(cnssPath), s.token(), null, 200).get("state").get("amount").decimalValue();
        BigDecimal irDue = json(get(irPath), s.token(), null, 200).get("state").get("amount").decimalValue();
        List<Map<String, Cell>> declared = rows(wb.getSheet("Declarations"), "Month");
        assertThat(declared).as("the validated month only, and the totals").hasSize(4);
        assertThat(number(row(declared, "Declaration", "CNSS"), "Due for the whole declaration")).isEqualByComparingTo(cnssDue);
        assertThat(number(row(declared, "Declaration", "Income tax (IR)"), "Due less paid")).isEqualByComparingTo(irDue);
        BigDecimal slip = BigDecimal.ZERO;
        for (String c : List.of("CNSS", "AMO", "AMO, solidarity", "Family allowances", "Professional training tax")) {
            slip = slip.add(number(due(wb, MONTH, c), "Due"));
            assertThat(number(due(wb, MONTH, c), "Paid")).isEqualByComparingTo("0");
            assertThat(number(due(wb, MONTH, c), "Remaining")).isEqualByComparingTo(number(due(wb, MONTH, c), "Due"));
        }
        assertThat(slip).as("the contributions of the CNSS declaration").isEqualByComparingTo(cnssDue);
        assertThat(number(due(wb, MONTH, "Income tax (IR)"), "Due")).isEqualByComparingTo(irDue);
        Map<String, Cell> cimr = due(wb, MONTH, "CIMR");
        assertThat(text(cimr, "Payment")).isEqualTo("Not paid");
        assertThat(number(cimr, "Paid")).isEqualByComparingTo("0");
        assertThat(number(cimr, "Remaining")).isEqualByComparingTo(number(cimr, "Due"));
        assertThat(cimr.get("Deadline")).as("Bento knows no CIMR deadline").isNull();
        assertThat(text(row(declared, "Declaration", "CIMR"), "Status")).isEqualTo("Not paid");
        Map<String, Cell> draft = due(wb, DRAFT, "AMO");
        assertThat(text(draft, "Payroll")).isEqualTo("Draft");
        assertThat(draft.get("Due")).isNull();
        assertThat(number(draft, "Provisional (draft month)")).isPositive();

        // The other months: no payroll, not zeros; the typed one only has its totals.
        List<Map<String, Cell>> months = rows(wb.getSheet("Months"), "Month");
        assertThat(months).hasSize(12);
        assertThat(months.stream().filter(r -> "No payroll".equals(text(r, "Payroll")))).hasSize(9)
                .allMatch(r -> r.get("Employees") == null && r.get("Income tax") == null);
        Map<String, Cell> typed = row(months, "Payroll", "Totals typed in");
        assertThat(day(typed, "Month")).isEqualTo(TYPED.atDay(1));
        assertThat(number(typed, "Income tax")).isEqualByComparingTo("900");
        assertThat(of(rows(wb.getSheet("Due and paid"), "Month"), TYPED)).singleElement().satisfies(r -> {
            assertThat(text(r, "Payroll")).isEqualTo("Totals typed in");
            assertThat(r.get("Due")).isNull();
        });

        // The months side by side, and the employees: the same totals.
        List<Map<String, Cell>> summary = grouped(wb.getSheet("Summary"), "Contribution");
        assertThat(summary).hasSize(8);
        BigDecimal all = number(detail.get(detail.size() - 1), "Total");
        String current = MONTH.getMonth().getDisplayName(java.time.format.TextStyle.FULL, java.util.Locale.ENGLISH) + " " + MONTH.getYear();
        assertThat(number(summary.get(7), "Whole period / Total")).isEqualByComparingTo(all);
        assertThat(number(summary.get(7), current + " / Total")).isEqualByComparingTo(sum(month, "Total"));
        assertThat(summary.get(0).keySet().stream().filter(k -> k.endsWith("No payroll / Total"))).hasSize(9)
                .allMatch(k -> "No payroll".equals(text(summary.get(0), k)));
        List<Map<String, Cell>> people = grouped(wb.getSheet("By employee"), "Name");
        assertThat(people).hasSize(omar ? 4 : 3);
        Map<String, Cell> everyone = people.get(people.size() - 1);
        assertThat(number(everyone, "Whole period / Total")).isEqualByComparingTo(all);
        assertThat(number(everyone, "Total by month / " + current)).isEqualByComparingTo(sum(month, "Total"));
        assertThat(number(everyone, "Due and paid / Due").add(number(everyone, "Due and paid / Provisional (draft month)"))).isEqualByComparingTo(all);
        assertThat(rows(wb.getSheet("Family"), "Employee")).as("asked for, nobody recorded").isEmpty();

        // The CNSS slip paid in full, the income tax in part, and a transfer to the CIMR in the ledger.
        String today = HrLeaveService.today().toString();
        // Filed: the file itself needs the CNSS's own préétabli, PayrollDeclarationFlowTest covers it.
        jdbc.update("""
                INSERT INTO payroll_declaration (organization_id, kind, period, status, filed_on) VALUES (?, 'CNSS_BDS', ?, 'FILED', ?)
                ON CONFLICT (organization_id, kind, period) DO UPDATE SET status = 'FILED', filed_on = excluded.filed_on
                """, orgIdOf(s.token()), MONTH.toString(), HrLeaveService.today());
        json(put(cnssPath + "/status"), s.token(), "{\"status\": \"PAID\", \"paidOn\": \"%s\", \"principal\": %s, \"paymentReference\": \"D-42\"}"
                .formatted(today, cnssDue), 200);
        json(put(irPath + "/status"), s.token(), "{\"status\": \"PAID\", \"paidOn\": \"%s\", \"paymentMethod\": \"SIR\", \"principal\": %s}"
                .formatted(today, irDue.subtract(BigDecimal.ONE)), 200);
        Map<String, String> ids = new LinkedHashMap<>();
        json(get("/ledger/accounts"), s.token(), null, 200).forEach(a -> ids.put(a.get("code").asText(), a.get("id").asText()));
        json(post("/ledger/entries"), s.token(), """
                {"entryDate": "%s", "description": "Virement CIMR", "lines": [{"accountId": "%s", "debit": 1200}, {"accountId": "%s", "credit": 1200}]}
                """.formatted(today, ids.get("4443"), ids.get("5161")), 201);
        XSSFWorkbook paid = xlsx(get(CONTRIBUTIONS + "?lang=en&period=" + MONTH), s.token(), null, "contributions-paid.xlsx");
        assertThat(paid.getSheet("Family")).as("not asked for").isNull();
        assertThat(text(due(paid, MONTH, "AMO"), "Payment")).isEqualTo("Paid");
        assertThat(number(due(paid, MONTH, "AMO"), "Paid")).isEqualByComparingTo(number(due(paid, MONTH, "AMO"), "Due"));
        assertThat(number(due(paid, MONTH, "AMO"), "Remaining")).isEqualByComparingTo("0");
        assertThat(day(due(paid, MONTH, "AMO"), "Paid on")).isEqualTo(HrLeaveService.today());
        assertThat(due(paid, MONTH, "Income tax (IR)").get("Paid")).as("a part payment is not split by employee or contribution").isNull();
        assertThat(number(row(rows(paid.getSheet("Declarations"), "Month"), "Declaration", "Income tax (IR)"), "Due less paid")).isEqualByComparingTo("1");
        assertThat(text(row(rows(paid.getSheet("Declarations"), "Month"), "Declaration", "CNSS"), "Reference")).isEqualTo("D-42");
        List<Map<String, Cell>> payments = rows(paid.getSheet("Ledger payments"), "Date");
        assertThat(payments).hasSize(2);
        assertThat(text(payments.get(0), "Contributions on this account")).isEqualTo("CIMR");
        assertThat(number(payments.get(0), "Amount")).isEqualByComparingTo("1200");

        // The CIMR: refused when it can't be right, then recorded, and it blocks reopening the month like the others.
        String cimrPath = "/payroll-declarations/cimr/" + MONTH;
        JsonNode owed = json(get(cimrPath), s.token(), null, 200);
        BigDecimal cimrDue = owed.get("state").get("amount").decimalValue();
        assertThat(cimrDue).isPositive().isEqualByComparingTo(number(cimr, "Due"))
                .isEqualByComparingTo(owed.get("employee").decimalValue().add(owed.get("employer").decimalValue()));
        assertThat(owed.get("rows")).singleElement().satisfies(r -> {
            assertThat(r.get("name").asText()).isEqualTo("Karim Alaoui");
            assertThat(r.get("cimrNumber").asText()).isEqualTo("C-77");
            assertThat(r.get("employerRate").decimalValue()).isEqualByComparingTo("0.078");
        });
        json(put(cimrPath + "/status"), s.token(), "{\"status\": \"FILED\"}", 400);
        json(put(cimrPath + "/status"), s.token(), "{\"status\": \"PAID\"}", 400);
        json(put(cimrPath + "/status"), s.token(), "{\"status\": \"PAID\", \"paidOn\": \"2099-01-01\"}", 400);
        json(put(cimrPath + "/status"), s.token(), "{\"status\": \"PAID\", \"paidOn\": \"" + today + "\", \"paymentMethod\": \"SIR\"}", 400);
        json(put(cimrPath + "/status"), s.token(), "{\"status\": \"PAID\", \"paidOn\": \"" + today + "\", \"principal\": -1}", 400);
        json(put("/payroll-declarations/cimr/" + DRAFT + "/status"), s.token(), "{\"status\": \"PAID\", \"paidOn\": \"" + today + "\"}", 400);
        JsonNode st = json(put(cimrPath + "/status"), s.token(), "{\"status\": \"PAID\", \"paidOn\": \"%s\", \"paymentReference\": \"VIR-7\"}"
                .formatted(today), 200);
        assertThat(st.get("principal").decimalValue()).as("the whole amount unless another is given").isEqualByComparingTo(cimrDue);
        assertThat(st.hasNonNull("filedOn")).isFalse();
        assertThat(json(get("/payroll-declarations?year=" + MONTH.getYear()), s.token(), null, 200).get("months").get(MONTH.getMonthValue() - 1)
                .get("cimr").get("status").asText()).isEqualTo("PAID");
        assertThat(json(post("/payroll-calcs/" + id + "/reopen"), s.token(), null, 409).get("detail").asText()).contains("CIMR");
        XSSFWorkbook settled = xlsx(get(CONTRIBUTIONS + "?lang=en&contributions=CIMR&period=" + MONTH), s.token(), null, "contributions-cimr.xlsx");
        assertThat(text(due(settled, MONTH, "CIMR"), "Payment")).isEqualTo("Paid");
        assertThat(number(due(settled, MONTH, "CIMR"), "Paid")).isEqualByComparingTo(cimrDue);
        assertThat(number(due(settled, MONTH, "CIMR"), "Remaining")).isEqualByComparingTo("0");
        assertThat(day(due(settled, MONTH, "CIMR"), "Paid on")).isEqualTo(HrLeaveService.today());
        assertThat(text(row(rows(settled.getSheet("Declarations"), "Month"), "Declaration", "CIMR"), "Reference")).isEqualTo("VIR-7");
        // Undone: due again.
        st = json(put(cimrPath + "/status"), s.token(), "{\"status\": \"TO_PREPARE\"}", 200);
        assertThat(st.get("status").asText()).isEqualTo("TO_PREPARE");
        assertThat(st.hasNonNull("paidOn")).isFalse();

        // Paid without an amount: said so, nothing guessed.
        jdbc.update("UPDATE payroll_declaration SET principal = NULL WHERE kind = 'CNSS_BDS' AND organization_id = ?", orgIdOf(s.token()));
        assertThat(text(due(xlsx(get(CONTRIBUTIONS + "?lang=en&period=" + MONTH), s.token(), null, "contributions-x.xlsx"), MONTH, "CNSS"), "Payment"))
                .isEqualTo("Paid, amount not entered");
    }

    private static List<Map<String, Cell>> person(List<Map<String, Cell>> rows, String name) {
        return rows.stream().filter(r -> name.equals(text(r, "Name"))).toList();
    }

    private static BigDecimal sum(List<Map<String, Cell>> rows, String header) {
        return rows.stream().filter(r -> r.get(header) != null).map(r -> number(r, header)).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    @Test
    void theContributionsAskedForInThreeLanguagesAndOnlyWithThePayrollRight() throws Exception {
        Staff s = staff();
        json(post("/employees/" + s.karim() + "/family"), s.token(), "{\"relationship\": \"CHILD\", \"name\": \"Lina\", \"birthDate\": \""
                + MONTH.atDay(1).minusYears(8) + "\"}", 201);
        json(post("/payroll-calcs"), s.token(), "{\"period\": \"" + MONTH + "\"}", 201);
        String month = CONTRIBUTIONS + "?period=" + MONTH;

        XSSFWorkbook fr = xlsx(get(month + "&contributions=AMO,CIMR&family=true&lang=fr"), s.token(), null, "contributions-fr.xlsx");
        List<Map<String, Cell>> detail = rows(fr.getSheet("Détail"), "Nom");
        assertThat(detail.stream().map(r -> text(r, "Cotisation")).filter(java.util.Objects::nonNull).distinct())
                .containsExactlyInAnyOrder("AMO", "AMO, solidarité", "CIMR");
        assertThat(detail.get(0)).doesNotContainKeys("Net imposable", "Plafond mensuel");
        assertThat(number(row(detail, "Nom", "Karim Alaoui"), "Enfants (famille enregistrée à ce jour)")).isEqualByComparingTo("1");
        assertThat(rows(fr.getSheet("Famille"), "Salarié")).hasSize(1);
        assertThat(fr.getSheet("Récapitulatif").getRow(1).getCell(0).getStringCellValue()).contains("AMO, CIMR");
        assertThat(xlsx(get(month + "&contributions=CIMR&lang=ar"), s.token(), null, "contributions-ar.xlsx").getSheet("التفاصيل").isRightToLeft()).isTrue();
        // A month without payroll says so.
        List<Map<String, Cell>> none = rows(xlsx(get(CONTRIBUTIONS + "?lang=en&period=2020-01"), s.token(), null, "contributions-none.xlsx")
                .getSheet("Due and paid"), "Month");
        assertThat(text(none.get(0), "Payroll")).isEqualTo("No payroll");
        assertThat(none.get(0).get("Due")).isNull();

        json(get(month + "&contributions=VAT"), s.token(), null, 400);
        json(get(CONTRIBUTIONS + "?period=soon"), s.token(), null, 400);
        json(get(CONTRIBUTIONS + "?period=1800"), s.token(), null, 400);

        Map<String, String> jobs = new LinkedHashMap<>();
        for (JsonNode j : json(get("/access/job-roles"), s.token(), null, 200)) jobs.put(j.get("code").asText(), j.get("id").asText());
        json(get(month), as(s.token(), jobs.get("HR_OFFICER")), null, 403);
        json(get("/payroll-declarations/cimr/" + MONTH), as(s.token(), jobs.get("HR_OFFICER")), null, 403);
        json(put("/payroll-declarations/cimr/" + MONTH + "/status"), as(s.token(), jobs.get("HR_OFFICER")), "{\"status\": \"TO_PREPARE\"}", 403);
        json(get(month), as(s.token(), jobs.get("SALES_REP")), null, 403);
        xlsx(get(month), as(s.token(), jobs.get("PAYROLL_OFFICER")), null, "contributions-officer.xlsx");
        assertThat(ApiTokenPaths.allows("GET", CONTRIBUTIONS, Set.of("payroll:read", "payroll:write"))).isFalse();

        // Another organization's file has none of these people.
        XSSFWorkbook other = xlsx(get(month + "&family=true&lang=en"), signUpAndLogin(), null, "contributions-other.xlsx");
        assertThat(rows(other.getSheet("Detail"), "Name")).hasSize(1);
        assertThat(rows(other.getSheet("Family"), "Employee")).isEmpty();
    }

    private String as(String admin, String job) throws Exception {
        assertThat(job).isNotNull();
        String user = tokenForNewUser(orgIdOf(admin), UserRole.MANAGER);
        json(put("/access/users/" + userIdOf(user)), admin, "{\"jobRoleId\": \"" + job + "\"}", 200);
        return reissue(user);
    }
}
