package com.bento.crm.payroll;

import com.bento.crm.common.context.TenantContext;
import com.bento.crm.common.exception.ResourceNotFoundException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import org.springframework.transaction.annotation.Transactional;

import java.awt.Color;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * The salary simulator: gross to net or net to gross for one employee profile, with the employer contributions and
 * the monthly and annual cost to the company, using the organization's parameters in force (its own values
 * included). Simulations can be saved, compared and printed.
 */
@Service
@RequiredArgsConstructor
public class PayrollSimulationService {

    private static final BigDecimal TWELVE = new BigDecimal("12");
    private static final BigDecimal ZERO = BigDecimal.ZERO.setScale(2);

    private final JdbcTemplate jdbc;
    private final PayrollParameterService parameters;
    private final ObjectMapper objectMapper;

    private static UUID org() {
        return TenantContext.getCurrentOrganizationId();
    }

    public PayrollCoreDtos.SimulationResult calculate(PayrollCoreDtos.SimulationInput in) {
        return calculate(org(), in);
    }

    /** The simulation at the given organization's rates. */
    PayrollCoreDtos.SimulationResult calculate(UUID orgId, PayrollCoreDtos.SimulationInput in) {
        if (in == null) throw new IllegalArgumentException("Nothing to simulate");
        String direction = in.direction() == null ? "GROSS_TO_NET" : in.direction().trim().toUpperCase(Locale.ROOT);
        if (!direction.equals("GROSS_TO_NET") && !direction.equals("NET_TO_GROSS")) {
            throw new IllegalArgumentException("The direction is GROSS_TO_NET or NET_TO_GROSS");
        }
        BigDecimal amount = in.amount() == null ? ZERO : in.amount().setScale(2, RoundingMode.HALF_UP);
        if (amount.signum() <= 0) throw new IllegalArgumentException("Give an amount above zero");
        if (amount.compareTo(new BigDecimal("10000000")) > 0) throw new IllegalArgumentException("The amount is too large");
        int dependents = in.dependents() == null ? 0 : in.dependents();
        if (dependents < 0 || dependents > PayrollRules.MAX_DEPENDENTS) {
            throw new IllegalArgumentException("Dependents are between 0 and " + PayrollRules.MAX_DEPENDENTS);
        }
        int years = in.seniorityYears() == null ? 0 : in.seniorityYears();
        if (years < 0 || years > 60) throw new IllegalArgumentException("Seniority is between 0 and 60 years");
        LocalDate date;
        try {
            date = in.date() == null || in.date().isBlank() ? LocalDate.now() : LocalDate.parse(in.date().trim());
        } catch (java.time.format.DateTimeParseException e) {
            throw new IllegalArgumentException("The date must be YYYY-MM-DD");
        }
        YearMonth month = YearMonth.from(date);
        PayrollParameters p = parameters.at(orgId, month.atEndOfMonth());

        PayrollEngine.Result r;
        if (direction.equals("GROSS_TO_NET")) {
            r = run(in, amount, years, dependents, month, p);
        } else {
            // The net grows with the base: the smallest base (to the centime) whose net reaches the one wanted.
            long lo = 0;
            long hi = amount.movePointRight(2).longValueExact() * 3 + 1_000_000;
            while (lo < hi) {
                long mid = (lo + hi) >>> 1;
                PayrollEngine.Result m = run(in, BigDecimal.valueOf(mid, 2), years, dependents, month, p);
                if (m.netPay().compareTo(amount) >= 0) hi = mid;
                else lo = mid + 1;
            }
            r = run(in, BigDecimal.valueOf(lo, 2), years, dependents, month, p);
        }
        List<PayrollDtos.PayslipLine> lines = r.lines().stream().map(l -> new PayrollDtos.PayslipLine(l.position(), l.code(), l.label(),
                l.section(), l.base(), l.rate(), l.quantity(), l.amount(), l.parameterCode(), l.group())).toList();
        BigDecimal monthly = r.gross().add(r.nonTaxable()).add(r.employerTotal());
        return new PayrollCoreDtos.SimulationResult(r.employee().baseSalary(), r.gross(), r.nonTaxable(),
                r.cnssEmployee().add(r.amoEmployee()).add(r.cimrEmployee()), r.ir(), r.netPay(), r.employerTotal(), monthly,
                monthly.multiply(TWELVE), lines, p.missing());
    }

