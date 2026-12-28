package com.bento.crm.common.pdf;

import com.bento.crm.organization.model.Organization;
import com.bento.crm.partner.model.CustomerCard;
import com.bento.crm.partner.model.Partner;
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
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The layout the devis and the invoice share, so the two read as one family: a gradient rule, the
 * logo and company beside a large title with its number and dates, the issuer and client cards, the
 * lines table, the accent total, the bank details card and the legal footer on every page.
 *
 * <p>Only what the organization filled in is printed: a missing ICE, RIB or logo leaves its line
 * out, it is never invented. The IBAN is computed from the Moroccan RIB (ISO 13616 check digits)
 * and the SWIFT code is printed only for the banks whose code it is certain of.</p>
 */
abstract class CommercialPdf {

    static final ZoneId CASABLANCA = ZoneId.of("Africa/Casablanca");
    static final DateTimeFormatter DATE_FR = DateTimeFormatter.ofPattern("dd/MM/yyyy");
    static final BigDecimal DEFAULT_VAT = new BigDecimal("0.20");

    static final Color DEFAULT_ACCENT = new Color(26, 108, 240);
    static final Color NAVY = new Color(14, 42, 75);
    static final Color INK = new Color(17, 31, 54);
    static final Color TEXT = new Color(75, 88, 108);
    static final Color MUTED = new Color(120, 133, 152);
    static final Color CARD_BG = new Color(244, 247, 252);
    static final Color CARD_BORDER = new Color(220, 227, 238);
    static final Color RULE = new Color(222, 228, 237);

    /** Bank code (first three digits of the RIB) to SWIFT, for the banks this is certain of. */
    static final Map<String, String> SWIFT_BY_BANK = Map.of(
            "007", "BCMAMAMC",   // Attijariwafa bank
            "011", "BMCEMAMC",   // Bank of Africa
            "013", "BMCIMAMC",   // BMCI
            "021", "CDMAMAMC",   // Crédit du Maroc
            "022", "SGMBMAMC",   // Société Générale Maroc
            "230", "CIHMMAMC");  // CIH Bank

    /** The width between the margins of the A4 page. */
    private static final float CONTENT_WIDTH = PageSize.A4.getWidth() - 88;

    final Partner client;
    final CustomerCard card;
    final Organization org;
    final InvoiceBranding b;
    final Color accent;

    CommercialPdf(Partner client, CustomerCard card, Organization org, InvoiceBranding branding) {
        this.client = client;
        this.card = card;
        this.org = org;
        this.b = branding;
        this.accent = branding != null && branding.accent() != null ? branding.accent() : DEFAULT_ACCENT;
    }

    // ------------------------------------------------------------------ layout

    /** The blocks between the header and the end of the document. */
    abstract void body(Document document) throws Exception;

    /** The large title, "DEVIS" or "FACTURE". */
    abstract String title();

    /** The number and dates under the title, label then value. */
    abstract List<String[]> meta();

    /** What the document is called in the PDF's properties. */
    abstract String documentName();

    /** How many footer lines the company, its identifiers and the custom footer text may take. */
    abstract int maxFooterLines();

    /** Whether a document of a single page is numbered too. */
    abstract boolean numbersSinglePage();

    final byte[] render() throws Exception {
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            List<Phrase> footer = footerLines();
            float bottom = 34 + 12 * footer.size() + 12;
            Document document = new Document(PageSize.A4, 44, 44, 46, bottom);
            PdfWriter writer = PdfWriter.getInstance(document, out);
            writer.setPageEvent(new PageDecor(footer));
            document.addTitle(documentName());
            document.addAuthor(issuerName());
            document.open();
            document.add(header());
            body(document);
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
        float size = titleSize(title());
        Paragraph title = para(title(), font(true, size, accent), size, 0);
        title.setAlignment(Element.ALIGN_RIGHT);
        right.addElement(title);
        PdfPTable meta = table(new float[]{55, 45});
        meta.setSpacingBefore(8);
        for (String[] row : meta()) metaRow(meta, row[0], row[1]);
        right.addElement(meta);
        t.addCell(right);
        return t;
    }

