package com.bento.crm.common.pdf;

import com.bento.crm.organization.model.Organization;
import com.bento.crm.partner.model.CustomerCard;
import com.bento.crm.partner.model.Partner;
import com.bento.crm.proposal.model.Proposal;
import com.lowagie.text.Chunk;
import com.lowagie.text.Document;
import com.lowagie.text.Element;
import com.lowagie.text.Font;
import com.lowagie.text.Paragraph;
import com.lowagie.text.pdf.PdfPCell;
import com.lowagie.text.pdf.PdfPTable;

import java.awt.Color;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * The devis (quote) PDF, on the shared {@link CommercialPdf} layout: DEVIS with its number, date
 * and validity; the subject with its introduction; the lines; the amount in words beside the totals
 * and the accent Total TTC (a single Total à payer when the devis is without VAT); the bank details
 * beside the signature boxes.
 */
final class DevisPdfRenderer extends CommercialPdf {

    static final int VALIDITY_DAYS = 30;

    private final Proposal proposal;

    private DevisPdfRenderer(Proposal proposal, Partner client, CustomerCard card, Organization org, InvoiceBranding branding) {
        super(client, card, org, branding);
        this.proposal = proposal;
    }

    static byte[] render(Proposal proposal, Partner client, CustomerCard card, Organization org,
                         InvoiceBranding branding) throws Exception {
        return new DevisPdfRenderer(proposal, client, card, org, branding).render();
    }

    @Override
    void body(Document document) throws Exception {
        List<Line> lines = lines();
        String industry = client != null && client.getCompany() != null ? str(client.getCompany().get("industry")) : null;
        document.add(parties("ÉMETTEUR", "CLIENT", ClientIdentity.of(client, card), industry, List.of()));
        document.add(subject());
        document.add(items(lines, lines.stream().anyMatch(l -> l.qty().compareTo(BigDecimal.ONE) != 0), false));
        document.add(totals(lines));
        document.add(bankAndSignatures());
    }

    @Override
    String title() {
        return "DEVIS";
    }

    @Override
    List<String[]> meta() {
        LocalDate date = issueDate();
        List<String[]> rows = new ArrayList<>();
        rows.add(new String[]{"N°", number()});
        rows.add(new String[]{"Date", date.format(DATE_FR)});
        rows.add(new String[]{"Validité", date.plusDays(VALIDITY_DAYS).format(DATE_FR)});
        if (proposal.getExpectedClosingDate() != null) {
            rows.add(new String[]{"Démarrage prévu", proposal.getExpectedClosingDate().format(DATE_FR)});
        }
        return rows;
    }

    @Override
    String documentName() {
        return "Devis " + number();
    }

    @Override
    int maxFooterLines() {
        return 4;
    }

    @Override
    boolean numbersSinglePage() {
        return false;
    }

    private PdfPTable subject() {
        PdfPTable t = table(new float[]{1});
        t.setSpacingAfter(12);
        PdfPCell cell = plain();
        cell.setCellEvent(new AccentBar(accent));
        cell.setPaddingLeft(16);
        cell.setPaddingTop(1);
        cell.setPaddingBottom(4);
        String title = notBlank(proposal.getTitle()) ? proposal.getTitle() : "Proposition commerciale";
        cell.addElement(para(title, font(true, 11.5f, INK), 15, 0));
        if (notBlank(proposal.getIntroduction())) {
            for (String l : splitLines(proposal.getIntroduction())) {
                cell.addElement(para(l, font(false, 9.5f, TEXT), 14, 4));
            }
        }
        t.addCell(cell);
        return t;
    }

