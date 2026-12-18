package com.bento.crm.common.pdf;

import com.bento.crm.organization.model.Organization;
import com.bento.crm.partner.model.Partner;
import com.bento.crm.proposal.model.Proposal;
import com.lowagie.text.pdf.PdfReader;
import com.lowagie.text.pdf.parser.PdfTextExtractor;
import org.junit.jupiter.api.Test;

import java.awt.Color;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class DevisPdfRendererTest {

    @Test
    void ibanOfAMoroccanRibCarriesTheIsoCheckDigits() {
        // The example of the SWIFT IBAN registry for Morocco.
        assertThat(DevisPdfRenderer.moroccanIban("011519000001205000534921")).isEqualTo("MA64011519000001205000534921");
        assertThat(DevisPdfRenderer.moroccanIban("0115 1900")).isNull();
        assertThat(DevisPdfRenderer.moroccanIban(null)).isNull();
    }

    @Test
    void devisPrintsTheLinesTotalsAmountInWordsAndIdentity() throws Exception {
        byte[] pdf = DevisPdfRenderer.render(sampleProposal(), sampleClient(), sampleOrg(), sampleBranding());

        String preview = System.getProperty("devis.preview");
        if (preview != null) Files.write(Path.of(preview), pdf);

        PdfReader reader = new PdfReader(pdf);
        assertThat(reader.getNumberOfPages()).isEqualTo(1);
        String text = flat(new PdfTextExtractor(reader).getTextFromPage(1));
        assertThat(text).contains("DEVIS", "DEV-2026-0001", "ÉMETTEUR", "CLIENT", "SARL Atlas Paysage",
                "Pilotage de la société", "Total HT", "TVA 20", "Total TTC", "18 000,00 MAD",
                "Dix-huit mille dirhams toutes taxes comprises", "ICE 001234567000089", "IBAN", "MA64 011 519 0000012050005349 21",
                "BMCEMAMC", "Bon pour accord");
    }

    @Test
    void aDevisWithoutLinesOrBrandingStillPrintsItsAmount() throws Exception {
        Proposal p = sampleProposal();
        p.setLines(null);
        p.setProposalNumber(null);
        p.setOpportunityValue(new BigDecimal("1000"));
        byte[] pdf = DevisPdfRenderer.render(p, null, null, null);
        String text = flat(new PdfTextExtractor(new PdfReader(pdf)).getTextFromPage(1));
        assertThat(text).contains("DEV-", "1 000,00", "1 200,00 MAD", "Document émis par Bento CRM.");
    }

    /** The extracted text with every run of spaces, no-break ones included, as one space. */
    private static String flat(String text) {
        return text.replaceAll("[\\s\\p{Z}]+", " ");
    }

    private static Proposal sampleProposal() {
        Proposal p = new Proposal();
        p.setId(UUID.randomUUID());
        p.setProposalNumber("DEV-2026-0001");
        p.setCreatedAt(Instant.parse("2026-12-13T10:00:00Z"));
        p.setTitle("Plateforme de pilotage : phase 1 et phase 2");
        p.setIntroduction("Mise en place du CRM Bento pour le pilotage de la société, en deux phases livrées "
                + "et facturées selon l'échéancier ci-dessous : 30 % à la commande, 30 % à la phase 1, 40 % à la phase 2.");
        p.setOpportunityValue(new BigDecimal("15000"));
        p.setLines(List.of(
                Map.of("product", "Pilotage de la société", "qty", 1, "unitPrice", 9000,
                        "description", "Honoraires, devis et échéanciers par phase\nEncaissements et relances des impayés, en MAD et en EUR\nCharges, marge réelle et tableau de bord"),
                Map.of("product", "Portail client et automatisations", "qty", 1, "unitPrice", 6000,
                        "description", "Portail de paiement en ligne\nRelances WhatsApp et e-mail automatiques")));
        return p;
    }

    private static Partner sampleClient() {
        Partner c = new Partner();
        c.setName("M. Karim");
        c.setCompanyName("SARL Atlas Paysage");
        c.setCity("Marrakech");
        c.setCountry("Maroc");
        c.setCompany(Map.of("industry", "Société d'architecture paysagère", "ice", "002918000000045", "rc", "119000"));
        return c;
    }

    private static Organization sampleOrg() {
        Organization o = new Organization();
        o.setName("Atlas Demo");
        o.setIndustry("SARL · Logiciels, automatisation & conseil");
        return o;
    }

    private static InvoiceBranding sampleBranding() {
        return new InvoiceBranding("Atlas Demo SARL", "12 Bd Anfa, Étage 3\nCasablanca, Maroc", "05 22 00 00 00",
                "contact@example.ma", null, "001234567000089", "12345678", "Casablanca 123456", "34000000", null,
                "100 000 MAD", "Bank of Africa, Ag. Anfa", "011 519 0000012050005349 21", new Color(26, 108, 240), null,
                null, null);
    }
}