    /** 30 when the title fits the column on one line, less for a long one ("FACTURE D'ACOMPTE"), down to 18 on two lines. */
    private static float titleSize(String title) {
        return Math.max(18, fit(title, 30, CONTENT_WIDTH * 0.4f));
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

    /** The two cards: the organization on the left, the partner (who) on the right with its extra last lines. */
    final PdfPTable parties(String issuerLabel, String clientLabel, ClientIdentity who, String industry, List<String> extra) {
        PdfPTable t = table(new float[]{48.6f, 2.8f, 48.6f});
        t.setSpacingAfter(12);

        PdfPCell issuer = card(CARD_BG, CARD_BORDER);
        issuer.addElement(label(issuerLabel));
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
        c.addElement(label(clientLabel));
        c.addElement(para(who.name(), font(true, 11.5f, INK), 15, 9));
        Font f = font(false, 9.5f, TEXT);
        List<String> body = new ArrayList<>();
        if (industry != null) body.add(industry);
        body.addAll(who.address());
        if (who.attention() != null) body.add("À l'attention de " + who.attention());
        if (client != null) {
            String contact = join(" · ", prefixed("Tél. ", client.getPhone()), client.getEmail());
            if (contact != null) body.add(contact);
        }
        for (int i = 0; i < body.size(); i++) c.addElement(para(body.get(i), f, 14, i == 0 ? 5 : 0));
        Font small = font(false, 8.5f, TEXT);
        if (who.ice() != null) c.addElement(para("ICE " + who.ice(), small, 13, 7));
        if (who.rc() != null) c.addElement(para("RC " + who.rc(), small, 13, who.ice() == null ? 7 : 0));
        for (int i = 0; i < extra.size(); i++) {
            c.addElement(para(extra.get(i), small, 13, i == 0 && who.ice() == null && who.rc() == null ? 7 : 0));
        }
        t.addCell(c);
        return t;
    }

    /** The lines with their bullet points; the quantity and unit price columns when detailed, the VAT rate when asked. */
    final PdfPTable items(List<Line> lines, boolean detailed, boolean withRate) {
        PdfPTable t = withRate ? table(new float[]{7, 41, 9, 15, 10, 18})
                : detailed ? table(new float[]{7, 51, 9, 15, 18}) : table(new float[]{7, 68, 25});
        t.setHeaderRows(1);
        t.setTableEvent(new HeaderBand(NAVY));
        t.setSpacingAfter(12);

        headerCell(t, "#", Element.ALIGN_CENTER);
        headerCell(t, "DÉSIGNATION", Element.ALIGN_LEFT);
        if (detailed) {
            headerCell(t, "QTÉ", Element.ALIGN_CENTER);
            headerCell(t, "P.U. HT", Element.ALIGN_RIGHT);
        }
        if (withRate) headerCell(t, "TVA", Element.ALIGN_CENTER);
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
            if (withRate) rowCell(t, new Phrase(percent(l.vatRate), font(false, 10, INK)), Element.ALIGN_CENTER);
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

    /** The accent box with the amount to pay; a compact label takes less room beside a long one. */
    final PdfPTable grandTotal(String label, BigDecimal amount, boolean compact) {
        PdfPTable grand = table(new float[]{42, 58});
        grand.setSpacingBefore(8);
        PdfPCell holder = plain();
        holder.setColspan(2);
        holder.setCellEvent(new RoundedBox(accent, null, 6));
        // A label longer than "Total TTC" is smaller, which keeps it on one line.
        PdfPTable inner = table(compact ? new float[]{43, 57} : new float[]{42, 58});
        float width = CONTENT_WIDTH * 0.44f;
        PdfPCell gl = plain(new Phrase(label, font(true, compact ? fit(label, 10.5f, width * 0.43f - 20) : 13, Color.WHITE)));
        gl.setBorder(Rectangle.RIGHT);
        gl.setBorderColor(mix(accent, Color.WHITE, 0.3f));
        gl.setBorderWidth(0.75f);
        gl.setPadding(12);
        gl.setPaddingLeft(16);
        if (compact) {
            gl.setPaddingRight(4);
            gl.setVerticalAlignment(Element.ALIGN_MIDDLE);
        }
        inner.addCell(gl);
        String value = money(amount) + " MAD";
        PdfPCell gv = plain(new Phrase(value, font(true, fit(value, 13, width * (compact ? 0.57f : 0.58f) - 28), Color.WHITE)));
        gv.setVerticalAlignment(Element.ALIGN_MIDDLE);
        gv.setHorizontalAlignment(Element.ALIGN_RIGHT);
        gv.setPadding(12);
        gv.setPaddingRight(16);
        inner.addCell(gv);
        holder.addElement(inner);
        grand.addCell(holder);
        return grand;
    }

    final void totalRow(PdfPTable rows, String label, String value) {
        totalRow(rows, label, value, 10, 0.45f);
    }

    /** A total with its label in the given size; share is the part of the row the amount has, on one line. */
    final void totalRow(PdfPTable rows, String label, String value, float size, float share) {
        PdfPCell l = new PdfPCell(new Phrase(label, font(false, size, INK)));
        PdfPCell v = new PdfPCell(new Phrase(value, font(true, fit(value, 10, CONTENT_WIDTH * 0.44f * share - 16), INK)));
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

    /** "RÈGLEMENT PAR VIREMENT" with the RIB of the invoice template; an empty cell when none is saved. */
    final PdfPCell bankCard() {
        String rib = b != null && notBlank(b.rib()) ? b.rib().strip() : null;
        if (rib == null) return plain();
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
        return bank;
    }

    final void kvRow(PdfPTable kv, String key, String value) {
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
            String rest = join(" · ",
                    notBlank(b.capital()) ? "au capital de " + b.capital() : null,
                    prefixed("Siège social : ", b.address() == null ? null : String.join(", ", splitLines(b.address()))));
            boolean capital = rest != null && rest.startsWith("au capital");
            lines.addAll(wrapped(issuerName(), rest == null ? "" : (capital ? " " : " · ") + rest, bold, f));
            String ids = join(" · ", prefixed("RC ", b.rc()), prefixed("IF ", b.ifNumber()), prefixed("TP ", b.patente()),
                    prefixed("ICE ", b.ice()), prefixed("CNSS ", b.cnss()), prefixed("Tél. ", b.phone()), b.email(), b.website());
            if (ids != null) lines.addAll(wrapped("", ids, bold, f));
            int used = ids == null ? 1 : 2;
            if (notBlank(b.footer())) {
                for (String l : splitLines(b.footer())) {
                    if (used++ >= maxFooterLines()) break;
                    lines.add(new Phrase(l, f));
                }
            }
        }
        if (lines.isEmpty()) lines.add(new Phrase("Document émis par " + issuerName() + ".", f));
        return lines;
    }

    /** One footer line, or several split between its " · " parts when it is wider than the page. */
    private static List<Phrase> wrapped(String name, String rest, Font bold, Font f) {
        List<Phrase> out = new ArrayList<>();
        Phrase line = new Phrase();
        float width = 0;
        if (!name.isEmpty()) {
            Chunk c = new Chunk(name, bold);
            line.add(c);
            width = c.getWidthPoint();
        }
        String text = "";
        for (String part : rest.split("(?= · )")) {
            if (width + new Chunk(text + part, f).getWidthPoint() > CONTENT_WIDTH && (width > 0 || !text.isEmpty())) {
                line.add(new Chunk(text, f));
                out.add(line);
                line = new Phrase();
                width = 0;
                text = part.replaceFirst("^ · ", "");
            } else {
                text += part;
            }
        }
        if (!text.isEmpty()) line.add(new Chunk(text, f));
        out.add(line);
        return out;
    }

    /** The gradient rule at the top and the legal footer at the bottom of every page; "Page n / N". */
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
            if (total < 2 && !numbersSinglePage()) return;
            Font f = font(false, 7.5f, MUTED);
            for (int i = 0; i < total; i++) {
                ColumnText.showTextAligned(pageNumbers.get(i), Element.ALIGN_RIGHT,
                        new Phrase("Page " + (i + 1) + " / " + total, f), 60, 2, 0);
            }
        }
    }

