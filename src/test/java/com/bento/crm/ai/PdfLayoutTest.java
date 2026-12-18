package com.bento.crm.ai;

import com.lowagie.text.Document;
import com.lowagie.text.Element;
import com.lowagie.text.Font;
import com.lowagie.text.PageSize;
import com.lowagie.text.Paragraph;
import com.lowagie.text.Phrase;
import com.lowagie.text.pdf.PdfPCell;
import com.lowagie.text.pdf.PdfPTable;
import com.lowagie.text.pdf.PdfWriter;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class PdfLayoutTest {

    /** A statement as banks print them: a table whose amounts sit under Débit or Crédit. */
    public static byte[] statement(String[][] rows) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Document doc = new Document(PageSize.A4);
        PdfWriter.getInstance(doc, out);
        doc.open();
        Font font = new Font(Font.HELVETICA, 8);
        doc.add(new Paragraph("ATTIJARIWAFA BANK - RELEVE DE COMPTE du 01/11/2026 au 30/11/2026", font));
        doc.add(new Paragraph("RIB 007 780 0001234500000386 12     ANCIEN SOLDE AU 31/10/2026 : 10 000,00", font));
        PdfPTable table = new PdfPTable(new float[]{12, 46, 12, 15, 15});
        table.setWidthPercentage(100);
        table.setSpacingBefore(10);
        for (String h : new String[]{"Date", "Libellé", "Valeur", "Débit", "Crédit"}) table.addCell(cell(h, font, false));
        for (String[] r : rows) {
            for (int i = 0; i < r.length; i++) table.addCell(cell(r[i], font, i >= 3));
        }
        doc.add(table);
        doc.add(new Paragraph("NOUVEAU SOLDE AU 30/11/2026 : 12 300,00", font));
        doc.close();
        return out.toByteArray();
    }

    private static PdfPCell cell(String text, Font font, boolean right) {
        PdfPCell c = new PdfPCell(new Phrase(text, font));
        c.setHorizontalAlignment(right ? Element.ALIGN_RIGHT : Element.ALIGN_LEFT);
        return c;
    }

    @Test
    void amountsStayUnderTheirColumn() throws Exception {
        List<String> pages = PdfLayout.pages(statement(new String[][]{
                {"02/11", "VIREMENT RECU CLIENT ATLAS", "02/11", "", "4 800,00"},
                {"05/11", "PRELEVEMENT MAROC TELECOM", "05/11", "500,00", ""},
                {"12/11", "PAIEMENT CARTE", "12/11", "2 000,00", ""},
        }));
        assertThat(pages).hasSize(1);
        String[] lines = pages.get(0).split("\n");
        String header = line(lines, "Libellé");
        int debit = header.indexOf("Débit"), credit = header.indexOf("Crédit");
        assertThat(debit).isPositive();
        assertThat(credit).isGreaterThan(debit);
        // Right-aligned amounts end near the right edge of their column: past Débit's start, and before or after Crédit's.
        assertThat(line(lines, "ATLAS").indexOf("4 800,00")).isGreaterThan(credit - 4);
        assertThat(line(lines, "TELECOM").indexOf("500,00")).isBetween(debit - 4, credit - 4);
        assertThat(line(lines, "CARTE").indexOf("2 000,00")).isBetween(debit - 4, credit - 4);
        assertThat(pages.get(0)).contains("ANCIEN SOLDE AU 31/10/2026 : 10 000,00").contains("NOUVEAU SOLDE");
        assertThat(PdfLayout.looksScanned(pages)).isFalse();
        System.out.println(pages.get(0));
    }

    @Test
    void somethingThatIsNotAPdfGivesNoPages() {
        assertThat(PdfLayout.pages("not a pdf".getBytes())).isEmpty();
        assertThat(PdfLayout.looksScanned(List.of(""))).isTrue();
    }

    private static String line(String[] lines, String containing) {
        for (String l : lines) if (l.contains(containing)) return l;
        throw new AssertionError("no line with " + containing);
    }
}
