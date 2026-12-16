package com.bento.crm.payroll;

import com.lowagie.text.*;
import com.lowagie.text.pdf.PdfPCell;
import com.lowagie.text.pdf.PdfPTable;
import com.lowagie.text.pdf.PdfWriter;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.awt.Color;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.text.NumberFormat;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.time.format.TextStyle;
import java.util.Locale;

/**
 * The monthly IR summary to go with the payment (CGI art. 174-I: the bordereau-avis states the period, the name,
 * address and profession of the withholder, the total of payments made and the total withheld). The payment itself is
 * made on Simpl-IR (art. 169); this page is Bento's record of it, to date and sign.
 */
@Service
@RequiredArgsConstructor
public class DeclarationPdfService {

    private static final Color INK = new Color(15, 23, 42);
    private static final Color MUTED = new Color(100, 116, 139);
    private static final Color RULE = new Color(226, 232, 240);
    private static final Font TITLE = FontFactory.getFont(FontFactory.HELVETICA_BOLD, 14, INK);
    private static final Font BOLD = FontFactory.getFont(FontFactory.HELVETICA_BOLD, 9, INK);
    private static final Font BODY = FontFactory.getFont(FontFactory.HELVETICA, 9, Color.DARK_GRAY);
    private static final Font SMALL = FontFactory.getFont(FontFactory.HELVETICA, 7.5f, MUTED);
    private static final Locale FR = Locale.FRANCE;

    private final PayrollDeclarationService declarations;

    public PayslipPdfService.File ir(String period) {
        DeclarationDtos.Ir ir = declarations.ir(period);
        if (!ir.state().payrollValidated()) throw new IllegalArgumentException("Validate the payroll of " + period + " first");
        YearMonth ym = YearMonth.parse(ir.state().period());
        DeclarationDtos.Employer e = ir.employer();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Document doc = new Document(PageSize.A4, 42, 42, 42, 42);
        PdfWriter.getInstance(doc, out);
        doc.open();
        doc.add(new Paragraph("Bordereau-avis de versement", TITLE));
        doc.add(new Paragraph("Retenues à la source sur traitements et salaires (CGI art. 174-I)", BODY));
        doc.add(new Paragraph(" ", SMALL));

        PdfPTable t = new PdfPTable(new float[]{2.2f, 3.8f});
        t.setWidthPercentage(100);
        row(t, "Période des retenues", ym.getMonth().getDisplayName(TextStyle.FULL, FR) + " " + ym.getYear());
        row(t, "Retenant (raison sociale)", e.name());
        row(t, "Adresse", e.address());
        row(t, "Profession", e.activity());
        row(t, "Identifiant fiscal (IF)", e.fiscalId());
        row(t, "ICE", e.ice());
        row(t, "Nombre de salariés", String.valueOf(ir.employees()));
        row(t, "Total des paiements effectués", money(ir.paid()));
        row(t, "dont revenu brut imposable", money(ir.grossTaxable()));
        row(t, "Total des retenues opérées (IR)", money(ir.ir()));
        row(t, "À verser avant le", ir.state().dueDate().format(DateTimeFormatter.ofPattern("dd/MM/yyyy")));
        if (ir.state().paidOn() != null) {
            row(t, "Versé le", ir.state().paidOn().format(DateTimeFormatter.ofPattern("dd/MM/yyyy")));
            row(t, "Moyen de paiement", switch (String.valueOf(ir.state().paymentMethod())) {
                case "ES" -> "Espèces"; case "CH" -> "Chèque"; case "SIR" -> "Télépaiement (Simpl-IR)"; default -> "";
            });
            row(t, "N° de quittance", ir.state().receiptNumber());
        }
        doc.add(t);
        doc.add(new Paragraph(" ", SMALL));
        doc.add(new Paragraph("Date et signature du retenant :", BODY));
        doc.add(new Paragraph(" \n \n \n", BODY));
        doc.add(new Paragraph("Établi par Bento à partir de la paie validée du mois. Le versement se fait par voie électronique (Simpl-IR, CGI art. 169) ;"
                + " ce document en garde la trace et ne remplace pas le formulaire en ligne.", SMALL));
        doc.close();
        return new PayslipPdfService.File("ir-" + ym + ".pdf", out.toByteArray());
    }

    private static void row(PdfPTable t, String label, String value) {
        t.addCell(cell(label, BOLD));
        t.addCell(cell(value == null || value.isBlank() ? "—" : value, BODY));
    }

    private static PdfPCell cell(String text, Font f) {
        PdfPCell c = new PdfPCell(new Phrase(text, f));
        c.setBorderColor(RULE);
        c.setPadding(6);
        return c;
    }

    private static String money(BigDecimal v) {
        NumberFormat f = NumberFormat.getNumberInstance(FR);
        f.setMinimumFractionDigits(2);
        f.setMaximumFractionDigits(2);
        return f.format(v == null ? BigDecimal.ZERO : v) + " MAD";
    }
}
