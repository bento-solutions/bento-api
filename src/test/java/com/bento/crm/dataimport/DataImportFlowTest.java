package com.bento.crm.dataimport;

import com.bento.crm.common.model.UserRole;
import com.bento.crm.support.IntegrationTestBase;
import com.fasterxml.jackson.databind.JsonNode;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * Data import, one test per kind of record: what a file creates (through the same services as the forms), what it
 * leaves out and why, the history, the error file, and removing an import again.
 */
class DataImportFlowTest extends IntegrationTestBase {

    @Autowired
    private JdbcTemplate jdbc;

    private JsonNode json(MockHttpServletRequestBuilder req, String token, String body, int expected) throws Exception {
        req.header("Authorization", "Bearer " + token);
        if (body != null) req.contentType(MediaType.APPLICATION_JSON).content(body);
        MockHttpServletResponse res = mockMvc.perform(req).andReturn().getResponse();
        String r = res.getContentAsString(StandardCharsets.UTF_8);
        assertThat(res.getStatus()).as(r).isEqualTo(expected);
        return r.isEmpty() ? null : objectMapper.readTree(r);
    }

    private MockHttpServletRequestBuilder upload(String path, String entity, String fileName, byte[] content, String mapping, String lang) {
        var req = multipart(path).file(new MockMultipartFile("file", fileName, "application/octet-stream", content)).param("entity", entity);
        if (mapping != null) req.param("mapping", mapping);
        if (lang != null) req.param("lang", lang);
        return req;
    }

    private JsonNode run(String token, String entity, String fileName, String csv, int expected) throws Exception {
        return json(upload("/imports", entity, fileName, csv.getBytes(StandardCharsets.UTF_8), null, null), token, null, expected);
    }

    private JsonNode preview(String token, String entity, String fileName, String csv) throws Exception {
        return json(upload("/imports/preview", entity, fileName, csv.getBytes(StandardCharsets.UTF_8), null, null), token, null, 200);
    }

    private String download(String path, String token) throws Exception {
        MockHttpServletResponse res = mockMvc.perform(get(path).header("Authorization", "Bearer " + token)).andReturn().getResponse();
        assertThat(res.getStatus()).isEqualTo(200);
        // The text files are UTF-16 with a byte order mark and tabs: what Excel opens in columns on every PC.
        byte[] bytes = res.getContentAsByteArray();
        assertThat(res.getContentType()).isEqualTo("text/csv; charset=UTF-16LE");
        assertThat(new byte[] {bytes[0], bytes[1]}).containsExactly(0xFF, 0xFE);
        return new String(bytes, StandardCharsets.UTF_16LE);
    }

    private static void counts(JsonNode job, int total, int created, int duplicates, int errors) {
        assertThat(List.of(job.get("totalRows").asInt(), job.get("created").asInt(), job.get("duplicates").asInt(), job.get("errors").asInt()))
                .as(job.toString()).containsExactly(total, created, duplicates, errors);
    }

    private int count(String sql, Object... args) {
        Integer n = jdbc.queryForObject(sql, Integer.class, args);
        return n == null ? 0 : n;
    }

    /** A new user of the admin's organization with a built-in job role and extra access roles. */
    private String userWithJob(String admin, String jobCode, String... added) throws Exception {
        String user = tokenForNewUser(orgIdOf(admin), UserRole.MANAGER);
        String job = null;
        for (JsonNode j : json(get("/access/job-roles"), admin, null, 200)) {
            if (j.get("code").asText().equals(jobCode)) job = j.get("id").asText();
        }
        String roles = String.join(",", java.util.Arrays.stream(added).map(a -> "\"" + a + "\"").toList());
        json(put("/access/users/" + userIdOf(user)), admin, "{\"jobRoleId\": \"" + job + "\", \"added\": [" + roles + "], \"removed\": []}", 200);
        return reissue(user);
    }