    private static PayrollEngine.Result run(PayrollCoreDtos.SimulationInput in, BigDecimal base, int years, int dependents,
                                            YearMonth month, PayrollParameters p) {
        p.reset();
        LocalDate hired = month.atDay(1).minusYears(years);
        String marital = in.maritalStatus() == null || in.maritalStatus().isBlank() ? null : in.maritalStatus().trim().toUpperCase(Locale.ROOT);
        PayrollEngine.EmployeeInput e = new PayrollEngine.EmployeeInput(null, "Simulation", null, null, null, marital, dependents, hired,
                null, null, "CDI", null, base, List.of(), null, null, rate(in.cimrEmployeeRate()), rate(in.cimrEmployerRate()),
                in.homeLoanInterest(), in.voluntaryPension());
        List<PayrollEngine.Element> els = new ArrayList<>();
        add(els, "TRANSPORT", "Indemnité de transport", in.transport(), PayrollParameters.TRANSPORT_EXEMPT_CAP_MONTH, p);
        add(els, "PANIER", "Prime de panier", in.meal(), PayrollParameters.MEAL_EXEMPT_CAP_MONTH, p);
        add(els, "DEPLACEMENT", "Indemnité de déplacement", in.travel(), PayrollParameters.TRAVEL_EXEMPT_CAP_MONTH, p);
        if (in.otherTaxable() != null && in.otherTaxable().signum() > 0) {
            els.add(new PayrollEngine.Element("PRIME", "Primes imposables", PayrollEngine.G_GROSS, true, true, null, null, null, null, null,
                    in.otherTaxable(), false));
        }
        return PayrollEngine.calculate(e, List.of(), els, p, month);
    }

    private static void add(List<PayrollEngine.Element> els, String code, String label, BigDecimal amount, String cap, PayrollParameters p) {
        if (amount == null || amount.signum() <= 0) return;
        els.add(new PayrollEngine.Element(code, label, PayrollEngine.G_ADD_TO_NET, false, false, p.get(cap), cap, null, null, null,
                amount, false));
    }

    private static BigDecimal rate(BigDecimal r) {
        if (r == null) return null;
        if (r.signum() < 0 || r.compareTo(BigDecimal.ONE) >= 0) throw new IllegalArgumentException("A CIMR rate is between 0 and 1");
        return r;
    }

    // ── Saved simulations ──

    public List<PayrollCoreDtos.Simulation> list() {
        return jdbc.query("""
                SELECT s.*, u.display_name FROM payroll_simulation s LEFT JOIN app_user u ON u.id = s.created_by
                WHERE s.organization_id = ? AND s.deleted_at IS NULL ORDER BY s.created_at DESC
                """, (rs, i) -> new PayrollCoreDtos.Simulation(rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("direction"),
                read(rs.getString("input"), PayrollCoreDtos.SimulationInput.class),
                read(rs.getString("result"), PayrollCoreDtos.SimulationResult.class), rs.getString("display_name"),
                rs.getTimestamp("created_at").toInstant()), org());
    }

    public PayrollCoreDtos.Simulation get(UUID id) {
        return list().stream().filter(s -> s.id().equals(id)).findFirst()
                .orElseThrow(() -> new ResourceNotFoundException("Simulation not found"));
    }

    @Transactional
    public PayrollCoreDtos.Simulation save(PayrollCoreDtos.SimulationRequest r) {
        String name = r == null || r.name() == null || r.name().isBlank() ? null : r.name().trim();
        if (name == null) throw new IllegalArgumentException("Give the simulation a name");
        PayrollCoreDtos.SimulationResult result = calculate(r.input());
        String direction = r.input().direction() == null ? "GROSS_TO_NET" : r.input().direction().trim().toUpperCase(Locale.ROOT);
        UUID id = jdbc.queryForObject("""
                INSERT INTO payroll_simulation (organization_id, name, direction, input, result, created_by)
                VALUES (?, ?, ?, ?::jsonb, ?::jsonb, ?) RETURNING id
                """, UUID.class, org(), name, direction, write(r.input()), write(result), PayrollParameterService.currentUser());
        return get(id);
    }

    @Transactional
    public void delete(UUID id) {
        int n = jdbc.update("UPDATE payroll_simulation SET deleted_at = now() WHERE organization_id = ? AND id = ? AND deleted_at IS NULL",
                org(), id);
        if (n == 0) throw new ResourceNotFoundException("Simulation not found");
    }

    private <T> T read(String json, Class<T> type) {
        try {
            return objectMapper.readValue(json, type);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("A saved simulation could not be read", e);
        }
    }

    private String write(Object o) {
        try {
            return objectMapper.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("The simulation could not be saved", e);
        }
    }

    // ── PDF ──

    private static final Color INK = new Color(15, 23, 42);
    private static final Color RULE = new Color(226, 232, 240);
    private static final Color BAND = new Color(248, 250, 252);
    private static final Font TITLE = FontFactory.getFont(FontFactory.HELVETICA_BOLD, 15, INK);
    private static final Font BOLD = FontFactory.getFont(FontFactory.HELVETICA_BOLD, 9, INK);
    private static final Font BODY = FontFactory.getFont(FontFactory.HELVETICA, 9, Color.DARK_GRAY);
    private static final Font SMALL = FontFactory.getFont(FontFactory.HELVETICA, 7.5f, new Color(100, 116, 139));

