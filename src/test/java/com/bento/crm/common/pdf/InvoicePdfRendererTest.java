package com.bento.crm.common.pdf;

import com.bento.crm.invoice.dto.InvoiceResponse.VatBreakdownRow;
import com.bento.crm.invoice.model.Invoice;
import com.bento.crm.partner.model.CustomerCard;
import com.bento.crm.partner.model.Partner;
import com.lowagie.text.pdf.PdfReader;
import com.lowagie.text.pdf.parser.PdfTextExtractor;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** What an invoice carries that a devis does not, on the shared layout, for each kind of invoice. */
class InvoicePdfRendererTest {

    private static final InvoiceBranding BRANDING = new InvoiceBranding("Société Exemple SARL", "8, avenue Exemple\nCasablanca",
            "+212 522 00 00 00", "contact@example.ma", "www.example.ma", "001000000000089", "12345678", "Casablanca 123456",
            "34000000", "1234567", "100 000 MAD", "Banque Exemple", "011 780 0000123456789012 34", null, null, null, "Merci pour votre confiance");

    @Test
    void anInvoiceKeepsEveryFieldItMustCarry() throws Exception {
        Invoice i = invoice(Invoice.Kind.INVOICE, "10000", "1700", "11700");
        i.setDeliveryAddress("Entrepôt 4\nTanger");
        String text = text("standard", i, List.of(row("20", "7000", "1400", null), row("10", "3000", "300", null),
                row("0", "0", "0", "Exonération de TVA, mention d'exemple")));
        assertThat(text).contains("FACTURE", "FA-2026-0042", "01/12/2026", "31/12/2026", "Conseil", "Deux jours sur site",
                "Total HT", "10 000,00 MAD", "Total TVA", "1 700,00 MAD", "Total TTC", "11 700,00 MAD",
                "DÉTAIL DE LA TVA", "20 %", "7 000,00", "1 400,00", "10 %", "3 000,00", "300,00", "Exonération de TVA, mention d'exemple",
                "Arrêtée la présente facture", "Onze mille sept cents dirhams", "Conditions de règlement : Paiement par virement",
                "au capital de 100 000 MAD", "www.example.ma", "Merci pour votre confiance", "Page 1 / 1");
        assertThat(text).contains("CNSS 1234567", "TP 34000000", "5, rue Exemple", "Adresse de livraison : Entrepôt 4, Tanger");
    }

    @Test
    void aFinalInvoiceDeductsItsAdvances() throws Exception {
        Invoice i = invoice(Invoice.Kind.INVOICE, "7000", "1400", "8400");
        i.setAdvanceDeductions(List.of(Map.of("number", "FA-2026-0040", "date", "2026-11-02", "base", 3000, "vat", 600)));
        assertThat(text("solde", i, null)).contains("Total HT", "10 000,00 MAD", "FA-2026-0040", "02/11/2026", "-3 000,00 MAD",
                "-600,00 MAD", "Net HT", "7 000,00 MAD", "Net à payer TTC", "8 400,00 MAD").doesNotContain("Total TTC");
    }

    @Test
    void eachKindHasItsTitle() throws Exception {
        assertThat(text("acompte", invoice(Invoice.Kind.ADVANCE, "3000", "600", "3600"), null)).contains("FACTURE D'ACOMPTE");
        assertThat(text("avoir", invoice(Invoice.Kind.CREDIT_NOTE, "1200000", "240000", "1440000"), null)).contains("AVOIR", "1 440 000,00 MAD")
                .doesNotContain("FACTURE D");
        Invoice bill = invoice(Invoice.Kind.ADVANCE, "3000", "600", "3600");
        bill.setType(Invoice.InvoiceType.VENDOR);
        assertThat(text("fournisseur", bill, null)).contains("FACTURE D'ACOMPTE", "FOURNISSEUR").doesNotContain("ÉMETTEUR");
    }

    @Test
    void anInvoiceWithoutLinesPrintsItsTotal() throws Exception {
        Invoice i = invoice(Invoice.Kind.INVOICE, "1000", "200", "1200");
        i.setLines(List.of());
        i.setDueDate(null);
        assertThat(text("sans-lignes", i, null)).contains("Prestation de services / Vente de produits", "1 200,00 MAD")
                .doesNotContain("DÉTAIL DE LA TVA", "null");
    }

    private static Invoice invoice(Invoice.Kind kind, String ht, String tax, String total) {
        return Invoice.builder().type(Invoice.InvoiceType.CUSTOMER).kind(kind).status(Invoice.Status.SENT)
                .invoiceNumber("FA-2026-0042").invoiceDate(LocalDate.of(2026, 12, 1)).dueDate(LocalDate.of(2026, 12, 31))
                .subtotal(new BigDecimal(ht)).tax(new BigDecimal(tax)).total(new BigDecimal(total))
                .lines(List.of(Map.of("item", "Conseil", "description", "Deux jours sur site", "qty", 2, "unitPrice", 3500, "vatRate", 0.2),
                        Map.of("item", "Transport", "description", "Transport", "qty", 1, "unitPrice", 3000, "vatRate", 0.1)))
                .build();
    }

    private static VatBreakdownRow row(String rate, String base, String vat, String mention) {
        return new VatBreakdownRow(null, new BigDecimal(rate), new BigDecimal(base), new BigDecimal(vat), mention);
    }

    private static String text(String name, Invoice invoice, List<VatBreakdownRow> rows) throws Exception {
        Partner client = new Partner();
        client.setName("Client Exemple SARL");
        client.setEmail("compta@example.ma");
        CustomerCard card = CustomerCard.builder().name("Client Exemple SARL").addresses(List.of(Map.of("streetAddress", "5, rue Exemple", "city", "Rabat"))).build();
        byte[] pdf = new PdfDocumentService().generateInvoicePdf(invoice, client, card, null, BRANDING, rows);
        String preview = System.getProperty("pdf.preview");
        if (preview != null) Files.write(Path.of(preview, "variante-" + name + ".pdf"), pdf);
        return new PdfTextExtractor(new PdfReader(pdf)).getTextFromPage(1).replaceAll("[\\s\\p{Z}]+", " ");
    }
}
