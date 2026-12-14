package com.bento.crm.payroll;

import com.bento.crm.common.context.TenantContext;
import com.bento.crm.common.exception.ResourceNotFoundException;
import com.lowagie.text.Document;
import com.lowagie.text.Element;
import com.lowagie.text.Font;
import com.lowagie.text.FontFactory;
import com.lowagie.text.PageSize;
import com.lowagie.text.Paragraph;
import com.lowagie.text.Phrase;
import com.lowagie.text.Rectangle;
import com.lowagie.text.pdf.PdfPCell;
import com.lowagie.text.pdf.PdfPTable;
import com.lowagie.text.pdf.PdfWriter;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.awt.Color;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.time.format.TextStyle;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * The bulletin de paie in French (OpenPDF, already used for invoices): the employer (name, address, CNSS number),
 * the employee (name, CIN, CNSS number, job, hire date, family situation), the period, every gain, every deduction
 * with its base and rate, the net pay and the payment date, and the employer contributions for information.
 */
@Service
@RequiredArgsConstructor
public class PayslipPdfService {

    private static final Color INK = new Color(15, 23, 42);
    private static final Color MUTED = new Color(100, 116, 139);
    private static final Color RULE = new Color(226, 232, 240);
    private static final Color BAND = new Color(248, 250, 252);
    private static final Font TITLE = FontFactory.getFont(FontFactory.HELVETICA_BOLD, 15, INK);
    private static final Font BOLD = FontFactory.getFont(FontFactory.HELVETICA_BOLD, 8.5f, INK);
    private static final Font BODY = FontFactory.getFont(FontFactory.HELVETICA, 8.5f, Color.DARK_GRAY);
    private static final Font SMALL = FontFactory.getFont(FontFactory.HELVETICA, 7.5f, MUTED);
    private static final Font NET = FontFactory.getFont(FontFactory.HELVETICA_BOLD, 12, INK);
    private static final Locale FR = Locale.FRANCE;
    private static final Map<String, String> MARITAL = Map.of("SINGLE", "Célibataire", "MARRIED", "Marié(e)",
            "DIVORCED", "Divorcé(e)", "WIDOWED", "Veuf(ve)");
    private static final Map<String, String> WARNINGS = Map.of("BELOW_SMIG", "salaire de base inférieur au SMIG",
            "CHECK_EXEMPTION", "contrat pouvant bénéficier d'exonérations : à vérifier",
            "MISSING_CIN", "CIN manquante", "MISSING_CNSS_NUMBER", "n° CNSS manquant");

    private final JdbcTemplate jdbc;
    private final PayrollCalcService calcs;

    record Employer(String name, String address, String cnss) {}

    public record File(String name, byte[] content) {}

    /** One payslip of the run. */
    public File payslip(UUID runId, UUID payslipId) {
        UUID orgId = TenantContext.getCurrentOrganizationId();
        PayrollDtos.CalcRun run = calcs.get(runId);
        PayrollDtos.CalcPayslip slip = run.payslips().stream().filter(p -> p.id().equals(payslipId)).findFirst()
                .orElseThrow(() -> new ResourceNotFoundException("Payslip not found"));
        return new File(fileName(run, slip), render(employer(orgId), run, slip));
    }

