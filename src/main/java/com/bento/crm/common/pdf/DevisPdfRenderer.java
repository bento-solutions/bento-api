package com.bento.crm.common.pdf;

import com.bento.crm.organization.model.Organization;
import com.bento.crm.partner.model.Partner;
import com.bento.crm.proposal.model.Proposal;
import com.lowagie.text.Chunk;
import com.lowagie.text.Document;
import com.lowagie.text.Element;
import com.lowagie.text.Font;
import com.lowagie.text.FontFactory;
import com.lowagie.text.Image;
import com.lowagie.text.PageSize;
import com.lowagie.text.Paragraph;
import com.lowagie.text.Phrase;
import com.lowagie.text.Rectangle;
import com.lowagie.text.pdf.ColumnText;
import com.lowagie.text.pdf.PdfContentByte;
import com.lowagie.text.pdf.PdfPCell;
import com.lowagie.text.pdf.PdfPCellEvent;
import com.lowagie.text.pdf.PdfPTable;
import com.lowagie.text.pdf.PdfPTableEvent;
import com.lowagie.text.pdf.PdfPageEventHelper;
import com.lowagie.text.pdf.PdfShading;
import com.lowagie.text.pdf.PdfTemplate;
import com.lowagie.text.pdf.PdfWriter;

import java.awt.Color;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * The devis (quote) PDF: a gradient rule, the logo and company, a large DEVIS with its number,
 * date and validity; the issuer and client cards; the subject with its introduction; the lines
 * with their bullet points; the amount in words beside the totals and the accent Total TTC (a
 * single Total à payer when the devis is without VAT); the bank details beside
 * the signature boxes; and the legal footer on every page.
 *
 * <p>Only what the organization filled in is printed: a missing ICE, RIB or logo leaves its line
 * out, it is never invented. The IBAN is computed from the Moroccan RIB (ISO 13616 check digits)
 * and the SWIFT code is printed only for the banks whose code it is certain of.</p>
 */
final class DevisPdfRenderer {

    static final int VALIDITY_DAYS = 30;

    private static final ZoneId CASABLANCA = ZoneId.of("Africa/Casablanca");
    private static final DateTimeFormatter DATE_FR = DateTimeFormatter.ofPattern("dd/MM/yyyy");
    private static final BigDecimal DEFAULT_VAT = new BigDecimal("0.20");

    private static final Color DEFAULT_ACCENT = new Color(26, 108, 240);
    private static final Color NAVY = new Color(14, 42, 75);
    private static final Color INK = new Color(17, 31, 54);
    private static final Color TEXT = new Color(75, 88, 108);
    private static final Color MUTED = new Color(120, 133, 152);
    private static final Color CARD_BG = new Color(244, 247, 252);
    private static final Color CARD_BORDER = new Color(220, 227, 238);
    private static final Color RULE = new Color(222, 228, 237);

    /** Bank code (first three digits of the RIB) to SWIFT, for the banks this is certain of. */
    private static final Map<String, String> SWIFT_BY_BANK = Map.of(
            "007", "BCMAMAMC",   // Attijariwafa bank
            "011", "BMCEMAMC",   // Bank of Africa
            "013", "BMCIMAMC",   // BMCI
            "021", "CDMAMAMC",   // Crédit du Maroc
            "022", "SGMBMAMC",   // Société Générale Maroc
            "230", "CIHMMAMC");  // CIH Bank

    private final Proposal proposal;
    private final Partner client;
    private final Organization org;
    private final InvoiceBranding b;
    private final Color accent;

    private DevisPdfRenderer(Proposal proposal, Partner client, Organization org, InvoiceBranding branding) {
        this.proposal = proposal;
        this.client = client;
        this.org = org;
        this.b = branding;
        this.accent = branding != null && branding.accent() != null ? branding.accent() : DEFAULT_ACCENT;
    }

