package com.bento.crm.common.pdf;

import com.bento.crm.invoice.dto.InvoiceResponse.VatBreakdownRow;
import com.bento.crm.invoice.model.Invoice;
import com.bento.crm.organization.model.Organization;
import com.bento.crm.partner.model.CustomerCard;
import com.bento.crm.partner.model.Partner;
import com.lowagie.text.Chunk;
import com.lowagie.text.Document;
import com.lowagie.text.Element;
import com.lowagie.text.Font;
import com.lowagie.text.Paragraph;
import com.lowagie.text.Phrase;
import com.lowagie.text.Rectangle;
import com.lowagie.text.pdf.PdfPCell;
import com.lowagie.text.pdf.PdfPTable;

import java.awt.Color;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * The invoice PDF (also the advance invoice, the credit note and the supplier's versions), on the
 * same {@link CommercialPdf} layout as the devis: FACTURE with its number, date and due date; the
 * lines with their VAT rate; the amount in words and payment terms beside the totals, with the
 * advances a final invoice deducts; the bank details beside the VAT breakdown per rate and its
 * exemption mentions. The amounts are the invoice's own, never recomputed.
 */
final class InvoicePdfRenderer extends CommercialPdf {

    private final Invoice invoice;
    private final List<VatBreakdownRow> vatRows;

    private InvoicePdfRenderer(Invoice invoice, Partner partner, CustomerCard card, Organization org,
                               InvoiceBranding branding, List<VatBreakdownRow> vatRows) {
        super(partner, card, org, branding);
        this.invoice = invoice;
        this.vatRows = vatRows;
    }

    static byte[] render(Invoice invoice, Partner partner, CustomerCard card, Organization org,
                         InvoiceBranding branding, List<VatBreakdownRow> vatRows) throws Exception {
        return new InvoicePdfRenderer(invoice, partner, card, org, branding, vatRows).render();
    }

    // ------------------------------------------------------------------ layout

    @Override
    void body(Document document) throws Exception {
        ClientIdentity who = ClientIdentity.of(client, card, invoice);
        List<String> delivery = who.deliveryAddress() == null ? List.of()
                : List.of("Adresse de livraison : " + String.join(", ", splitLines(who.deliveryAddress())));
        // On a supplier's bill the organization is the one invoiced.
        document.add(parties(vendor() ? "FACTURÉ À" : "ÉMETTEUR", vendor() ? "FOURNISSEUR" : "FACTURÉ À", who, null, delivery));
        document.add(items(lines(), true, true));
        document.add(totals());
        PdfPCell vat = vatCard();
        if (vat != null || (b != null && notBlank(b.rib()))) {
            PdfPTable t = table(new float[]{50, 6, 44});
            t.setKeepTogether(true);
            t.addCell(bankCard());
            t.addCell(plain());
            t.addCell(vat != null ? vat : plain());
            document.add(t);
        }
    }

    @Override
    String title() {
        return switch (invoice.getKind() == null ? Invoice.Kind.INVOICE : invoice.getKind()) {
            case ADVANCE -> vendor() ? "FACTURE D'ACOMPTE FOURNISSEUR" : "FACTURE D'ACOMPTE";
            case CREDIT_NOTE -> vendor() ? "AVOIR FOURNISSEUR" : "AVOIR";
            case INVOICE -> vendor() ? "FACTURE FOURNISSEUR" : "FACTURE";
        };
    }

    @Override
    List<String[]> meta() {
        LocalDate date = invoice.getInvoiceDate() != null ? invoice.getInvoiceDate()
                : invoice.getCreatedAt() != null ? invoice.getCreatedAt().atZone(CASABLANCA).toLocalDate() : null;
        return List.of(new String[]{"N°", number()}, new String[]{"Date", date(date)},
                new String[]{"Échéance", date(invoice.getDueDate())});
    }

    @Override
    String documentName() {
        return "Facture " + number();
    }

    @Override
    int maxFooterLines() {
        return 7;
    }

    @Override
    boolean numbersSinglePage() {
        return true;
    }

    /** The amount in words and the payment terms beside the totals. */
    private PdfPTable totals() {
        BigDecimal ht = invoice.getSubtotal() != null ? invoice.getSubtotal() : BigDecimal.ZERO;
        BigDecimal tax = invoice.getTax() != null ? invoice.getTax() : BigDecimal.ZERO;
        BigDecimal toPay = invoice.getTotal() != null ? invoice.getTotal() : ht.add(tax);

        PdfPTable t = table(new float[]{50, 6, 44});
        t.setKeepTogether(true);
        t.setSpacingAfter(12);

        PdfPCell words = plain();
        words.addElement(para("Arrêtée la présente facture à la somme de :", font(false, 9.5f, TEXT), 14, 0));
        Paragraph amount = new Paragraph(15);
        amount.add(new Chunk(capitalize(AmountInWords.dirhams(toPay)), font(true, 9.5f, INK)));
        amount.add(new Chunk(" (" + money(toPay) + " MAD TTC).", font(false, 9.5f, TEXT)));
        amount.setSpacingBefore(1);
        words.addElement(amount);
        String terms = b != null && notBlank(b.paymentTerms()) ? b.paymentTerms()
                : "Paiement par virement bancaire ou chèque à l'ordre de " + issuerName() + ".";
        words.addElement(para("Conditions de règlement : " + terms, font(false, 8.5f, TEXT), 13, 10));
        t.addCell(words);
        t.addCell(plain());

        List<Map<String, Object>> deductions = invoice.getAdvanceDeductions() == null ? List.of() : invoice.getAdvanceDeductions();
        // The advances' numbers and dates need more room than "Total HT".
        float share = deductions.isEmpty() ? 0.45f : 0.42f;
        PdfPTable rows = table(new float[]{1 - share, share});
        if (!deductions.isEmpty()) {
            BigDecimal linesHt = ht;
            for (Map<String, Object> d : deductions) linesHt = linesHt.add(decimal(d.get("base"), BigDecimal.ZERO));
            totalRow(rows, "Total HT", money(linesHt) + " MAD", 10, share);
            for (Map<String, Object> d : deductions) {
                String when = d.get("date") == null ? "" : " du " + date(LocalDate.parse(d.get("date").toString()));
                totalRow(rows, "Acompte n° " + d.get("number") + when + " HT", "-" + money(decimal(d.get("base"), BigDecimal.ZERO)) + " MAD", 9, share);
                totalRow(rows, "Acompte n° " + d.get("number") + " TVA", "-" + money(decimal(d.get("vat"), BigDecimal.ZERO)) + " MAD", 9, share);
            }
        }
        totalRow(rows, deductions.isEmpty() ? "Total HT" : "Net HT", money(ht) + " MAD", 10, share);
        totalRow(rows, "Total TVA", money(tax) + " MAD", 10, share);
        PdfPCell box = plain();
        box.addElement(rows);
        box.addElement(deductions.isEmpty() ? grandTotal("Total TTC", toPay, false) : grandTotal("Net à payer TTC", toPay, true));
        t.addCell(box);
        return t;
    }

    /** The base and VAT per rate, then the exemption mentions; null when there are no lines to break down. */
    private PdfPCell vatCard() {
        PdfPTable t = table(new float[]{24, 38, 38});
        t.setSpacingBefore(3);
        vatCell(t, "Taux", MUTED, false, Element.ALIGN_LEFT);
        vatCell(t, "Base HT", MUTED, false, Element.ALIGN_RIGHT);
        vatCell(t, "Montant TVA", MUTED, false, Element.ALIGN_RIGHT);
        Set<String> mentions = new LinkedHashSet<>();
        if (vatRows != null && !vatRows.isEmpty()) {
            for (VatBreakdownRow r : vatRows) {
                vatRow(t, r.getRate().movePointLeft(2), r.getBase(), r.getVat());
                if (r.getMention() != null) mentions.add(r.getMention());
            }
        } else {
            Map<BigDecimal, BigDecimal> baseByRate = new TreeMap<>();
            if (hasLines()) for (Line l : lines()) baseByRate.merge(l.vatRate(), l.total(), BigDecimal::add);
            if (baseByRate.isEmpty()) return null;
            baseByRate.forEach((rate, base) -> vatRow(t, rate, base, base.multiply(rate).setScale(2, RoundingMode.HALF_UP)));
        }
        PdfPCell c = card(Color.WHITE, CARD_BORDER);
        c.addElement(label("DÉTAIL DE LA TVA"));
        c.addElement(t);
        for (String mention : mentions) c.addElement(para(mention, font(false, 8.5f, TEXT), 12, 5));
        return c;
    }

    private void vatRow(PdfPTable t, BigDecimal rate, BigDecimal base, BigDecimal vat) {
        vatCell(t, percent(rate), INK, true, Element.ALIGN_LEFT);
        vatCell(t, money(base), INK, true, Element.ALIGN_RIGHT);
        vatCell(t, money(vat), INK, true, Element.ALIGN_RIGHT);
    }

    private void vatCell(PdfPTable t, String text, Color color, boolean bold, int align) {
        PdfPCell c = plain(new Phrase(text, font(bold, 9, color)));
        if (!bold) {
            c.setBorder(Rectangle.BOTTOM);
            c.setBorderColor(RULE);
            c.setBorderWidth(0.75f);
        }
        c.setPaddingTop(4);
        c.setPaddingBottom(bold ? 1 : 5);
        c.setHorizontalAlignment(align);
        t.addCell(c);
    }

    // ------------------------------------------------------------------ data

    private boolean hasLines() {
        return invoice.getLines() != null && !invoice.getLines().isEmpty();
    }

    /** The invoice's lines; an invoice entered as a total only prints one line for it. */
    private List<Line> lines() {
        if (!hasLines()) {
            BigDecimal total = invoice.getTotal() != null ? invoice.getTotal() : BigDecimal.ZERO;
            BigDecimal ht = invoice.getSubtotal() != null ? invoice.getSubtotal() : total.divide(new BigDecimal("1.20"), 2, RoundingMode.HALF_UP);
            return List.of(new Line("Prestation de services / Vente de produits", null, BigDecimal.ONE, ht, DEFAULT_VAT));
        }
        List<Line> out = new ArrayList<>();
        for (Map<String, Object> m : invoice.getLines()) {
            String item = str(m.get("item"));
            String description = str(m.get("description"));
            if (item == null && description == null) item = "Article";
            if (item != null && item.equalsIgnoreCase(description)) description = null;
            out.add(new Line(item, description, decimal(m.get("qty"), BigDecimal.ONE), decimal(m.get("unitPrice"), BigDecimal.ZERO), vatRate(m)));
        }
        return out;
    }

    private boolean vendor() {
        return invoice.getType() == Invoice.InvoiceType.VENDOR;
    }

    private String number() {
        return notBlank(invoice.getInvoiceNumber()) ? invoice.getInvoiceNumber() : invoice.getId().toString().substring(0, 8);
    }

    private static String date(LocalDate date) {
        return date == null ? "-" : date.format(DATE_FR);
    }
}