    /** A rounded rectangle behind the cell: filled, outlined, or both; dashed for the signature box. */
    record RoundedBox(Color fill, Color border, float radius, boolean dashed) implements PdfPCellEvent {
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
    record AccentBar(Color color) implements PdfPCellEvent {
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

    record Line(String product, String description, BigDecimal qty, BigDecimal unitPrice, BigDecimal vatRate) {
        BigDecimal total() {
            return qty.multiply(unitPrice).setScale(2, RoundingMode.HALF_UP);
        }
    }

    static BigDecimal vatRate(Map<String, Object> line) {
        Object raw = line.get("vatRate") != null ? line.get("vatRate") : line.get("taxRate");
        BigDecimal rate = decimal(raw, DEFAULT_VAT);
        if (rate.compareTo(BigDecimal.ONE) > 0) rate = rate.movePointLeft(2);
        return rate.setScale(4, RoundingMode.HALF_UP).stripTrailingZeros();
    }

    final String issuerName() {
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

    static PdfPTable table(float[] widths) {
        PdfPTable t = new PdfPTable(widths.length);
        t.setWidthPercentage(100);
        try {
            t.setWidths(widths);
        } catch (Exception ignored) {
            // the widths always match the column count
        }
        return t;
    }

    static PdfPCell plain() {
        PdfPCell c = new PdfPCell();
        c.setBorder(Rectangle.NO_BORDER);
        c.setPadding(0);
        return c;
    }

    static PdfPCell plain(Phrase p) {
        PdfPCell c = new PdfPCell(p);
        c.setBorder(Rectangle.NO_BORDER);
        c.setPadding(0);
        return c;
    }

    static PdfPCell card(Color fill, Color border) {
        PdfPCell c = plain();
        c.setCellEvent(new RoundedBox(fill, border, 7));
        c.setPaddingLeft(17);
        c.setPaddingRight(17);
        c.setPaddingTop(11);
        c.setPaddingBottom(13);
        return c;
    }

    final Paragraph label(String text) {
        Chunk c = new Chunk(text, font(true, 7.5f, accent));
        c.setCharacterSpacing(1.3f);
        return new Paragraph(new Phrase(12, c));
    }

    static Paragraph para(String text, Font font, float leading, float spacingBefore) {
        Paragraph p = new Paragraph(leading, text, font);
        p.setSpacingBefore(spacingBefore);
        return p;
    }

    static Font font(boolean bold, float size, Color color) {
        return FontFactory.getFont(bold ? FontFactory.HELVETICA_BOLD : FontFactory.HELVETICA, size, color);
    }

    /** The font size, at most max, at which bold text fits the width on one line. */
    static float fit(String text, float max, float width) {
        float natural = font(true, max, INK).getCalculatedBaseFont(true).getWidthPoint(text, max);
        return natural <= width ? max : (float) Math.floor(max * width / natural * 10) / 10;
    }

    static Color mix(Color a, Color c, float t) {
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

    static String percent(BigDecimal rate) {
        return rate.multiply(new BigDecimal("100")).stripTrailingZeros().toPlainString() + "\u00A0%";
    }

    static BigDecimal decimal(Object val, BigDecimal def) {
        if (val == null) return def;
        if (val instanceof BigDecimal d) return d;
        if (val instanceof Number n) return new BigDecimal(n.toString());
        try {
            return new BigDecimal(val.toString().trim().replace(',', '.'));
        } catch (Exception e) {
            return def;
        }
    }

    static List<String> splitLines(String text) {
        List<String> out = new ArrayList<>();
        if (text == null) return out;
        for (String l : text.strip().split("\\R")) if (!l.isBlank()) out.add(l.strip());
        return out;
    }

    /** The town of an address: its last line, or what follows its last comma. */
    static String cityOf(String address) {
        List<String> lines = splitLines(address);
        if (lines.isEmpty()) return null;
        String last = lines.get(lines.size() - 1);
        if (lines.size() > 1) return last;
        int comma = last.lastIndexOf(',');
        return comma >= 0 ? last.substring(comma + 1).strip() : null;
    }

    static String capitalize(String s) {
        return s == null || s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    static String str(Object o) {
        return o == null || o.toString().isBlank() ? null : o.toString().strip();
    }

    static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }

    static String prefixed(String prefix, String value) {
        return notBlank(value) ? prefix + value.strip() : null;
    }

    static String join(String sep, String... parts) {
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (!notBlank(p)) continue;
            if (!sb.isEmpty()) sb.append(sep);
            sb.append(p.strip());
        }
        return sb.isEmpty() ? null : sb.toString();
    }
}