    static byte[] render(Proposal proposal, Partner client, Organization org, InvoiceBranding branding) throws Exception {
        return new DevisPdfRenderer(proposal, client, org, branding).render();
    }

    // ------------------------------------------------------------------ layout

    private byte[] render() throws Exception {
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            List<Phrase> footer = footerLines();
            float bottom = 34 + 12 * footer.size() + 12;
            Document document = new Document(PageSize.A4, 44, 44, 46, bottom);
            PdfWriter writer = PdfWriter.getInstance(document, out);
            writer.setPageEvent(new PageDecor(footer));
            document.addTitle("Devis " + number());
            document.addAuthor(issuerName());
            document.open();

            List<Line> lines = lines();
            document.add(header());
            document.add(parties());
            document.add(subject());
            document.add(items(lines));
            document.add(totals(lines));
            document.add(bankAndSignatures());

            document.close();
            return out.toByteArray();
        }
    }

    private PdfPTable header() throws Exception {
        PdfPTable t = table(new float[]{60, 40});
        t.setSpacingAfter(12);

        PdfPCell left = plain();
        Image logo = logo();
        PdfPTable brand = logo != null ? table(new float[]{logo.getScaledWidth() + 14, 300 - logo.getScaledWidth()}) : table(new float[]{1});
        if (logo != null) {
            PdfPCell lc = plain();
            lc.addElement(logo);
            brand.addCell(lc);
        }
        PdfPCell name = plain();
        name.addElement(para(issuerTradeName(), font(true, 17, INK), 20, 0));
        String tagline = org != null && notBlank(org.getIndustry()) ? org.getIndustry() : null;
        if (tagline != null) name.addElement(para(tagline, font(false, 9.5f, TEXT), 14, 3));
        String contact = join(" · ", cityOf(b == null ? null : b.address()), b == null ? null : b.email());
        if (contact != null) name.addElement(para(contact, font(false, 9.5f, TEXT), 14, tagline == null ? 3 : 0));
        brand.addCell(name);
        left.addElement(brand);
        t.addCell(left);

        PdfPCell right = plain();
        Paragraph title = para("DEVIS", font(true, 30, accent), 30, 0);
        title.setAlignment(Element.ALIGN_RIGHT);
        right.addElement(title);
        PdfPTable meta = table(new float[]{55, 45});
        meta.setSpacingBefore(8);
        LocalDate date = issueDate();
        metaRow(meta, "N°", number());
        metaRow(meta, "Date", date.format(DATE_FR));
        metaRow(meta, "Validité", date.plusDays(VALIDITY_DAYS).format(DATE_FR));
        if (proposal.getExpectedClosingDate() != null) {
            metaRow(meta, "Démarrage prévu", proposal.getExpectedClosingDate().format(DATE_FR));
        }
        right.addElement(meta);
        t.addCell(right);
        return t;
    }

    private void metaRow(PdfPTable meta, String label, String value) {
        PdfPCell l = plain(new Phrase(label, font(false, 9.5f, MUTED)));
        l.setHorizontalAlignment(Element.ALIGN_RIGHT);
        l.setPaddingBottom(5);
        l.setPaddingRight(14);
        meta.addCell(l);
        PdfPCell v = plain(new Phrase(value, font(true, 9.5f, INK)));
        v.setHorizontalAlignment(Element.ALIGN_RIGHT);
        v.setPaddingBottom(5);
        meta.addCell(v);
    }

    private PdfPTable parties() {
        PdfPTable t = table(new float[]{48.6f, 2.8f, 48.6f});
        t.setSpacingAfter(12);

        PdfPCell issuer = card(CARD_BG, CARD_BORDER);
        issuer.addElement(label("ÉMETTEUR"));
        issuer.addElement(para(issuerName(), font(true, 11.5f, INK), 15, 9));
        if (b != null) {
            Font f = font(false, 9.5f, TEXT);
            boolean first = true;
            for (String l : splitLines(b.address())) {
                issuer.addElement(para(l, f, 14, first ? 5 : 0));
                first = false;
            }
            String contact = join(" · ", prefixed("Tél. ", b.phone()), b.email());
            if (contact != null) issuer.addElement(para(contact, f, 14, first ? 5 : 0));
            Font small = font(false, 8.5f, TEXT);
            String ids1 = join(" · ", prefixed("ICE ", b.ice()), prefixed("IF ", b.ifNumber()));
            String ids2 = join(" · ", prefixed("RC ", b.rc()), prefixed("TP ", b.patente()), prefixed("CNSS ", b.cnss()));
            if (ids1 != null) issuer.addElement(para(ids1, small, 13, 7));
            if (ids2 != null) issuer.addElement(para(ids2, small, 13, ids1 == null ? 7 : 0));
        }
        t.addCell(issuer);
        t.addCell(plain());

        PdfPCell c = card(CARD_BG, CARD_BORDER);
        c.addElement(label("CLIENT"));
        Map<String, Object> company = client != null && client.getCompany() != null ? client.getCompany() : Map.of();
        String companyName = client != null && notBlank(client.getCompanyName()) ? client.getCompanyName() : null;
        String personName = client != null ? client.getName() : null;
        c.addElement(para(companyName != null ? companyName : (personName != null ? personName : "Client"), font(true, 11.5f, INK), 15, 9));
        Font f = font(false, 9.5f, TEXT);
        List<String> body = new ArrayList<>();
        String industry = str(company.get("industry"));
        if (industry != null) body.add(industry);
        String address = str(company.get("address"));
        if (address != null && !address.equalsIgnoreCase("Main Office Address")) {
            body.addAll(splitLines(address));
        } else if (client != null) {
            String city = join(", ", client.getCity(), client.getCountry());
            if (city != null) body.add(city);
        }
        if (companyName != null && personName != null && !personName.equalsIgnoreCase(companyName)) {
            body.add("À l'attention de " + personName);
        }
        if (client != null) {
            String contact = join(" · ", prefixed("Tél. ", client.getPhone()), client.getEmail());
            if (contact != null) body.add(contact);
        }
        for (int i = 0; i < body.size(); i++) c.addElement(para(body.get(i), f, 14, i == 0 ? 5 : 0));
        Font small = font(false, 8.5f, TEXT);
        String ice = str(company.get("ice"));
        String rc = str(company.get("rc"));
        if (ice != null) c.addElement(para("ICE " + ice, small, 13, 7));
        if (rc != null) c.addElement(para("RC " + rc, small, 13, ice == null ? 7 : 0));
        t.addCell(c);
        return t;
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

    private PdfPTable items(List<Line> lines) {
        boolean detailed = lines.stream().anyMatch(l -> l.qty.compareTo(BigDecimal.ONE) != 0);
        PdfPTable t = detailed ? table(new float[]{7, 51, 9, 15, 18}) : table(new float[]{7, 68, 25});
        t.setHeaderRows(1);
        t.setTableEvent(new HeaderBand(NAVY));
        t.setSpacingAfter(12);

        headerCell(t, "#", Element.ALIGN_CENTER);
        headerCell(t, "DÉSIGNATION", Element.ALIGN_LEFT);
        if (detailed) {
            headerCell(t, "QTÉ", Element.ALIGN_CENTER);
            headerCell(t, "P.U. HT", Element.ALIGN_RIGHT);
        }
        headerCell(t, "MONTANT HT (MAD)", Element.ALIGN_RIGHT);

        int n = 0;
        for (Line l : lines) {
            n++;
            rowCell(t, new Phrase(String.format("%02d", n), font(false, 9.5f, MUTED)), Element.ALIGN_CENTER);

            PdfPCell d = rowCell(null, null, Element.ALIGN_LEFT);
            if (l.product != null) d.addElement(para(l.product, font(true, 10.5f, INK), 14, 0));
            List<String> points = splitLines(l.description);
            if (points.size() == 1 && l.product != null) {
                d.addElement(para(points.get(0), font(false, 9, TEXT), 14, 4));
            } else if (l.product == null && points.size() == 1) {
                d.addElement(para(points.get(0), font(true, 10.5f, INK), 14, 0));
            } else {
                boolean first = true;
                for (String p : points) {
                    Paragraph bullet = new Paragraph(13);
                    bullet.add(new Chunk("•   ", font(true, 9, accent)));
                    bullet.add(new Chunk(p.replaceFirst("^[-•*·]\\s*", ""), font(false, 9, TEXT)));
                    bullet.setIndentationLeft(11);
                    bullet.setFirstLineIndent(-11);
                    bullet.setSpacingBefore(first ? 5 : 1);
                    d.addElement(bullet);
                    first = false;
                }
            }
            t.addCell(d);

            if (detailed) {
                rowCell(t, new Phrase(l.qty.stripTrailingZeros().toPlainString(), font(false, 10, INK)), Element.ALIGN_CENTER);
                rowCell(t, new Phrase(money(l.unitPrice), font(false, 10, INK)), Element.ALIGN_RIGHT);
            }
            rowCell(t, new Phrase(money(l.total()), font(false, 10, INK)), Element.ALIGN_RIGHT);
        }
        return t;
    }

    private void headerCell(PdfPTable t, String text, int align) {
        Chunk c = new Chunk(text, font(true, 8, Color.WHITE));
        c.setCharacterSpacing(0.9f);
        PdfPCell cell = plain(new Phrase(c));
        cell.setHorizontalAlignment(align);
        cell.setVerticalAlignment(Element.ALIGN_MIDDLE);
        cell.setPaddingTop(10);
        cell.setPaddingBottom(12);
        cell.setPaddingLeft(align == Element.ALIGN_LEFT ? 6 : 8);
        cell.setPaddingRight(align == Element.ALIGN_RIGHT ? 14 : 8);
        t.addCell(cell);
    }

    /** A line cell with the rule under it; added to the table when one is given. */
    private PdfPCell rowCell(PdfPTable t, Phrase content, int align) {
        PdfPCell cell = content != null ? new PdfPCell(content) : new PdfPCell();
        cell.setBorder(Rectangle.BOTTOM);
        cell.setBorderColor(RULE);
        cell.setBorderWidth(0.75f);
        cell.setHorizontalAlignment(align);
        cell.setPaddingTop(content != null ? 10 : 6);
        cell.setPaddingBottom(11);
        cell.setPaddingLeft(align == Element.ALIGN_LEFT ? 6 : 8);
        cell.setPaddingRight(align == Element.ALIGN_RIGHT ? 14 : 8);
        if (t != null) t.addCell(cell);
        return cell;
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
            if (withVat) baseByRate.merge(l.vatRate, l.total(), BigDecimal::add);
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
                : "Règlement par virement (coordonnées ci-dessous) ou par chèque à l'ordre de " + issuerName() + ".";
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

        PdfPTable grand = table(new float[]{42, 58});
        grand.setSpacingBefore(8);
        PdfPCell holder = plain();
        holder.setColspan(2);
        holder.setCellEvent(new RoundedBox(accent, null, 6));
        // "Total à payer" is longer than "Total TTC": a smaller label keeps it on one line.
        PdfPTable inner = table(withVat ? new float[]{42, 58} : new float[]{43, 57});
        PdfPCell gl = plain(new Phrase(withVat ? "Total TTC" : "Total à payer", font(true, withVat ? 13 : 10.5f, Color.WHITE)));
        gl.setBorder(Rectangle.RIGHT);
        gl.setBorderColor(mix(accent, Color.WHITE, 0.3f));
        gl.setBorderWidth(0.75f);
        gl.setPadding(12);
        gl.setPaddingLeft(16);
        if (!withVat) {
            gl.setPaddingRight(4);
            gl.setVerticalAlignment(Element.ALIGN_MIDDLE);
        }
        inner.addCell(gl);
        PdfPCell gv = plain(new Phrase(money(toPay) + " MAD", font(true, 13, Color.WHITE)));
        gv.setHorizontalAlignment(Element.ALIGN_RIGHT);
        gv.setPadding(12);
        gv.setPaddingRight(16);
        inner.addCell(gv);
        holder.addElement(inner);
        grand.addCell(holder);
        box.addElement(grand);
        t.addCell(box);
        return t;
    }

    private void totalRow(PdfPTable rows, String label, String value) {
        PdfPCell l = new PdfPCell(new Phrase(label, font(false, 10, INK)));
        PdfPCell v = new PdfPCell(new Phrase(value, font(true, 10, INK)));
        for (PdfPCell c : new PdfPCell[]{l, v}) {
            c.setBorder(Rectangle.BOTTOM);
            c.setBorderColor(RULE);
            c.setBorderWidth(0.75f);
            c.setPaddingTop(7);
            c.setPaddingBottom(10);
        }
        l.setPaddingLeft(16);
        v.setPaddingRight(16);
        v.setHorizontalAlignment(Element.ALIGN_RIGHT);
        rows.addCell(l);
        rows.addCell(v);
    }

    private PdfPTable bankAndSignatures() {
        PdfPTable t = table(new float[]{50, 6, 44});
        t.setKeepTogether(true);

        String rib = b != null && notBlank(b.rib()) ? b.rib().strip() : null;
        if (rib != null) {
            PdfPCell bank = card(Color.WHITE, CARD_BORDER);
            bank.addElement(label("RÈGLEMENT PAR VIREMENT"));
            PdfPTable kv = table(new float[]{26, 74});
            kv.setSpacingBefore(5);
            kvRow(kv, "Titulaire", issuerName().toUpperCase(Locale.FRANCE));
            if (notBlank(b.bankName())) kvRow(kv, "Banque", b.bankName());
            kvRow(kv, "RIB", rib);
            String digits = rib.replaceAll("\\s", "");
            String iban = moroccanIban(digits);
            if (iban != null) kvRow(kv, "IBAN", "MA" + iban.substring(2, 4) + " " + rib);
            String swift = digits.length() >= 3 ? SWIFT_BY_BANK.get(digits.substring(0, 3)) : null;
            if (swift != null) kvRow(kv, "SWIFT", swift);
            bank.addElement(kv);
            t.addCell(bank);
        } else {
            t.addCell(plain());
        }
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

    private void kvRow(PdfPTable kv, String key, String value) {
        PdfPCell k = plain(new Phrase(key, font(false, 9, MUTED)));
        k.setPaddingBottom(3);
        kv.addCell(k);
        PdfPCell v = plain(new Phrase(value, font(true, 9, INK)));
        v.setPaddingBottom(3);
        kv.addCell(v);
    }

    // ------------------------------------------------------------------ footer and page decoration

    private List<Phrase> footerLines() {
        List<Phrase> lines = new ArrayList<>();
        Font f = font(false, 7.5f, TEXT);
        Font bold = font(true, 7.5f, INK);
        if (b != null) {
            Phrase first = new Phrase();
            first.add(new Chunk(issuerName(), bold));
            String rest = join(" · ",
                    notBlank(b.capital()) ? "au capital de " + b.capital() : null,
                    prefixed("Siège social : ", b.address() == null ? null : String.join(", ", splitLines(b.address()))));
            if (rest != null) first.add(new Chunk((rest.startsWith("au capital") ? " " : " · ") + rest, f));
            lines.add(first);
            String ids = join(" · ", prefixed("RC ", b.rc()), prefixed("IF ", b.ifNumber()), prefixed("TP ", b.patente()),
                    prefixed("ICE ", b.ice()), prefixed("CNSS ", b.cnss()), prefixed("Tél. ", b.phone()), b.email(), b.website());
            if (ids != null) lines.add(new Phrase(ids, f));
            if (notBlank(b.footer())) {
                for (String l : splitLines(b.footer())) {
                    if (lines.size() >= 4) break;
                    lines.add(new Phrase(l, f));
                }
            }
        }
        if (lines.isEmpty()) lines.add(new Phrase("Document émis par " + issuerName() + ".", f));
        return lines;
    }

    /** The gradient rule at the top and the legal footer at the bottom of every page; "Page n / N" when there are several. */
    private final class PageDecor extends PdfPageEventHelper {
        private final List<Phrase> footer;
        private final List<PdfTemplate> pageNumbers = new ArrayList<>();

        PageDecor(List<Phrase> footer) {
            this.footer = footer;
        }

        @Override
        public void onEndPage(PdfWriter writer, Document document) {
            PdfContentByte cb = writer.getDirectContent();
            float left = document.left();
            float right = document.right();
            float top = document.getPageSize().getTop() - 30;
            float mid = (left + right) / 2;
            Color from = mix(accent, new Color(124, 58, 237), 0.55f);
            Color to = mix(accent, new Color(14, 182, 233), 0.6f);
            cb.saveState();
            cb.roundRectangle(left, top, right - left, 3.2f, 1.6f);
            cb.clip();
            cb.newPath();
            cb.paintShading(PdfShading.simpleAxial(writer, left, top, mid, top, from, accent, true, false));
            cb.paintShading(PdfShading.simpleAxial(writer, mid, top, right, top, accent, to, false, true));
            cb.restoreState();

            float y = 34 + 12 * (footer.size() - 1);
            cb.saveState();
            cb.setColorStroke(RULE);
            cb.setLineWidth(0.75f);
            cb.moveTo(left, y + 16);
            cb.lineTo(right, y + 16);
            cb.stroke();
            cb.restoreState();
            for (Phrase line : footer) {
                ColumnText.showTextAligned(cb, Element.ALIGN_CENTER, line, mid, y, 0);
                y -= 12;
            }
            PdfTemplate tpl = cb.createTemplate(60, 10);
            cb.addTemplate(tpl, right - 60, 16);
            pageNumbers.add(tpl);
        }

        @Override
        public void onCloseDocument(PdfWriter writer, Document document) {
            int total = pageNumbers.size();
            if (total < 2) return;
            Font f = font(false, 7.5f, MUTED);
            for (int i = 0; i < total; i++) {
                ColumnText.showTextAligned(pageNumbers.get(i), Element.ALIGN_RIGHT,
                        new Phrase("Page " + (i + 1) + " / " + total, f), 60, 2, 0);
            }
        }
    }

    /** A rounded rectangle behind the cell: filled, outlined, or both; dashed for the signature box. */
    private record RoundedBox(Color fill, Color border, float radius, boolean dashed) implements PdfPCellEvent {
        RoundedBox(Color fill, Color border, float radius) {
            this(fill, border, radius, false);
        }

        @Override
        public void cellLayout(PdfPCell cell, Rectangle r, PdfContentByte[] canvases) {
            PdfContentByte cb = canvases[PdfPTable.BACKGROUNDCANVAS];
            cb.saveState();
            float inset = 0.5f;
            cb.roundRectangle(r.getLeft() + inset, r.getBottom() + inset, r.getWidth() - 2 * inset, r.getHeight() - 2 * inset, radius);
            if (fill != null) cb.setColorFill(fill);
            if (border != null) {
                cb.setColorStroke(border);
                cb.setLineWidth(0.9f);
                if (dashed) cb.setLineDash(3, 2.5f, 0);
            }
            if (fill != null && border != null) cb.fillStroke();
            else if (fill != null) cb.fill();
            else cb.stroke();
            cb.restoreState();
        }
    }

    /** The accent bar to the left of the subject. */
    private record AccentBar(Color color) implements PdfPCellEvent {
        @Override
        public void cellLayout(PdfPCell cell, Rectangle r, PdfContentByte[] canvases) {
            PdfContentByte cb = canvases[PdfPTable.BACKGROUNDCANVAS];
            cb.saveState();
            cb.setColorFill(color);
            cb.rectangle(r.getLeft(), r.getBottom(), 3, r.getHeight());
            cb.fill();
            cb.restoreState();
        }
    }

    /** The dark band behind the header row of the lines table, rounded at the top. */
    private record HeaderBand(Color color) implements PdfPTableEvent {
        @Override
        public void tableLayout(PdfPTable table, float[][] widths, float[] heights, int headerRows, int rowStart,
                                PdfContentByte[] canvases) {
            if (headerRows < 1 || heights.length < 2) return;
            float left = widths[0][0];
            float right = widths[0][widths[0].length - 1];
            float top = heights[0];
            float bottom = heights[1];
            PdfContentByte cb = canvases[PdfPTable.BASECANVAS];
            cb.saveState();
            cb.setColorFill(color);
            cb.roundRectangle(left, bottom, right - left, top - bottom, 6);
            cb.fill();
            cb.rectangle(left, bottom, right - left, (top - bottom) / 2);
            cb.fill();
            cb.restoreState();
        }
    }

    // ------------------------------------------------------------------ data

    private record Line(String product, String description, BigDecimal qty, BigDecimal unitPrice, BigDecimal vatRate) {
        BigDecimal total() {
            return qty.multiply(unitPrice).setScale(2, RoundingMode.HALF_UP);
        }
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

    private static BigDecimal vatRate(Map<String, Object> line) {
        Object raw = line.get("vatRate") != null ? line.get("vatRate") : line.get("taxRate");
        BigDecimal rate = decimal(raw, DEFAULT_VAT);
        if (rate.compareTo(BigDecimal.ONE) > 0) rate = rate.movePointLeft(2);
        return rate.setScale(4, RoundingMode.HALF_UP).stripTrailingZeros();
    }

    private String number() {
        return notBlank(proposal.getProposalNumber()) ? proposal.getProposalNumber()
                : "DEV-" + proposal.getId().toString().substring(0, 8).toUpperCase(Locale.ROOT);
    }

    private LocalDate issueDate() {
        if (proposal.getCreatedAt() != null) return proposal.getCreatedAt().atZone(CASABLANCA).toLocalDate();
        return LocalDate.now(CASABLANCA);
    }

    private String issuerName() {
        if (b != null && notBlank(b.legalName())) return b.legalName();
        return org != null && notBlank(org.getName()) ? org.getName() : "Bento CRM";
    }

    /** The name in the header, without the legal form: "Bento Solutions" for "Bento Solutions SARL". */
    private String issuerTradeName() {
        String name = issuerName();
        String trimmed = name.replaceFirst("(?i)\\s+(SARL\\s*AU|SARL|SA|SAS|SNC|SUARL)$", "");
        return trimmed.isBlank() ? name : trimmed;
    }

    private Image logo() {
        if (b == null || b.logo() == null) return null;
        try {
            Image image = Image.getInstance(b.logo());
            image.scaleToFit(110, 50);
            return image;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * The IBAN of a 24-digit Moroccan RIB: "MA", two check digits (98 minus the remainder of the
     * RIB followed by M=22 A=10 00, divided by 97), then the RIB. Null when the RIB is not 24 digits.
     */
    static String moroccanIban(String ribDigits) {
        if (ribDigits == null || !ribDigits.matches("\\d{24}")) return null;
        int check = 98 - new BigInteger(ribDigits + "221000").mod(BigInteger.valueOf(97)).intValue();
        return String.format("MA%02d%s", check, ribDigits);
    }

    // ------------------------------------------------------------------ helpers

    private static PdfPTable table(float[] widths) {
        PdfPTable t = new PdfPTable(widths.length);
        t.setWidthPercentage(100);
        try {
            t.setWidths(widths);
        } catch (Exception ignored) {
            // the widths always match the column count
        }
        return t;
    }

    private static PdfPCell plain() {
        PdfPCell c = new PdfPCell();
        c.setBorder(Rectangle.NO_BORDER);
        c.setPadding(0);
        return c;
    }

    private static PdfPCell plain(Phrase p) {
        PdfPCell c = new PdfPCell(p);
        c.setBorder(Rectangle.NO_BORDER);
        c.setPadding(0);
        return c;
    }

    private static PdfPCell card(Color fill, Color border) {
        PdfPCell c = plain();
        c.setCellEvent(new RoundedBox(fill, border, 7));
        c.setPaddingLeft(17);
        c.setPaddingRight(17);
        c.setPaddingTop(11);
        c.setPaddingBottom(13);
        return c;
    }

    private Paragraph label(String text) {
        Chunk c = new Chunk(text, font(true, 7.5f, accent));
        c.setCharacterSpacing(1.3f);
        return new Paragraph(new Phrase(12, c));
    }

    private static Paragraph para(String text, Font font, float leading, float spacingBefore) {
        Paragraph p = new Paragraph(leading, text, font);
        p.setSpacingBefore(spacingBefore);
        return p;
    }

    private static Font font(boolean bold, float size, Color color) {
        return FontFactory.getFont(bold ? FontFactory.HELVETICA_BOLD : FontFactory.HELVETICA, size, color);
    }

    private static Color mix(Color a, Color c, float t) {
        return new Color(Math.round(a.getRed() + (c.getRed() - a.getRed()) * t),
                Math.round(a.getGreen() + (c.getGreen() - a.getGreen()) * t),
                Math.round(a.getBlue() + (c.getBlue() - a.getBlue()) * t));
    }

    static String money(BigDecimal val) {
        DecimalFormatSymbols symbols = DecimalFormatSymbols.getInstance(Locale.FRANCE);
        // A plain no-break space: the base fonts cannot draw the narrow one French grouping uses.
        symbols.setGroupingSeparator('\u00A0');
        return new DecimalFormat("#,##0.00", symbols).format(val == null ? BigDecimal.ZERO : val);
    }

    private static String percent(BigDecimal rate) {
        return rate.multiply(new BigDecimal("100")).stripTrailingZeros().toPlainString() + "\u00A0%";
    }

    private static BigDecimal decimal(Object val, BigDecimal def) {
        if (val == null) return def;
        if (val instanceof BigDecimal d) return d;
        if (val instanceof Number n) return new BigDecimal(n.toString());
        try {
            return new BigDecimal(val.toString().trim().replace(',', '.'));
        } catch (Exception e) {
            return def;
        }
    }

    private static List<String> splitLines(String text) {
        List<String> out = new ArrayList<>();
        if (text == null) return out;
        for (String l : text.strip().split("\\R")) if (!l.isBlank()) out.add(l.strip());
        return out;
    }

    /** The town of an address: its last line, or what follows its last comma. */
    private static String cityOf(String address) {
        List<String> lines = splitLines(address);
        if (lines.isEmpty()) return null;
        String last = lines.get(lines.size() - 1);
        if (lines.size() > 1) return last;
        int comma = last.lastIndexOf(',');
        return comma >= 0 ? last.substring(comma + 1).strip() : null;
    }

    private static String capitalize(String s) {
        return s == null || s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    private static String str(Object o) {
        return o == null || o.toString().isBlank() ? null : o.toString().strip();
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }

    private static String prefixed(String prefix, String value) {
        return notBlank(value) ? prefix + value.strip() : null;
    }

    private static String join(String sep, String... parts) {
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (!notBlank(p)) continue;
            if (!sb.isEmpty()) sb.append(sep);
            sb.append(p.strip());
        }
        return sb.isEmpty() ? null : sb.toString();
    }
}