    /** Every payslip of the run in one ZIP. */
    public File zip(UUID runId) {
        UUID orgId = TenantContext.getCurrentOrganizationId();
        PayrollDtos.CalcRun run = calcs.get(runId);
        Employer employer = employer(orgId);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            for (PayrollDtos.CalcPayslip slip : run.payslips()) {
                zip.putNextEntry(new ZipEntry(fileName(run, slip)));
                zip.write(render(employer, run, slip));
                zip.closeEntry();
            }
        } catch (IOException e) {
            throw new IllegalStateException("The payslips could not be zipped", e);
        }
        return new File("bulletins-de-paie-" + run.period() + ".zip", out.toByteArray());
    }

    private Employer employer(UUID orgId) {
        List<Employer> t = jdbc.query("""
                SELECT COALESCE(NULLIF(t.legal_name, ''), o.name) AS name, t.address, t.cnss
                FROM organization o LEFT JOIN invoice_template t ON t.organization_id = o.id AND t.deleted_at IS NULL
                WHERE o.id = ?
                """, (rs, i) -> new Employer(rs.getString("name"), rs.getString("address"), rs.getString("cnss")), orgId);
        return t.isEmpty() ? new Employer("", null, null) : t.get(0);
    }

    static String fileName(PayrollDtos.CalcRun run, PayrollDtos.CalcPayslip slip) {
        String name = java.text.Normalizer.normalize(slip.employeeName(), java.text.Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "").replaceAll("[^A-Za-z0-9]+", "-").replaceAll("(^-|-$)", "").toLowerCase(Locale.ROOT);
        return "bulletin-" + run.period() + "-" + name + "-" + slip.id().toString().substring(0, 4) + ".pdf";
    }

    byte[] render(Employer employer, PayrollDtos.CalcRun run, PayrollDtos.CalcPayslip s) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Document doc = new Document(PageSize.A4, 36, 36, 36, 36);
        PdfWriter.getInstance(doc, out);
        doc.open();
        YearMonth month = YearMonth.parse(run.period());
        String periodLabel = month.getMonth().getDisplayName(TextStyle.FULL, FR) + " " + month.getYear();

        PdfPTable head = new PdfPTable(new float[]{1.2f, 1f});
        head.setWidthPercentage(100);
        PdfPCell left = cell(null, Rectangle.NO_BORDER);
        left.addElement(new Paragraph("BULLETIN DE PAIE", TITLE));
        left.addElement(new Paragraph("Période : " + capitalize(periodLabel) + " (du " + date(month.atDay(1)) + " au "
                + date(month.atEndOfMonth()) + ")", BODY));
        left.addElement(new Paragraph("Date de paiement : " + date(run.paymentDate()), BODY));
        head.addCell(left);
        PdfPCell right = cell(null, Rectangle.BOX);
        right.setBorderColor(RULE);
        right.setPadding(6);
        right.addElement(new Paragraph("EMPLOYEUR", SMALL));
        right.addElement(new Paragraph(nz(employer.name()), BOLD));
        if (employer.address() != null) right.addElement(new Paragraph(employer.address(), BODY));
        right.addElement(new Paragraph("N° d'affiliation CNSS : " + orMissing(employer.cnss()), BODY));
        head.addCell(right);
        doc.add(head);
        doc.add(spacer());

        PdfPTable who = new PdfPTable(new float[]{1, 1, 1, 1});
        who.setWidthPercentage(100);
        info(who, "Salarié", s.employeeName());
        info(who, "Emploi", nz(s.jobTitle()));
        info(who, "CIN", orMissing(s.cin()));
        info(who, "N° d'immatriculation CNSS", orMissing(s.cnssNumber()));
        info(who, "Date d'embauche", date(s.hireDate()));
        info(who, "Ancienneté", s.seniorityYears() + " an(s)");
        info(who, "Situation de famille", MARITAL.getOrDefault(s.maritalStatus() == null ? "" : s.maritalStatus(), "Non renseignée"));
        info(who, "Personnes à charge (IR)", String.valueOf(s.dependents()));
        info(who, "Contrat", nz(s.contractType()));
        info(who, "Salaire de base mensuel", amount(s.baseSalary()));
        info(who, "Jours rémunérés", s.daysWorked() + " / " + s.daysInMonth());
        info(who, "N° CIMR", s.cimrNumber() == null ? "—" : s.cimrNumber());
        if (s.daysPresent() != null) {
            // HR step 3: days present, paid leave taken and left, sick days split by who pays them (mandatory mentions).
            info(who, "Jours de présence", String.valueOf(s.daysPresent()));
            info(who, "Congés payés pris", days(s.paidLeaveDays()) + " j");
            info(who, "Solde de congés payés", s.paidLeaveBalance() == null ? "—" : days(s.paidLeaveBalance()) + " j");
            int sick = nz(s.sickDaysEmployer()) + nz(s.sickDaysCnss()) + nz(s.sickDaysUnpaid());
            info(who, "Arrêt maladie", sick == 0 ? "—" : sick + " j : carence payée " + nz(s.sickDaysEmployer()) + " j, non payée "
                    + nz(s.sickDaysUnpaid()) + " j, indemnisés CNSS " + nz(s.sickDaysCnss()) + " j");
        }
        doc.add(who);
        doc.add(spacer());

        // The three groups of the HR plan: the gross, the contributions and tax (both shares), then what is added to or
        // deducted from the net. Each line: base, rate (or number), gain, employee deduction, employer rate and share.
        PdfPTable t = new PdfPTable(new float[]{3.1f, 1.15f, 0.8f, 1.05f, 1.05f, 0.75f, 1.05f});
        t.setWidthPercentage(100);
        t.setHeaderRows(1);
        for (String h : List.of("Rubrique", "Base", "Taux / Nb", "À payer", "À retenir", "Taux pat.", "Part patronale")) {
            PdfPCell c = cell(new Phrase(h, BOLD), Rectangle.BOTTOM);
            c.setBackgroundColor(BAND);
            if (!h.equals("Rubrique")) c.setHorizontalAlignment(Element.ALIGN_RIGHT);
            t.addCell(c);
        }
        Map<String, PayrollDtos.PayslipLine> byCode = new java.util.HashMap<>();
        for (PayrollDtos.PayslipLine l : s.lines()) byCode.putIfAbsent(l.code(), l);

        section(t, "1. Éléments du salaire brut");
        for (PayrollDtos.PayslipLine l : s.lines()) {
            if (PayrollEngine.G_GROSS.equals(group(l)) && !PayrollEngine.INFO.equals(l.section())) row(t, l, l.amount(), null, null, null);
        }
        total(t, "Salaire brut imposable", s.gross(), null);

        section(t, "2. Cotisations et impôt sur le revenu");
        BigDecimal employerShare = BigDecimal.ZERO;
        for (Map.Entry<String, PayrollAccountService.Contribution> c : PayrollAccountService.CONTRIBUTIONS.entrySet()) {
            if (c.getKey().equals("IR")) continue;
            PayrollDtos.PayslipLine mine = c.getValue().employeeCode() == null ? null : byCode.get(c.getValue().employeeCode());
            BigDecimal erAmount = BigDecimal.ZERO;
            BigDecimal erRate = null;
            BigDecimal base = mine == null ? null : mine.base();
            for (String code : c.getValue().employerCodes()) {
                PayrollDtos.PayslipLine l = byCode.get(code);
                if (l == null) continue;
                erAmount = erAmount.add(l.amount());
                erRate = erRate == null ? l.rate() : erRate.add(l.rate() == null ? BigDecimal.ZERO : l.rate());
                if (base == null) base = l.base();
            }
            if ((mine == null || mine.amount().signum() == 0) && erAmount.signum() == 0) continue;
            employerShare = employerShare.add(erAmount);
            t.addCell(cell(new Phrase(c.getValue().label(), BODY), Rectangle.BOTTOM));
            t.addCell(right(base == null ? "" : amount(base), BODY));
            t.addCell(right(mine == null ? "" : rate(mine.rate()), BODY));
            t.addCell(right("", BODY));
            t.addCell(right(mine == null ? "" : amount(mine.amount()), BODY));
            t.addCell(right(rate(erRate), BODY));
            t.addCell(right(erAmount.signum() == 0 ? "" : amount(erAmount), BODY));
        }
        BigDecimal mineTotal = s.cnssEmployee().add(s.amoEmployee()).add(s.cimrEmployee() == null ? BigDecimal.ZERO : s.cimrEmployee());
        PdfPCell tl = cell(new Phrase("Total des cotisations", BOLD), Rectangle.BOTTOM);
        tl.setColspan(4);
        t.addCell(tl);
        t.addCell(right(amount(mineTotal), BOLD));
        t.addCell(right("", BOLD));
        t.addCell(right(amount(employerShare), BOLD));
        for (String code : List.of("PRO_EXPENSES", "IR_HOME_LOAN", "IR_PENSION", "NET_TAXABLE", "IR_BEFORE_FAMILY", "FAMILY_DEDUCTION")) {
            PayrollDtos.PayslipLine l = byCode.get(code);
            if (l == null) continue;
            if (code.equals("NET_TAXABLE")) total(t, l.label(), l.amount(), null);
            else row(t, l, null, null, null, null, true);
        }
        PayrollDtos.PayslipLine ir = byCode.get("IR");
        if (ir != null) row(t, ir, null, ir.amount(), null, null);

        List<PayrollDtos.PayslipLine> added = s.lines().stream()
                .filter(l -> PayrollEngine.G_ADD_TO_NET.equals(group(l)) && !PayrollEngine.INFO.equals(l.section())).toList();
        if (!added.isEmpty()) {
            section(t, "3. Éléments ajoutés au net (non imposables dans la limite de leur plafond)");
            for (PayrollDtos.PayslipLine l : added) row(t, l, l.amount(), null, null, null);
        }
        List<PayrollDtos.PayslipLine> deducted = s.lines().stream()
                .filter(l -> PayrollEngine.G_DEDUCT_FROM_NET.equals(group(l)) && !PayrollEngine.INFO.equals(l.section())).toList();
        if (!deducted.isEmpty()) {
            section(t, (added.isEmpty() ? "3" : "4") + ". Retenues sur le net");
            for (PayrollDtos.PayslipLine l : deducted) row(t, l, null, l.amount(), null, null);
        }
        doc.add(t);
        doc.add(spacer());

        PdfPTable net = new PdfPTable(new float[]{3, 1});
        net.setWidthPercentage(100);
        PdfPCell nl = cell(new Phrase("NET À PAYER", NET), Rectangle.BOX);
        nl.setBorderColor(INK);
        nl.setPadding(8);
        net.addCell(nl);
        PdfPCell nv = cell(new Phrase(amount(s.netPay()) + " MAD", NET), Rectangle.BOX);
        nv.setBorderColor(INK);
        nv.setPadding(8);
        nv.setHorizontalAlignment(Element.ALIGN_RIGHT);
        net.addCell(nv);
        doc.add(net);
        doc.add(spacer());

        PdfPTable cost = new PdfPTable(new float[]{1, 1, 1});
        cost.setWidthPercentage(100);
        info(cost, "Total versé au salarié (brut + éléments ajoutés au net)", amount(s.gross().add(s.nonTaxable())) + " MAD");
        info(cost, "Total charges patronales", amount(s.employerTotal()) + " MAD");
        info(cost, "Coût total employeur", amount(s.gross().add(s.nonTaxable()).add(s.employerTotal())) + " MAD");
        doc.add(cost);

        if (!s.warnings().isEmpty()) {
            doc.add(spacer());
            doc.add(new Paragraph("À vérifier : " + String.join(" ; ", s.warnings().stream().map(w -> WARNINGS.getOrDefault(w, w)).toList()),
                    SMALL));
        }
        doc.add(spacer());
        doc.add(new Paragraph("Les frais professionnels, les déductions, le net imposable et l'IR brut sont indiqués pour le calcul de "
                + "l'impôt et ne s'ajoutent pas au net. Bulletin établi par Bento" + (run.validatedAt() == null ? " (BROUILLON, non validé)" : "")
                + ". Dans votre intérêt, conservez ce bulletin sans limitation de durée.", SMALL));
        doc.close();
        return out.toByteArray();
    }

    private static void row(PdfPTable t, PayrollDtos.PayslipLine l, BigDecimal gain, BigDecimal deduction, BigDecimal erRate,
                            BigDecimal erAmount) {
        row(t, l, gain, deduction, erRate, erAmount, false);
    }

    private static void row(PdfPTable t, PayrollDtos.PayslipLine l, BigDecimal gain, BigDecimal deduction, BigDecimal erRate,
                            BigDecimal erAmount, boolean info) {
        Font f = info ? SMALL : BODY;
        t.addCell(cell(new Phrase(l.label() + (info ? " (pour mémoire : " + amount(l.amount()) + ")" : ""), f), Rectangle.BOTTOM));
        t.addCell(right(l.base() == null ? "" : amount(l.base()), f));
        t.addCell(right(l.rate() != null && l.quantity() != null && l.rate().compareTo(BigDecimal.ONE) > 0
                ? plain(l.quantity()) + " × " + amount(l.rate())
                : l.rate() != null ? rate(l.rate()) : l.quantity() != null ? plain(l.quantity()) : "", f));
        t.addCell(right(gain == null ? "" : amount(gain), f));
        t.addCell(right(deduction == null ? "" : amount(deduction), f));
        t.addCell(right(rate(erRate), f));
        t.addCell(right(erAmount == null ? "" : amount(erAmount), f));
    }

    /** A group's title across the table. */
    private static void section(PdfPTable t, String title) {
        PdfPCell c = cell(new Phrase(title, BOLD), Rectangle.BOTTOM);
        c.setColspan(7);
        c.setPaddingTop(7);
        t.addCell(c);
    }

    /** A subtotal (brut, net imposable): its amount sits in the "À payer" column, never under "À retenir". */
    private static void total(PdfPTable t, String label, BigDecimal amount, BigDecimal employer) {
        PdfPCell c = cell(new Phrase(label, BOLD), Rectangle.BOTTOM);
        c.setColspan(3);
        c.setBackgroundColor(BAND);
        t.addCell(c);
        PdfPCell v = right(amount(amount), BOLD);
        v.setBackgroundColor(BAND);
        t.addCell(v);
        PdfPCell empty = right("", BOLD);
        empty.setBackgroundColor(BAND);
        empty.setColspan(2);
        t.addCell(empty);
        PdfPCell er = right(employer == null ? "" : amount(employer), BOLD);
        er.setBackgroundColor(BAND);
        t.addCell(er);
    }

    /** The line's group; months calculated before V63 have none stored, so it is derived as the engine does. */
    private static String group(PayrollDtos.PayslipLine l) {
        return l.group() != null ? l.group() : PayrollEngine.Lines.groupOf(l.code(), l.section());
    }

    private static void info(PdfPTable t, String label, String value) {
        PdfPCell c = cell(null, Rectangle.NO_BORDER);
        c.setPaddingBottom(4);
        c.addElement(new Paragraph(label, SMALL));
        c.addElement(new Paragraph(value, BODY));
        t.addCell(c);
    }

    private static PdfPCell cell(Phrase p, int border) {
        PdfPCell c = p == null ? new PdfPCell() : new PdfPCell(p);
        c.setBorder(border);
        c.setBorderColor(RULE);
        c.setPadding(4);
        return c;
    }

    private static PdfPCell right(String text, Font f) {
        PdfPCell c = cell(new Phrase(text, f), Rectangle.BOTTOM);
        c.setHorizontalAlignment(Element.ALIGN_RIGHT);
        return c;
    }

    private static Paragraph spacer() {
        Paragraph p = new Paragraph(" ", SMALL);
        p.setSpacingAfter(2);
        return p;
    }

    static String amount(BigDecimal v) {
        DecimalFormatSymbols sy = new DecimalFormatSymbols(FR);
        sy.setGroupingSeparator(' ');
        return new DecimalFormat("#,##0.00", sy).format(v == null ? BigDecimal.ZERO : v.setScale(2, RoundingMode.HALF_UP));
    }

    private static String rate(BigDecimal r) {
        if (r == null) return "";
        BigDecimal pct = r.multiply(new BigDecimal("100")).stripTrailingZeros();
        return (pct.scale() < 0 ? pct.setScale(0) : pct).toPlainString().replace('.', ',') + " %";
    }

    private static String plain(BigDecimal v) {
        BigDecimal s = v.stripTrailingZeros();
        return (s.scale() < 0 ? s.setScale(0) : s).toPlainString().replace('.', ',');
    }

    private static String date(LocalDate d) {
        return d == null ? "" : d.format(DateTimeFormatter.ofPattern("dd/MM/yyyy"));
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    private static String orMissing(String s) {
        return s == null || s.isBlank() ? "non renseigné" : s;
    }

    private static int nz(Integer v) {
        return v == null ? 0 : v;
    }

    /** 1.5 → "1,5", 2.0 → "2". */
    private static String days(java.math.BigDecimal v) {
        if (v == null) return "0";
        return v.stripTrailingZeros().scale() <= 0 ? v.setScale(0, java.math.RoundingMode.HALF_UP).toPlainString()
                : v.setScale(1, java.math.RoundingMode.HALF_UP).toPlainString().replace('.', ',');
    }

    private static String capitalize(String s) {
        return s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }
}