    private static byte[] xlsx(List<List<Object>> rows) throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.createSheet();
            for (int r = 0; r < rows.size(); r++) {
                Row row = sheet.createRow(r);
                for (int c = 0; c < rows.get(r).size(); c++) {
                    Object v = rows.get(r).get(c);
                    if (v instanceof Number n) row.createCell(c).setCellValue(n.doubleValue());
                    else if (v instanceof Boolean b) row.createCell(c).setCellValue(b);
                    else if (v != null) row.createCell(c).setCellValue(v.toString());
                }
            }
            wb.write(out);
            return out.toByteArray();
        }
    }

    // ── Companies ──

    @Test
    void companiesAreCreatedCheckedListedAndRemovedAgain() throws Exception {
        String admin = signUpAndLogin();
        UUID org = orgIdOf(admin);
        json(post("/partners"), admin, "{\"type\": \"CUSTOMER\", \"name\": \"Atlas SARL\"}", 201);
        String me = jdbc.queryForObject("SELECT display_name FROM app_user WHERE id = ?", String.class, userIdOf(admin));

        // French titles and values, semicolons, a quoted cell holding the separator, and a phone number starting with +.
        String csv = "\uFEFFNom;Type;Téléphone;E-mail;Ville;ICE;Identifiant fiscal (IF);Responsable;Notes\r\n"
                + "Hôtel Les Amandiers;Client;+212 5 28 00 41 07;Contact@Amandiers.example;Agadir;001600000000101;40100101;" + me + ";\"Fidèle ; depuis 2024\"\r\n"
                + "Papeterie Al Manar;Fournisseur;05 22 00 19 32;;Casablanca;;;;\r\n"
                + "atlas sarl;Client;;;;;;;\r\n"                    // already in Bento
                + "HÔTEL LES AMANDIERS;client;;;;;;;\r\n"           // same as line 2
                + ";Client;;;Rabat;;;;\r\n"                         // no name
                + "Verrerie Oasis;Sous-traitante;;pas-un-mail;;;;Personne;\r\n" // three problems
                + "\r\n";

        // The check creates nothing and says what would happen.
        JsonNode check = json(upload("/imports/preview", "COMPANIES", "societes.csv", csv.getBytes(StandardCharsets.UTF_8), null, "fr"), admin, null, 200);
        assertThat(check.get("headers")).hasSize(9);
        assertThat(check.get("missing")).isEmpty();
        assertThat(check.get("mapping").get("name").asInt()).isZero();
        assertThat(check.get("mapping").get("taxId").asInt()).isEqualTo(6);
        assertThat(check.get("mapping").has("country")).isFalse();
        assertThat(List.of(check.get("total").asInt(), check.get("ready").asInt(), check.get("duplicates").asInt(), check.get("errors").asInt()))
                .containsExactly(6, 2, 2, 2);
        // Lines left out come first: the errors, then the duplicates.
        assertThat(check.get("rows").get(0).get("status").asText()).isEqualTo("ERROR");
        assertThat(check.get("rows").get(0).get("line").asInt()).isEqualTo(6);
        assertThat(check.get("rows").get(0).get("message").asText()).isEqualTo("Nom est vide");
        assertThat(check.get("rows").get(1).get("message").asText()).contains("Sous-traitante").contains("Client, Fournisseur")
                .contains("pas-un-mail").contains("Personne");
        assertThat(check.get("rows").get(2).get("message").asText()).isEqualTo("Déjà dans Bento");
        assertThat(check.get("rows").get(3).get("message").asText()).isEqualTo("Identique à la ligne 2 du fichier");
        assertThat(count("SELECT count(*) FROM partner WHERE organization_id = ?", org)).isEqualTo(1);
        assertThat(json(get("/imports"), admin, null, 200)).isEmpty();

        JsonNode job = json(upload("/imports", "COMPANIES", "C:\\Users\\me\\societes.csv", csv.getBytes(StandardCharsets.UTF_8), null, "fr"), admin, null, 201);
        counts(job, 6, 2, 2, 2);
        assertThat(job.get("fileName").asText()).isEqualTo("societes.csv");
        assertThat(job.get("ownerName").asText()).isEqualTo(me);
        assertThat(job.get("hasErrorFile").asBoolean()).isTrue();
        assertThat(job.get("status").asText()).isEqualTo("DONE");
        assertThat(job.get("canUndo").asBoolean()).isTrue();
        String id = job.get("id").asText();

        // Created as the form creates them: a customer with its legal details on the customer card, a supplier.
        JsonNode customers = json(get("/partners?type=CUSTOMER&q=Amandiers"), admin, null, 200).get("content");
        assertThat(customers).hasSize(1);
        JsonNode hotel = customers.get(0);
        assertThat(hotel.get("name").asText()).isEqualTo("Hôtel Les Amandiers");
        assertThat(hotel.get("email").asText()).isEqualTo("contact@amandiers.example");
        assertThat(hotel.get("phone").asText()).isEqualTo("+212 5 28 00 41 07");
        assertThat(hotel.get("city").asText()).isEqualTo("Agadir");
        assertThat(hotel.get("notes").asText()).isEqualTo("Fidèle ; depuis 2024");
        assertThat(hotel.get("assigned_to_user_id").asText()).isEqualTo(userIdOf(admin).toString());
        JsonNode card = json(get("/partners/" + hotel.get("id").asText() + "/customer-card"), admin, null, 200);
        assertThat(card.get("ice").asText()).isEqualTo("001600000000101");
        assertThat(card.get("if_field").asText()).isEqualTo("40100101");
        assertThat(json(get("/partners?type=VENDOR"), admin, null, 200).get("content")).hasSize(1);

        // The error file: the lines left out as they were, and why. A value a spreadsheet would run is guarded.
        String errors = download("/imports/" + id + "/errors", admin);
        String[] lines = errors.split("\r\n");
        assertThat(lines).hasSize(3);
        assertThat(lines[0]).startsWith("\uFEFF\"Nom\"\t\"Type\"").endsWith("\t\"Erreur\"");
        assertThat(lines[1]).contains("\"Rabat\"").endsWith("\t\"Nom est vide\"");
        assertThat(lines[2]).startsWith("\"Verrerie Oasis\"\t\"Sous-traitante\"");

        // Corrected and imported again, the error column being ignored.
        String fixed = lines[0] + "\r\n" + lines[1].replaceFirst("^\"\"", "\"Clinique Les Tilleuls\"") + "\r\n";
        counts(run(admin, "COMPANIES", "societes-errors.csv", fixed, 201), 1, 1, 0, 0);

        // History: everyone's, or mine.
        String manager = tokenForNewUser(org, UserRole.MANAGER);
        assertThat(json(get("/imports"), manager, null, 200)).hasSize(2);
        assertThat(json(get("/imports?mine=true"), manager, null, 200)).isEmpty();
        assertThat(json(get("/imports?mine=true"), admin, null, 200)).hasSize(2);
        // A manager imports, and cannot delete partners: no undo for them.
        assertThat(json(get("/imports"), manager, null, 200).get(0).get("canUndo").asBoolean()).isFalse();
        json(post("/imports/" + id + "/undo"), manager, null, 403);

        // Something now uses the hotel: the undo removes the supplier and keeps the hotel.
        String task = json(post("/tasks"), admin, "{\"title\": \"Call\", \"status\": \"TODO\", \"assignedByUserId\": \"" + userIdOf(admin)
                + "\", \"relatedEntityType\": \"PARTNER\", \"relatedEntityId\": \"" + hotel.get("id").asText() + "\"}", 201).get("id").asText();
        JsonNode undone = json(post("/imports/" + id + "/undo"), admin, null, 200);
        assertThat(List.of(undone.get("removed").asInt(), undone.get("kept").asInt())).containsExactly(1, 1);
        assertThat(undone.get("status").asText()).isEqualTo("DONE");
        assertThat(json(get("/partners?type=VENDOR"), admin, null, 200).get("content")).isEmpty();
        assertThat(json(get("/partners?type=CUSTOMER&q=Amandiers"), admin, null, 200).get("content")).hasSize(1);

        // Once nothing uses it any more, the rest goes, and the import is closed.
        json(delete("/tasks/" + task), admin, null, 204);
        undone = json(post("/imports/" + id + "/undo"), admin, null, 200);
        assertThat(List.of(undone.get("removed").asInt(), undone.get("kept").asInt())).containsExactly(2, 0);
        assertThat(undone.get("status").asText()).isEqualTo("UNDONE");
        assertThat(undone.get("canUndo").asBoolean()).isFalse();
        assertThat(json(get("/partners?type=CUSTOMER&q=Amandiers"), admin, null, 200).get("content")).isEmpty();
        // Soft-deleted, as a partner deleted by hand: it can be restored.
        assertThat(json(get("/partners/deleted"), admin, null, 200).get("content")).hasSize(2);
        json(post("/imports/" + id + "/undo"), admin, null, 400);
        // The partner that was there before the import is untouched.
        assertThat(json(get("/partners?q=Atlas"), admin, null, 200).get("content")).hasSize(1);
    }

    // ── Contacts ──

    @Test
    void contactsJoinTheCompanyNamedOnTheirLine() throws Exception {
        String admin = signUpAndLogin();
        String atlas = json(post("/partners"), admin, "{\"type\": \"CUSTOMER\", \"name\": \"Atlas SARL\"}", 201).get("id").asText();
        json(post("/partners"), admin, "{\"type\": \"CUSTOMER\", \"name\": \"Twin\"}", 201);
        json(post("/partners"), admin, "{\"type\": \"VENDOR\", \"name\": \"Twin\"}", 201);
        json(post("/partners/" + atlas + "/contacts"), admin, "{\"name\": \"Sara Idrissi\", \"email\": \"sara@atlas.test\"}", 201);

        String csv = """
                Name,Company,Job title,E-mail,Mobile
                Karim Lahlou,atlas sarl,Buyer,Karim@Atlas.test,06 61 00 00 01
                Sara IDRISSI,Atlas SARL,,,
                Someone Else,Atlas SARL,,sara@atlas.test,
                Nadia Berrada,Nowhere Ltd,,,
                Omar Chraibi,Twin,,,
                ,Atlas SARL,,,
                Karim Lahlou,Atlas SARL,,,
                """;
        JsonNode job = run(admin, "CONTACTS", "people.csv", csv, 201);
        counts(job, 7, 1, 3, 3);

        JsonNode contacts = json(get("/partners/" + atlas + "/contacts"), admin, null, 200);
        assertThat(contacts).hasSize(2);
        JsonNode karim = contacts.get(1);
        assertThat(karim.get("name").asText()).isEqualTo("Karim Lahlou");
        assertThat(karim.get("job_title").asText()).isEqualTo("Buyer");
        assertThat(karim.get("email").asText()).isEqualTo("karim@atlas.test");
        assertThat(karim.get("mobile").asText()).isEqualTo("06 61 00 00 01");

        String errors = download("/imports/" + job.get("id").asText() + "/errors", admin);
        assertThat(errors).contains("no company is called \"\"Nowhere Ltd\"\"").contains("several companies are called \"\"Twin\"\"")
                .contains("Name is empty");

        JsonNode undone = json(post("/imports/" + job.get("id").asText() + "/undo"), admin, null, 200);
        assertThat(undone.get("status").asText()).isEqualTo("UNDONE");
        assertThat(json(get("/partners/" + atlas + "/contacts"), admin, null, 200)).hasSize(1);
    }

    @Test
    void aCompanyWithContactsStaysWhenItsImportIsUndone() throws Exception {
        String admin = signUpAndLogin();
        String companies = run(admin, "COMPANIES", "companies.csv", "Name\nAtlas SARL\nRif Trading\n", 201).get("id").asText();
        String people = run(admin, "CONTACTS", "people.csv", "Name,Company\nKarim Lahlou,Atlas SARL\n", 201).get("id").asText();

        // Removing Atlas would take its contact to the trash with it: it stays, and the import can be undone again later.
        JsonNode undone = json(post("/imports/" + companies + "/undo"), admin, null, 200);
        assertThat(List.of(undone.get("removed").asInt(), undone.get("kept").asInt())).containsExactly(1, 1);
        assertThat(undone.get("status").asText()).isEqualTo("DONE");
        assertThat(undone.get("canUndo").asBoolean()).isTrue();

        assertThat(json(post("/imports/" + people + "/undo"), admin, null, 200).get("status").asText()).isEqualTo("UNDONE");
        undone = json(post("/imports/" + companies + "/undo"), admin, null, 200);
        assertThat(List.of(undone.get("removed").asInt(), undone.get("kept").asInt())).containsExactly(2, 0);
        assertThat(undone.get("status").asText()).isEqualTo("UNDONE");
        assertThat(count("SELECT count(*) FROM partner WHERE organization_id = ? AND deleted_at IS NULL", orgIdOf(admin))).isZero();
    }

    @Test
    void anErrorFileKeptFromBeforeIsWrittenForExcelOnItsWayOut() throws Exception {
        String admin = signUpAndLogin();
        JsonNode job = run(admin, "COMPANIES", "tiers.csv", "Name;Phone\n;0600\n", 201);
        counts(job, 1, 0, 0, 1);
        // As the first release stored it: UTF-8, semicolons, the guard in front of a value a spreadsheet would run.
        byte[] old = "\uFEFF\"Name\";\"Phone\";\"Error\"\r\n\"\";\"'+212 600; poste 4\";\"Name is empty\"\r\n".getBytes(StandardCharsets.UTF_8);
        jdbc.update("UPDATE data_import SET error_file = ? WHERE id = ?", old, UUID.fromString(job.get("id").asText()));

        String errors = download("/imports/" + job.get("id").asText() + "/errors", admin);
        assertThat(errors).isEqualTo("\uFEFF\"Name\"\t\"Phone\"\t\"Error\"\r\n\"\"\t\"'+212 600; poste 4\"\t\"Name is empty\"\r\n");
    }

    @Test
    void aFileSavedWithASeparatorLineIsRead() throws Exception {
        String admin = signUpAndLogin();
        counts(run(admin, "COMPANIES", "a.csv", "sep=;\r\nName;City\r\nAtlas, SARL;Fès\r\n", 201), 1, 1, 0, 0);
        counts(run(admin, "COMPANIES", "b.csv", "sep=,\nName,City\nRif; Trading,Tanger\n", 201), 1, 1, 0, 0);
        assertThat(jdbc.queryForList("SELECT name FROM partner WHERE organization_id = ?", String.class, orgIdOf(admin)))
                .containsExactlyInAnyOrder("Atlas, SARL", "Rif; Trading");
        // The line with the mistake keeps the number it has in the file, the separator line being line 1.
        JsonNode check = json(upload("/imports/preview", "COMPANIES", "c.csv", "sep=;\nName;City\n;Rabat\n".getBytes(StandardCharsets.UTF_8), null, null), admin, null, 200);
        assertThat(check.get("rows").get(0).get("line").asInt()).isEqualTo(3);
    }

    // ── Products ──

    @Test
    void productsComeFromAnExcelFile() throws Exception {
        String admin = signUpAndLogin();
        json(post("/products"), admin, "{\"sku\": \"OLD-1\", \"name\": \"Old\", \"unitPrice\": 10}", 201);

        List<List<Object>> rows = new ArrayList<>();
        rows.add(List.of("Référence", "Désignation", "Prix unitaire HT", "Prix de revient", "Catégorie", "Suivi en stock"));
        rows.add(List.of("ETU-001", "Étude de faisabilité", 12000, "", "Études", "non"));
        rows.add(List.of("CAR-60", "Carrelage 60x60", "1 185,50", "120.25", "Matériaux", "Oui"));
        rows.add(List.of(4521, "Numeric reference", 99.9, "", "", true));
        rows.add(List.of("old-1", "Again", 5, "", "", ""));
        rows.add(List.of("BAD-1", "No price", "", "", "", ""));
        rows.add(List.of("BAD-2", "Odd price", "douze", "-3", "", "peut-être"));
        JsonNode job = json(upload("/imports", "PRODUCTS", "catalogue.xlsx", xlsx(rows), null, "fr"), admin, null, 201);
        counts(job, 6, 3, 1, 2);

        JsonNode products = json(get("/products?size=50"), admin, null, 200).get("content");
        assertThat(products).hasSize(4);
        JsonNode tiles = null, numeric = null, study = null;
        for (JsonNode p : products) {
            if (p.get("sku").asText().equals("CAR-60")) tiles = p;
            if (p.get("sku").asText().equals("4521")) numeric = p;
            if (p.get("sku").asText().equals("ETU-001")) study = p;
        }
        assertThat(tiles.get("unitPrice").decimalValue()).isEqualByComparingTo("1185.50");
        assertThat(tiles.get("costPrice").decimalValue()).isEqualByComparingTo("120.25");
        assertThat(tiles.get("trackStock").asBoolean()).isTrue();
        assertThat(study.get("trackStock").asBoolean()).isFalse();
        assertThat(study.get("unitPrice").decimalValue()).isEqualByComparingTo("12000");
        assertThat(numeric.get("unitPrice").decimalValue()).isEqualByComparingTo("99.9");
        assertThat(numeric.get("trackStock").asBoolean()).isTrue();

        String errors = download("/imports/" + job.get("id").asText() + "/errors", admin);
        assertThat(errors).contains("Prix unitaire HT est vide").contains("« douze » n'est pas un nombre")
                .contains("Prix de revient ne peut pas être négatif").contains("écrivez oui ou non");

        JsonNode undone = json(post("/imports/" + job.get("id").asText() + "/undo"), admin, null, 200);
        assertThat(undone.get("removed").asInt()).isEqualTo(3);
        assertThat(json(get("/products?size=50"), admin, null, 200).get("content")).hasSize(1);
    }

    // ── Tasks ──

    @Test
    void tasksTakeTheirStatusPersonAndCompanyFromTheFile() throws Exception {
        String admin = signUpAndLogin();
        UUID org = orgIdOf(admin);
        String atlas = json(post("/partners"), admin, "{\"type\": \"CUSTOMER\", \"name\": \"Atlas SARL\"}", 201).get("id").asText();
        String colleague = tokenForNewUser(org, UserRole.SALESPERSON);
        String colleagueEmail = jdbc.queryForObject("SELECT email FROM app_user WHERE id = ?", String.class, userIdOf(colleague));

        String csv = "Titre\tDescription\tStatut\tPriorité\tÉchéance\tResponsable\tSociété\n"
                + "Rappeler pour le devis\tAprès la visite\tEn cours\tUrgente\t15/01/2027\t" + colleagueEmail + "\tAtlas SARL\n"
                + "Sans rien d'autre\t\t\t\t\t\t\n"
                + "Date ISO\t\tterminée\tbasse\t2027-02-28\t\t\n"
                + "Mauvaise date\t\t\t\t31/02/2027\t\t\n"
                + "Mauvais statut\t\tpeut-être\t\t\t\t\n"
                + "rappeler pour le devis\t\t\t\t15-01-2027\t\tAtlas SARL\n";
        JsonNode job = json(upload("/imports", "TASKS", "taches.tsv", csv.getBytes(StandardCharsets.UTF_8), null, "fr"), admin, null, 201);
        counts(job, 6, 3, 1, 2);

        JsonNode tasks = json(get("/tasks?size=50&sort=title"), admin, null, 200).get("content");
        assertThat(tasks).hasSize(3);
        JsonNode call = null, plain = null, iso = null;
        for (JsonNode t : tasks) {
            if (t.get("title").asText().startsWith("Rappeler")) call = t;
            if (t.get("title").asText().startsWith("Sans")) plain = t;
            if (t.get("title").asText().startsWith("Date")) iso = t;
        }
        assertThat(call.get("status").asText()).isEqualTo("IN_PROGRESS");
        assertThat(call.get("priority").asText()).isEqualTo("URGENT");
        assertThat(call.get("dueDate").asText()).isEqualTo("2027-01-15");
        assertThat(call.get("assignedToUserId").asText()).isEqualTo(userIdOf(colleague).toString());
        assertThat(call.get("assignedByUserId").asText()).isEqualTo(userIdOf(admin).toString());
        assertThat(call.get("relatedEntityType").asText()).isEqualTo("PARTNER");
        assertThat(call.get("relatedEntityId").asText()).isEqualTo(atlas);
        assertThat(plain.get("status").asText()).isEqualTo("TODO");
        assertThat(iso.get("status").asText()).isEqualTo("DONE");
        assertThat(iso.get("priority").asText()).isEqualTo("LOW");
        assertThat(iso.get("dueDate").asText()).isEqualTo("2027-02-28");
        // The person the task went to hears about it, as for a task assigned by hand.
        assertThat(count("SELECT count(*) FROM notification WHERE organization_id = ? AND recipient_user_id = ?", org, userIdOf(colleague))).isEqualTo(1);

        String errors = download("/imports/" + job.get("id").asText() + "/errors", admin);
        assertThat(errors).contains("« 31/02/2027 » n'est pas une date").contains("« peut-être » ne fait pas partie de À faire, En cours, Terminée, Bloquée");

        // The same file again: everything that went in is now a duplicate.
        counts(json(upload("/imports", "TASKS", "taches.tsv", csv.getBytes(StandardCharsets.UTF_8), null, "fr"), admin, null, 201), 6, 0, 4, 2);

        json(post("/imports/" + job.get("id").asText() + "/undo"), admin, null, 200);
        assertThat(json(get("/tasks?size=50"), admin, null, 200).get("content")).isEmpty();
        assertThat(json(get("/tasks/deleted"), admin, null, 200).get("content")).hasSize(3);
    }

    // ── Events ──

    @Test
    void eventsAreTimedOrAllDay() throws Exception {
        fakeGoogle.reset();
        String admin = signUpAndLogin();
        String atlas = json(post("/partners"), admin, "{\"type\": \"CUSTOMER\", \"name\": \"Atlas SARL\"}", 201).get("id").asText();

        List<List<Object>> rows = new ArrayList<>();
        rows.add(List.of("Title", "Start date", "Start time", "End date", "End time", "Location", "Company"));
        rows.add(List.of("Site meeting", "15/01/2027", "10:00", "15/01/2027", "11:30", "Agadir", "Atlas SARL"));
        rows.add(List.of("Trade fair", "20/01/2027", "", "22/01/2027", "", "Casablanca", ""));
        rows.add(List.of("Quick call", "2027-01-18", "14h30", "", "", "", ""));
        rows.add(List.of("One day", "19.01.2027", "", "", "", "", ""));
        rows.add(List.of("Backwards", "20/01/2027", "10:00", "20/01/2027", "09:00", "", ""));
        rows.add(List.of("Half", "20/01/2027", "", "", "12:00", "", ""));
        rows.add(List.of("No day", "", "10:00", "", "", "", ""));
        rows.add(List.of("site meeting", "15/01/2027", "10:00", "", "", "", ""));
        byte[] file = xlsx(rows);
        JsonNode check = json(upload("/imports/preview", "EVENTS", "agenda.xlsx", file, null, null), admin, null, 200);
        assertThat(List.of(check.get("ready").asInt(), check.get("duplicates").asInt(), check.get("errors").asInt())).containsExactly(4, 1, 3);
        JsonNode job = json(upload("/imports", "EVENTS", "agenda.xlsx", file, null, null), admin, null, 201);
        counts(job, 8, 4, 1, 3);

        JsonNode events = json(get("/calendar/events?from=2027-01-01&to=2027-01-31"), admin, null, 200);
        assertThat(events).hasSize(4);
        JsonNode meeting = events.get(0);
        assertThat(meeting.get("title").asText()).isEqualTo("Site meeting");
        assertThat(meeting.get("allDay").asBoolean()).isFalse();
        // 10:00 in Casablanca (UTC+1).
        assertThat(meeting.get("start").asText()).isEqualTo("2027-01-15T09:00:00Z");
        assertThat(meeting.get("end").asText()).isEqualTo("2027-01-15T10:30:00Z");
        assertThat(meeting.get("location").asText()).isEqualTo("Agadir");
        assertThat(meeting.get("relatedEntityId").asText()).isEqualTo(atlas);
        assertThat(meeting.get("relatedName").asText()).isEqualTo("Atlas SARL");
        assertThat(meeting.get("guests")).isEmpty();
        JsonNode call = events.get(1);
        assertThat(call.get("start").asText()).isEqualTo("2027-01-18T13:30:00Z");
        assertThat(call.get("end").asText()).isEqualTo("2027-01-18T14:30:00Z");
        JsonNode day = events.get(2);
        assertThat(day.get("allDay").asBoolean()).isTrue();
        assertThat(day.get("startDate").asText()).isEqualTo("2027-01-19");
        assertThat(day.get("endDate").asText()).isEqualTo("2027-01-19");
        JsonNode fair = events.get(3);
        assertThat(fair.get("startDate").asText()).isEqualTo("2027-01-20");
        assertThat(fair.get("endDate").asText()).isEqualTo("2027-01-22");

        String errors = download("/imports/" + job.get("id").asText() + "/errors", admin);
        assertThat(errors).contains("The event ends before it starts").contains("An end time needs a start time").contains("Start date is empty");

        JsonNode undone = json(post("/imports/" + job.get("id").asText() + "/undo"), admin, null, 200);
        assertThat(undone.get("status").asText()).isEqualTo("UNDONE");
        assertThat(json(get("/calendar/events?from=2027-01-01&to=2027-01-31"), admin, null, 200)).isEmpty();
    }

    // ── Columns, samples, files, permissions ──

    @Test
    void theColumnsOfAFileCanBeChosenByHand() throws Exception {
        String admin = signUpAndLogin();
        String csv = "Raison sociale du tiers;Catégorie interne;Tel\nAtlas SARL;A;0522000000\nBeta;B;\n";

        // No title of this file names the company: nothing is checked until a column is chosen.
        String odd = "Tiers;Autre\nAtlas SARL;x\n";
        JsonNode check = preview(admin, "COMPANIES", "tiers.csv", odd);
        assertThat(check.get("missing")).hasSize(1);
        assertThat(check.get("missing").get(0).asText()).isEqualTo("name");
        assertThat(check.get("rows")).isEmpty();
        assertThat(check.get("firstRow").get(0).asText()).isEqualTo("Atlas SARL");
        json(upload("/imports", "COMPANIES", "tiers.csv", odd.getBytes(StandardCharsets.UTF_8), null, "fr"), admin, null, 400);

        check = json(upload("/imports/preview", "COMPANIES", "tiers.csv", csv.getBytes(StandardCharsets.UTF_8), "{\"name\": 0, \"phone\": 2}", null), admin, null, 200);
        assertThat(check.get("ready").asInt()).isEqualTo(2);
        assertThat(check.get("rows").get(0).get("values").get("phone").asText()).isEqualTo("0522000000");
        assertThat(check.get("rows").get(0).get("values").has("type")).isFalse();
        json(upload("/imports/preview", "COMPANIES", "tiers.csv", csv.getBytes(StandardCharsets.UTF_8), "{\"name\": 7}", null), admin, null, 400);

        JsonNode job = json(upload("/imports", "COMPANIES", "tiers.csv", csv.getBytes(StandardCharsets.UTF_8), "{\"name\": 0, \"phone\": 2}", null), admin, null, 201);
        counts(job, 2, 2, 0, 0);
        assertThat(job.get("hasErrorFile").asBoolean()).isFalse();
        json(get("/imports/" + job.get("id").asText() + "/errors"), admin, null, 404);
        // With no type column, a company is a customer.
        assertThat(json(get("/partners?type=CUSTOMER"), admin, null, 200).get("content")).hasSize(2);

        // Files that cannot be imported say why.
        json(upload("/imports/preview", "COMPANIES", "tiers.pdf", new byte[] {1, 2}, null, null), admin, null, 400);
        json(upload("/imports/preview", "COMPANIES", "tiers.csv", "Nom\n".getBytes(StandardCharsets.UTF_8), null, null), admin, null, 400);
        json(upload("/imports/preview", "COMPANIES", "tiers.xlsx", "not a workbook".getBytes(StandardCharsets.UTF_8), null, null), admin, null, 400);
        json(upload("/imports/preview", "INVOICES", "tiers.csv", csv.getBytes(StandardCharsets.UTF_8), null, null), admin, null, 400);
        // A file saved by Excel in the Windows encoding.
        byte[] windows = "Nom;Ville\nSociété Générale d'Études;Fès\n".getBytes(java.nio.charset.Charset.forName("windows-1252"));
        check = json(upload("/imports/preview", "COMPANIES", "win.csv", windows, null, null), admin, null, 200);
        assertThat(check.get("rows").get(0).get("values").get("name").asText()).isEqualTo("Société Générale d'Études");
        assertThat(check.get("rows").get(0).get("values").get("city").asText()).isEqualTo("Fès");
    }

    @Test
    void sampleFilesCarryEveryColumnAndImportAsTheyAre() throws Exception {
        String admin = signUpAndLogin();
        JsonNode entities = json(get("/imports/entities?lang=fr"), admin, null, 200);
        List<String> names = new ArrayList<>();
        entities.forEach(e -> names.add(e.get("entity").asText()));
        assertThat(names).containsExactly("COMPANIES", "CONTACTS", "PRODUCTS", "TASKS", "EVENTS");
        JsonNode companies = entities.get(0);
        assertThat(companies.get("allowed").asBoolean()).isTrue();
        assertThat(companies.get("columns").get(0).get("label").asText()).isEqualTo("Nom");
        assertThat(companies.get("columns").get(0).get("required").asBoolean()).isTrue();
        assertThat(companies.get("columns").get(1).get("kind").asText()).isEqualTo("CHOICE");
        assertThat(companies.get("columns").get(1).get("choices").get(1).asText()).isEqualTo("Fournisseur");

        for (String lang : List.of("en", "fr", "ar")) {
            for (JsonNode e : json(get("/imports/entities?lang=" + lang), admin, null, 200)) {
                String entity = e.get("entity").asText();
                String csv = download("/imports/entities/" + entity + "/sample?format=csv&lang=" + lang, admin);
                String[] lines = csv.split("\r\n");
                assertThat(lines[0].split("\t")).as(entity + " " + lang).hasSize(e.get("columns").size());
                assertThat(lines[0]).contains("\"" + e.get("columns").get(0).get("label").asText() + "\"");

                MockHttpServletResponse res = mockMvc.perform(get("/imports/entities/" + entity + "/sample?format=xlsx&lang=" + lang)
                        .header("Authorization", "Bearer " + admin)).andReturn().getResponse();
                assertThat(res.getHeader("Content-Disposition")).contains(".xlsx");
                try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(res.getContentAsByteArray()))) {
                    assertThat(wb.getSheetAt(0).getRow(0).getLastCellNum()).as(entity).isEqualTo((short) e.get("columns").size());
                    assertThat(wb.getSheetAt(0).getLastRowNum()).isEqualTo(lines.length - 1);
                }
            }
        }

        // The French samples go in as they are, companies first since the contacts name them.
        for (String entity : List.of("COMPANIES", "CONTACTS", "PRODUCTS", "TASKS", "EVENTS")) {
            byte[] csv = mockMvc.perform(get("/imports/entities/" + entity + "/sample?format=csv&lang=fr")
                    .header("Authorization", "Bearer " + admin)).andReturn().getResponse().getContentAsByteArray();
            JsonNode job = json(upload("/imports", entity, entity + ".csv", csv, null, "fr"), admin, null, 201);
            assertThat(job.get("errors").asInt()).as(entity + " " + job).isZero();
            assertThat(job.get("created").asInt()).as(entity).isEqualTo(job.get("totalRows").asInt());
        }
        byte[] arabic = mockMvc.perform(get("/imports/entities/TASKS/sample?format=xlsx&lang=ar")
                .header("Authorization", "Bearer " + admin)).andReturn().getResponse().getContentAsByteArray();
        // The Arabic sample of the same tasks: read, and recognised as the ones just imported.
        JsonNode job = json(upload("/imports", "TASKS", "tasks-ar.xlsx", arabic, null, "ar"), admin, null, 201);
        counts(job, 2, 0, 2, 0);
    }

    @Test
    void importingNeedsTheImportPermissionAndTheOneOfEachRecord() throws Exception {
        String admin = signUpAndLogin();
        UUID org = orgIdOf(admin);
        String csv = "Name\nAtlas SARL\n";
        String tasks = "Title\nCall back\n";

        // A salesperson creates partners by hand, and has no import permission.
        String sales = tokenForNewUser(org, UserRole.SALESPERSON);
        json(get("/imports"), sales, null, 403);
        json(get("/imports/entities"), sales, null, 403);
        json(upload("/imports", "COMPANIES", "a.csv", csv.getBytes(StandardCharsets.UTF_8), null, null), sales, null, 403);
        json(upload("/imports/preview", "COMPANIES", "a.csv", csv.getBytes(StandardCharsets.UTF_8), null, null), sales, null, 403);

        // The import permission alone creates nothing: each kind of record keeps its own.
        String employee = userWithJob(admin, "EMPLOYEE", "DATA_IMPORT");
        for (JsonNode e : json(get("/imports/entities"), employee, null, 200)) assertThat(e.get("allowed").asBoolean()).as(e.toString()).isFalse();
        json(upload("/imports", "COMPANIES", "a.csv", csv.getBytes(StandardCharsets.UTF_8), null, null), employee, null, 403);
        json(upload("/imports/preview", "TASKS", "t.csv", tasks.getBytes(StandardCharsets.UTF_8), null, null), employee, null, 403);
        assertThat(count("SELECT count(*) FROM partner WHERE organization_id = ?", org)).isZero();
        assertThat(count("SELECT count(*) FROM data_import WHERE organization_id = ?", org)).isZero();

        // With collaboration (tasks, calendar) added: tasks and events, still no companies.
        String clerk = userWithJob(admin, "EMPLOYEE", "DATA_IMPORT", "COLLABORATION");
        List<String> allowed = new ArrayList<>();
        for (JsonNode e : json(get("/imports/entities"), clerk, null, 200)) if (e.get("allowed").asBoolean()) allowed.add(e.get("entity").asText());
        assertThat(allowed).containsExactly("TASKS", "EVENTS");
        JsonNode job = run(clerk, "TASKS", "t.csv", tasks, 201);
        counts(job, 1, 1, 0, 0);
        // Collaboration creates tasks and does not delete them.
        assertThat(job.get("canUndo").asBoolean()).isFalse();
        json(post("/imports/" + job.get("id").asText() + "/undo"), clerk, null, 403);
        json(upload("/imports", "COMPANIES", "a.csv", csv.getBytes(StandardCharsets.UTF_8), null, null), clerk, null, 403);

        // Another organization sees none of it.
        String other = signUpAndLogin();
        assertThat(json(get("/imports"), other, null, 200)).isEmpty();
        json(get("/imports/" + job.get("id").asText() + "/errors"), other, null, 404);
        json(post("/imports/" + job.get("id").asText() + "/undo"), other, null, 404);
        assertThat(count("SELECT count(*) FROM task WHERE organization_id = ? AND deleted_at IS NULL", org)).isEqualTo(1);

        // Without a signed-in user, nothing.
        mockMvc.perform(get("/imports")).andExpect(r -> assertThat(r.getResponse().getStatus()).isEqualTo(401));
        assertThat(LocalDate.now()).isNotNull();
    }
}
