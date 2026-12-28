package com.bento.crm.common.pdf;

import com.bento.crm.support.IntegrationTestBase;
import com.lowagie.text.pdf.PdfReader;
import com.lowagie.text.pdf.parser.PdfTextExtractor;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The devis and the invoice name the client from its customer card and print the RIB of the invoice
 * template. Run with -Dpdf.preview=DIR to keep the two documents (made-up data).
 */
class ClientAndBankDetailsPdfTest extends IntegrationTestBase {

    private static final String LINES = """
            "lines": [{"product": "Site internet", "item": "Site internet", "description": "Conception et mise en ligne",
                       "qty": 1, "unitPrice": 9000, "vatRate": 0.2},
                      {"product": "Formation", "item": "Formation", "description": "Une journée sur site",
                       "qty": 2, "unitPrice": 1500, "vatRate": 0.2}]""";

    @Test
    void bothDocumentsPrintTheCustomerCardAndTheRib() throws Exception {
        String token = signUpAndLogin();
        String partner = partner(token);

        // Nothing filled in yet: no empty label, and no pointer to bank details that are not there.
        String devis = id(post("/proposals"), token, """
                {"partnerId": "%s", "title": "Refonte du site internet", "status": "SENT", "withVat": false, %s}""".formatted(partner, LINES));
        String invoice = id(post("/invoices"), token, """
                {"type": "CUSTOMER", "partnerId": "%s", "status": "SENT", "dueDate": "2027-01-31", %s}""".formatted(partner, LINES));
        assertThat(text(pdf("/proposals/", devis, token))).contains("Atlas Paysage", "Règlement par virement ou par chèque")
                .doesNotContain("ICE", "RC ", "RIB");
        assertThat(text(pdf("/invoices/", invoice, token))).contains("Atlas Paysage")
                .doesNotContain("ICE :", "RC :", "RIB :", "livraison");

        id(post("/partners/" + partner + "/customer-card"), token, """
                {"name": "Atlas Paysage Demo SARL", "ice": "002000000000045", "if_field": "40123456", "rc": "119000",
                 "addresses": [{"addressType": "Siège Social / Fiscal", "streetAddress": "12, rue des Jardins",
                                "industrialZone": "", "postalCode": "40000", "city": "Marrakech", "isPrimary": true}]}""");
        send(put("/invoice-template"), token, """
                {"legalName": "Société Exemple SARL", "address": "8, avenue Exemple\\nCasablanca", "phone": "+212 522 00 00 00",
                 "email": "contact@example.ma", "ice": "001000000000089", "ifNumber": "12345678", "rc": "Casablanca 123456",
                 "bankName": "Banque Exemple", "rib": "011 780 0000123456789012 34"}""");

        byte[] devisPdf = pdf("/proposals/", devis, token);
        byte[] invoicePdf = pdf("/invoices/", invoice, token);
        String preview = System.getProperty("pdf.preview");
        if (preview != null) {
            Files.write(Path.of(preview, "devis-exemple.pdf"), devisPdf);
            Files.write(Path.of(preview, "facture-exemple.pdf"), invoicePdf);
        }
        assertThat(text(devisPdf)).contains("Atlas Paysage Demo SARL", "12, rue des Jardins", "40000 Marrakech",
                "À l'attention de Karim Exemple", "ICE 002000000000045", "RC 119000", "coordonnées ci-dessous",
                "RÈGLEMENT PAR VIREMENT", "Banque Exemple", "011 780 0000123456789012 34",
                "Total à payer", "12 000,00 MAD").doesNotContain("TVA");
        assertThat(text(invoicePdf)).contains("Atlas Paysage Demo SARL", "12, rue des Jardins", "40000 Marrakech",
                "ICE : 002000000000045", "RC : 119000", "RIB : 011 780 0000123456789012 34", "2 400,00", "14 400,00 MAD");
    }

    private String partner(String token) throws Exception {
        return id(post("/partners"), token, """
                {"type": "CUSTOMER", "name": "Karim Exemple", "company_name": "Atlas Paysage", "stage": "NEW",
                 "email": "karim@example.ma", "phone": "+212 600 00 00 00"}""");
    }

    private String id(MockHttpServletRequestBuilder request, String token, String body) throws Exception {
        return objectMapper.readTree(send(request, token, body)).get("id").asText();
    }

    private String send(MockHttpServletRequestBuilder request, String token, String body) throws Exception {
        return mockMvc.perform(request.header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().is2xxSuccessful()).andReturn().getResponse().getContentAsString();
    }

    private byte[] pdf(String path, String id, String token) throws Exception {
        return mockMvc.perform(get(path + id + "/pdf").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
    }

    private static String text(byte[] pdf) throws Exception {
        return new PdfTextExtractor(new PdfReader(pdf)).getTextFromPage(1).replaceAll("[\\s\\p{Z}]+", " ");
    }
}