    /**
     * With VAT: HT, the VAT per rate and Total TTC. Without VAT the lines' rates are ignored and the
     * amount before tax is the total to pay, on its own.
     */
    private PdfPTable totals(List<Line> lines) {
        boolean withVat = proposal.isWithVat();
        Map<BigDecimal, BigDecimal> baseByRate = new TreeMap<>();
        BigDecimal ht = BigDecimal.ZERO;
        for (Line l : lines) {
            ht = ht.add(l.total());
            if (withVat) baseByRate.merge(l.vatRate(), l.total(), BigDecimal::add);
        }
        BigDecimal vat = BigDecimal.ZERO;
        for (Map.Entry<BigDecimal, BigDecimal> e : baseByRate.entrySet()) {
            vat = vat.add(e.getValue().multiply(e.getKey()).setScale(2, RoundingMode.HALF_UP));
        }
        BigDecimal toPay = ht.add(vat);

        PdfPTable t = table(new float[]{50, 6, 44});
        t.setKeepTogether(true);
        t.setSpacingAfter(12);

        PdfPCell words = plain();
        words.addElement(para("Arrêté le présent devis à la somme de :", font(false, 9.5f, TEXT), 14, 0));
        Paragraph amount = new Paragraph(15);
        amount.add(new Chunk(capitalize(AmountInWords.dirhams(toPay)) + (withVat ? " toutes taxes comprises" : ""), font(true, 9.5f, INK)));
        amount.add(new Chunk(" (" + money(toPay) + (withVat ? " MAD TTC)." : " MAD)."), font(false, 9.5f, TEXT)));
        amount.setSpacingBefore(1);
        words.addElement(amount);
        Font small = font(false, 8.5f, TEXT);
        words.addElement(para("Devis valable " + VALIDITY_DAYS + " jours, à retourner signé avec la mention «\u00A0Bon pour accord\u00A0».",
                small, 13, 10));
        String terms = b != null && notBlank(b.paymentTerms()) ? b.paymentTerms()
                // Without a RIB in the invoice template there are no bank details below to point to.
                : "Règlement par virement" + (notBlank(b == null ? null : b.rib()) ? " (coordonnées ci-dessous)" : "") + " ou par chèque à l'ordre de " + issuerName() + ".";
        words.addElement(para(terms, small, 13, 5));
        t.addCell(words);
        t.addCell(plain());

        PdfPCell box = plain();
        if (withVat) {
            PdfPTable rows = table(new float[]{55, 45});
            totalRow(rows, "Total HT", money(ht) + " MAD");
            for (Map.Entry<BigDecimal, BigDecimal> e : baseByRate.entrySet()) {
                BigDecimal v = e.getValue().multiply(e.getKey()).setScale(2, RoundingMode.HALF_UP);
                totalRow(rows, "TVA " + percent(e.getKey()), money(v) + " MAD");
            }
            box.addElement(rows);
        }

        box.addElement(grandTotal(withVat ? "Total TTC" : "Total à payer", toPay, !withVat));
        t.addCell(box);
        return t;
    }

    private PdfPTable bankAndSignatures() {
        PdfPTable t = table(new float[]{50, 6, 44});
        t.setKeepTogether(true);

        t.addCell(bankCard());
        t.addCell(plain());

        PdfPCell signs = plain();
        PdfPTable two = table(new float[]{48, 4, 48});
        PdfPCell issuer = plain();
        issuer.setMinimumHeight(92);
        issuer.setPaddingLeft(10);
        issuer.addElement(para("Cachet et signature", font(false, 9, TEXT), 13, 0));
        issuer.addElement(para(issuerName(), font(false, 8, MUTED), 12, 2));
        two.addCell(issuer);
        two.addCell(plain());
        PdfPCell accept = card(Color.WHITE, CARD_BORDER);
        accept.setCellEvent(new RoundedBox(null, CARD_BORDER, 6, true));
        accept.setMinimumHeight(92);
        accept.addElement(para("Bon pour accord", font(true, 9, INK), 13, 0));
        accept.addElement(para("Date, cachet et signature du client", font(false, 8, MUTED), 12, 2));
        two.addCell(accept);
        signs.addElement(two);
        t.addCell(signs);
        return t;
    }

    /** The devis lines; a devis saved before lines were kept prints its title and amount as one line. */
    private List<Line> lines() {
        List<Line> out = new ArrayList<>();
        if (proposal.getLines() != null) {
            for (Map<String, Object> m : proposal.getLines()) {
                if (m == null) continue;
                String product = str(m.get("product") != null ? m.get("product") : m.get("item"));
                String description = str(m.get("description"));
                BigDecimal qty = decimal(m.get("qty"), BigDecimal.ONE);
                BigDecimal unit = decimal(m.get("unitPrice"), BigDecimal.ZERO);
                if (product == null && description == null && unit.signum() == 0) continue;
                out.add(new Line(product, description, qty, unit, vatRate(m)));
            }
        }
        if (out.isEmpty()) {
            BigDecimal amount = proposal.getOpportunityValue() != null ? proposal.getOpportunityValue() : BigDecimal.ZERO;
            out.add(new Line(notBlank(proposal.getTitle()) ? proposal.getTitle() : "Prestation", null,
                    BigDecimal.ONE, amount, DEFAULT_VAT));
        }
        return out;
    }

    private String number() {
        return notBlank(proposal.getProposalNumber()) ? proposal.getProposalNumber()
                : "DEV-" + proposal.getId().toString().substring(0, 8).toUpperCase(Locale.ROOT);
    }

    private LocalDate issueDate() {
        if (proposal.getCreatedAt() != null) return proposal.getCreatedAt().atZone(CASABLANCA).toLocalDate();
        return LocalDate.now(CASABLANCA);
    }
}