    public PayslipPdfService.File pdf(UUID id) {
        PayrollCoreDtos.Simulation s = get(id);
        PayrollCoreDtos.SimulationResult r = s.result();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Document doc = new Document(PageSize.A4, 40, 40, 40, 40);
        PdfWriter.getInstance(doc, out);
        doc.open();
        doc.add(new Paragraph("SIMULATION DE SALAIRE", TITLE));
        doc.add(new Paragraph(s.name() + " — " + (s.direction().equals("NET_TO_GROSS") ? "du net au brut" : "du brut au net")
                + " — " + s.createdAt().atZone(java.time.ZoneId.of("Africa/Casablanca")).format(DateTimeFormatter.ofPattern("dd/MM/yyyy")), BODY));
        doc.add(new Paragraph(" ", SMALL));
        PdfPTable sum = new PdfPTable(new float[]{2, 1});
        sum.setWidthPercentage(70);
        sum.setHorizontalAlignment(Element.ALIGN_LEFT);
        pair(sum, "Salaire de base mensuel", r.baseSalary(), false);
        pair(sum, "Salaire brut imposable", r.gross(), false);
        pair(sum, "Éléments ajoutés au net", r.nonTaxable(), false);
        pair(sum, "Cotisations salariales", r.employeeContributions(), false);
        pair(sum, "Impôt sur le revenu", r.ir(), false);
        pair(sum, "Net à payer", r.netPay(), true);
        pair(sum, "Charges patronales", r.employerContributions(), false);
        pair(sum, "Coût mensuel pour l'entreprise", r.monthlyCost(), true);
        pair(sum, "Coût annuel pour l'entreprise (× 12)", r.annualCost(), true);
        doc.add(sum);
        doc.add(new Paragraph(" ", SMALL));
        PdfPTable t = new PdfPTable(new float[]{3.2f, 1.2f, 0.9f, 1.2f});
        t.setWidthPercentage(100);
        for (String h : List.of("Rubrique", "Base", "Taux / Nb", "Montant")) {
            PdfPCell c = new PdfPCell(new Phrase(h, BOLD));
            c.setBorder(Rectangle.BOTTOM);
            c.setBorderColor(RULE);
            c.setBackgroundColor(BAND);
            c.setPadding(4);
            if (!h.equals("Rubrique")) c.setHorizontalAlignment(Element.ALIGN_RIGHT);
            t.addCell(c);
        }
        for (PayrollDtos.PayslipLine l : r.lines()) {
            Font f = PayrollEngine.INFO.equals(l.section()) ? SMALL : BODY;
            t.addCell(cell(l.label() + (PayrollEngine.EMPLOYER.equals(l.section()) ? " (employeur)" : ""), f, false));
            t.addCell(cell(l.base() == null ? "" : PayslipPdfService.amount(l.base()), f, true));
            t.addCell(cell(l.rate() == null ? "" : l.rate().multiply(new BigDecimal("100")).stripTrailingZeros().toPlainString()
                    .replace('.', ',') + " %", f, true));
            t.addCell(cell(PayslipPdfService.amount(l.amount()), f, true));
        }
        doc.add(t);
        doc.add(new Paragraph(" ", SMALL));
        String missing = r.missing() == null || r.missing().isEmpty() ? "" : " Paramètres non confirmés, comptés à zéro : "
                + String.join(", ", r.missing()) + " [À VÉRIFIER].";
        doc.add(new Paragraph("Simulation établie par Bento avec les paramètres de paie de l'organisation ; elle ne vaut pas bulletin."
                + missing, SMALL));
        doc.close();
        String file = "simulation-" + s.name().replaceAll("[^A-Za-z0-9]+", "-").toLowerCase(Locale.ROOT) + ".pdf";
        return new PayslipPdfService.File(file, out.toByteArray());
    }

    private static void pair(PdfPTable t, String label, BigDecimal v, boolean bold) {
        t.addCell(cell(label, bold ? BOLD : BODY, false));
        t.addCell(cell(PayslipPdfService.amount(v) + " MAD", bold ? BOLD : BODY, true));
    }

    private static PdfPCell cell(String text, Font f, boolean right) {
        PdfPCell c = new PdfPCell(new Phrase(text, f));
        c.setBorder(Rectangle.BOTTOM);
        c.setBorderColor(RULE);
        c.setPadding(4);
        if (right) c.setHorizontalAlignment(Element.ALIGN_RIGHT);
        return c;
    }
}
