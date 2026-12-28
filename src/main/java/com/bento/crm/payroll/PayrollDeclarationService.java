package com.bento.crm.payroll;

import com.bento.crm.common.context.TenantContext;
import com.bento.crm.common.exception.ResourceNotFoundException;
import com.bento.crm.payroll.DeclarationDtos.*;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.*;
import java.util.stream.Collectors;

/**
 * HR plan step 5: Declarations. Everything comes from validated payroll months (the payslips as they were validated).
 * <ul>
 *   <li><b>CNSS BDS</b> (monthly, due the 10th of the next month): lines from the payroll matched with the CNSS préétabli,
 *   checked, and the DS_ file for DAMANCOM ({@link CnssBds}).</li>
 *   <li><b>IR</b> (monthly, due within the next month, CGI art. 174-I): the bordereau-avis summary; the payment itself
 *   is made on Simpl-IR, and its reference is kept for the annual declaration.</li>
 *   <li><b>CIMR</b> (monthly): what is due and its payment; nothing is filed from here.</li>
 *   <li><b>DTS</b> (ex 9421, yearly, before 1 March, CGI art. 79): the Simpl-IR EDI XML file ({@link DtsXml}).</li>
 * </ul>
 * The employer's identifiers are read from Settings → Invoice template; only the DGI commune code is kept here.
 */
@Service
@RequiredArgsConstructor
public class PayrollDeclarationService {

    public static final String CNSS = "CNSS_BDS";
    public static final String IR = "IR_MONTHLY";
    public static final String DTS = "DTS_ANNUAL";
    public static final String CIMR = "CIMR";
    static final Set<String> PAYMENT_METHODS = Set.of("ES", "CH", "SIR");
    /** Professional-expense rates the DGI référentiel codes (Annexe 2, TPP.xx.2009, valid to 2999). */
    static final Set<Integer> PRO_RATE_CODES = Set.of(20, 25, 35, 40, 45);
    static final Map<String, String> MARITAL = Map.of("SINGLE", "C", "MARRIED", "M", "WIDOWED", "V", "DIVORCED", "D");
    /** Contracts declared in the DTS interns' table (stagiaires); every other contract in the permanent staff's. */
    static final Set<String> INTERN_CONTRACTS = Set.of("INTERN", "ANAPEC");
    private static final BigDecimal ZERO = BigDecimal.ZERO.setScale(2);
    private static final BigDecimal CNSS_DAYS = new BigDecimal("26");

    private final JdbcTemplate jdbc;
    private final PayrollParameterService parameters;
    private final FamilyService families;

    private static UUID org() { return TenantContext.getCurrentOrganizationId(); }

    private static UUID user() { return PayrollParameterService.currentUser(); }

    static LocalDate today() { return LocalDate.now(java.time.ZoneId.of("Africa/Casablanca")); }

    // ── Due dates ──

    /** CNSS: the 10th of the next month (cnss.ma: "avant le 10 du mois", the date d'exigibilité). */
    static LocalDate cnssDue(YearMonth m) { return m.plusMonths(1).atDay(10); }

    /** IR withheld: paid within the next month (CGI art. 174-I). */
    static LocalDate irDue(YearMonth m) { return m.plusMonths(1).atEndOfMonth(); }

    /** DTS: before 1 March of the next year (CGI art. 79-I). */
    static LocalDate dtsDue(int year) { return LocalDate.of(year + 1, 3, 1).minusDays(1); }

    // ── Employer ──

    public Employer employer() {
        return employer(org());
    }

    Employer employer(UUID orgId) {
        Map<String, Object> r = jdbc.queryForList("""
                SELECT o.name AS org_name, o.industry, t.legal_name, t.address, t.ice, t.if_number, t.rc, t.patente, t.cnss, t.phone,
                       t.email, s.dgi_commune_code
                FROM organization o
                LEFT JOIN invoice_template t ON t.organization_id = o.id AND t.deleted_at IS NULL
                LEFT JOIN payroll_settings s ON s.organization_id = o.id
                WHERE o.id = ?
                """, orgId).stream().findFirst().orElseThrow(() -> new ResourceNotFoundException("Organization not found"));
        String name = blank((String) r.get("legal_name")) ? (String) r.get("org_name") : (String) r.get("legal_name");
        String cnss = digits((String) r.get("cnss"));
        String commune = (String) r.get("dgi_commune_code");
        List<String> missing = new ArrayList<>();
        if (blank((String) r.get("legal_name"))) missing.add("legalName");
        if (blank((String) r.get("address"))) missing.add("address");
        if (blank((String) r.get("if_number"))) missing.add("fiscalId");
        if (blank(cnss)) missing.add("cnss");
        if (blank(commune)) missing.add("communeCode");
        return new Employer(name, (String) r.get("address"), (String) r.get("industry"), trim((String) r.get("if_number")),
                trim((String) r.get("ice")), trim((String) r.get("rc")), trim((String) r.get("patente")), cnss,
                CnssBds.validAffiliate(cnss), trim((String) r.get("phone")), trim((String) r.get("email")), commune,
                commune == null ? null : COMMUNES.get(commune), missing);
    }

    @Transactional
    public Employer saveCommune(String code) {
        String c = blank(code) ? null : code.trim();
        if (c != null && !COMMUNES.containsKey(c)) throw new IllegalArgumentException("Unknown DGI commune code: " + c);
        jdbc.update("""
                INSERT INTO payroll_settings (organization_id, dgi_commune_code, updated_by) VALUES (?, ?, ?)
                ON CONFLICT (organization_id) DO UPDATE SET dgi_commune_code = EXCLUDED.dgi_commune_code, updated_at = now(),
                    updated_by = EXCLUDED.updated_by
                """, org(), c, user());
        return employer();
    }

    /** The DGI communes whose code or name holds the text (at most 30). */
    public List<Commune> communes(String q) {
        String needle = q == null ? "" : CnssBds.ascii(q);
        return COMMUNES.entrySet().stream()
                .filter(e -> needle.isEmpty() || e.getKey().startsWith(q.trim()) || e.getValue().contains(needle))
                .limit(30).map(e -> new Commune(e.getKey(), e.getValue())).toList();
    }

    static final Map<String, String> COMMUNES = loadCommunes();

    private static Map<String, String> loadCommunes() {
        Map<String, String> out = new LinkedHashMap<>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(new ClassPathResource("payroll/dgi-communes.tsv").getInputStream(),
                StandardCharsets.UTF_8))) {
            for (String line; (line = r.readLine()) != null; ) {
                if (line.startsWith("#") || line.isBlank()) continue;
                String[] p = line.split("\t", 2);
                out.put(p[0], p[1]);
            }
        } catch (IOException e) {
            throw new IllegalStateException("The DGI commune list could not be read", e);
        }
        return Collections.unmodifiableMap(out);
    }

    // ── Overview ──

    public Overview overview(int year) {
        UUID orgId = org();
        Map<String, Row> rows = new HashMap<>();
        jdbc.query("SELECT * FROM payroll_declaration WHERE organization_id = ? AND (period LIKE ? OR period = ?)",
                rs -> { Row r = row(rs); rows.put(r.kind + "|" + r.period, r); }, orgId, year + "-%", String.valueOf(year));
        Map<String, BigDecimal[]> totals = new HashMap<>();
        jdbc.query("""
                SELECT r.period, sum(p.cnss_employee + p.amo_employee + p.cnss_employer + p.amo_employer + p.family_allowance + p.training_tax) AS cnss,
                       sum(p.ir) AS ir, sum(p.cimr_employee + p.cimr_employer) AS cimr
                FROM payroll_calc_run r JOIN payslip p ON p.calc_run_id = r.id
                WHERE r.organization_id = ? AND r.status = 'VALIDATED' AND r.deleted_at IS NULL AND r.period LIKE ?
                GROUP BY r.period
                """, rs -> { totals.put(rs.getString("period"), new BigDecimal[]{rs.getBigDecimal("cnss"), rs.getBigDecimal("ir"),
                        rs.getBigDecimal("cimr")}); },
                orgId, year + "-%");
        List<Month> months = new ArrayList<>();
        for (int m = 1; m <= 12; m++) {
            YearMonth ym = YearMonth.of(year, m);
            String p = ym.toString();
            BigDecimal[] t = totals.get(p);
            boolean validated = t != null || validatedRun(orgId, p) != null;
            months.add(new Month(p, state(CNSS, p, rows.get(CNSS + "|" + p), cnssDue(ym), validated, t == null ? null : t[0]),
                    state(IR, p, rows.get(IR + "|" + p), irDue(ym), validated, t == null ? null : t[1]),
                    state(CIMR, p, rows.get(CIMR + "|" + p), null, validated, t == null ? null : t[2])));
        }
        boolean anyValidated = !totals.isEmpty();
        State dts = state(DTS, String.valueOf(year), rows.get(DTS + "|" + year), dtsDue(year), anyValidated, null);
        return new Overview(year, employer(orgId), months, dts);
    }

    // ── CNSS ──

    public Cnss cnss(String period) {
        YearMonth ym = PayrollCalcService.period(period);
        UUID orgId = org();
        Employer employer = employer(orgId);
        UUID run = validatedRun(orgId, ym.toString());
        Row row = find(orgId, CNSS, ym.toString());
        PreRow pre = preetabli(orgId, ym.toString());
        BigDecimal ceiling = parameters.at(orgId, ym.atEndOfMonth()).optional(PayrollParameters.CNSS_PS_CEILING_MONTH);
        List<String> warnings = new ArrayList<>();
        List<CnssLine> lines;
        boolean prepared = false;
        if (row != null && hasLines(row.id)) {
            lines = savedLines(row.id);
            prepared = true;
        } else if (run != null) {
            lines = build(orgId, ym, pre, ceiling).stream().map(l -> view(null, l)).toList();
        } else {
            lines = List.of();
        }
        if (run == null) warnings.add("PAYROLL_NOT_VALIDATED");
        if (pre == null) warnings.add("NO_PREETABLI");
        else if (!pre.affiliate.equals(employer.cnss())) warnings.add("AFFILIATE_MISMATCH");
        if (!blank(employer.cnss()) && !employer.cnssValid()) warnings.add("AFFILIATE_INVALID");
        if (blank(employer.cnss())) warnings.add("AFFILIATE_MISSING");
        if (ceiling == null) warnings.add("CEILING_UNKNOWN");
        if (!lines.isEmpty()) warnings.add("DAYS_CONVENTION");
        warnings.add("PADDING_TO_CHECK");
        boolean editable = row == null || "TO_PREPARE".equals(row.status);
        boolean ready = run != null && pre != null && prepared && !lines.isEmpty() && lines.stream().allMatch(l -> l.problem() == null);
        BigDecimal contributions = run == null ? null : jdbc.queryForObject("""
                SELECT coalesce(sum(cnss_employee + amo_employee + cnss_employer + amo_employer + family_allowance + training_tax), 0)
                FROM payslip WHERE calc_run_id = ?
                """, BigDecimal.class, run);
        CnssTotals totals = new CnssTotals((int) lines.stream().filter(l -> !l.entrant()).count(), (int) lines.stream().filter(CnssLine::entrant).count(),
                lines.stream().mapToInt(CnssLine::days).sum(), sum(lines, CnssLine::salaryReal), sum(lines, CnssLine::salaryCapped),
                sum(lines, CnssLine::afNet), contributions);
        String affiliate = pre != null ? pre.affiliate : employer.cnss();
        return new Cnss(state(CNSS, ym.toString(), row, cnssDue(ym), run != null, contributions),
                pre == null ? null : new Preetabli(pre.fileName, pre.affiliate, pre.transferId, pre.parsed.insured().size(), pre.importedAt,
                        pre.affiliate.equals(employer.cnss())),
                prepared, editable, ready, blank(affiliate) ? null : CnssBds.fileName(affiliate, ym.toString()), ceiling, lines, totals, warnings);
    }

    /** Keeps the month's préétabli (replacing an earlier one) and prepares the lines again. */
    @Transactional
    public Cnss importPreetabli(String period, String fileName, byte[] content) {
        YearMonth ym = PayrollCalcService.period(period);
        UUID orgId = org();
        requireEditable(orgId, CNSS, ym.toString());
        CnssBds.Preetabli pre = CnssBds.read(content);
        if (!pre.period().equals(ym.toString())) {
            throw new IllegalArgumentException("This préétabli is for " + pre.period() + ", not " + ym);
        }
        jdbc.update("""
                INSERT INTO payroll_cnss_preetabli (organization_id, period, file_name, affiliate_number, transfer_id, content, imported_by)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (organization_id, period) DO UPDATE SET file_name = EXCLUDED.file_name, affiliate_number = EXCLUDED.affiliate_number,
                    transfer_id = EXCLUDED.transfer_id, content = EXCLUDED.content, imported_at = now(), imported_by = EXCLUDED.imported_by
                """, orgId, ym.toString(), fileName, pre.affiliate(), pre.transferId(), new String(content, StandardCharsets.ISO_8859_1), user());
        if (validatedRun(orgId, ym.toString()) != null) return prepare(period);
        return cnss(period);
    }

    /** Builds the month's lines again from the validated payroll and the préétabli; corrections made before are lost. */
    @Transactional
    public Cnss prepare(String period) {
        YearMonth ym = PayrollCalcService.period(period);
        UUID orgId = org();
        if (validatedRun(orgId, ym.toString()) == null) {
            throw new IllegalArgumentException("Validate the payroll of " + ym + " before preparing its CNSS declaration");
        }
        requireEditable(orgId, CNSS, ym.toString());
        UUID id = ensure(orgId, CNSS, ym.toString());
        jdbc.update("DELETE FROM payroll_cnss_line WHERE declaration_id = ?", id);
        BigDecimal ceiling = parameters.at(orgId, ym.atEndOfMonth()).optional(PayrollParameters.CNSS_PS_CEILING_MONTH);
        int pos = 0;
        for (Draft d : build(orgId, ym, preetabli(orgId, ym.toString()), ceiling)) {
            jdbc.update("""
                    INSERT INTO payroll_cnss_line (declaration_id, employee_id, entrant, insured_number, cin, full_name, children, af_to_pay,
                        af_to_deduct, af_net, af_to_return, days, salary_real, salary_capped, situation, position)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?, ?, ?, ?)
                    """, id, d.employeeId, d.entrant, d.insured, d.cin, d.name, d.children, d.afPay, d.afDeduct, d.afNet, d.days, d.real,
                    d.capped, d.situation, pos++);
        }
        return cnss(period);
    }

    @Transactional
    public Cnss updateLine(UUID lineId, LineUpdate u) {
        UUID orgId = org();
        Map<String, Object> l = jdbc.queryForList("""
                SELECT l.*, d.period, d.status FROM payroll_cnss_line l JOIN payroll_declaration d ON d.id = l.declaration_id
                WHERE l.id = ? AND d.organization_id = ?
                """, lineId, orgId).stream().findFirst().orElseThrow(() -> new ResourceNotFoundException("CNSS line not found"));
        if (!"TO_PREPARE".equals(l.get("status"))) throw new IllegalArgumentException("This declaration is filed: set it back to prepare to change it");
        String situation = blank(u.situation()) ? null : u.situation().trim().toUpperCase(Locale.ROOT);
        if (situation != null && !CnssBds.SITUATIONS.containsKey(situation)) {
            throw new IllegalArgumentException("Unknown CNSS situation: " + situation);
        }
        jdbc.update("UPDATE payroll_cnss_line SET days = ?, situation = ? WHERE id = ?", u.days(), situation, lineId);
        return cnss((String) l.get("period"));
    }

    public PayslipPdfService.File cnssFile(String period) {
        Cnss c = cnss(period);
        if (c.preetabli() == null) throw new IllegalArgumentException("Import the préétabli of " + period + " sent by the CNSS first: the BDS repeats it");
        if (!c.prepared()) throw new IllegalArgumentException("Prepare the declaration of " + period + " first");
        Optional<CnssLine> bad = c.lines().stream().filter(l -> l.problem() != null).findFirst();
        if (bad.isPresent()) throw new IllegalArgumentException("The line of " + bad.get().name() + " must be corrected first (" + bad.get().problem() + ")");
        UUID orgId = org();
        PreRow pre = preetabli(orgId, c.state().period());
        List<CnssBds.Line> lines = c.lines().stream().map(l -> new CnssBds.Line(l.entrant(), l.insuredNumber(), l.cin(), l.name(), l.children(),
                l.afToPay(), l.afToDeduct(), l.afNet(), ZERO, l.days(), l.salaryReal(), l.salaryCapped(), l.situation())).toList();
        byte[] file = CnssBds.write(pre.parsed, lines);
        jdbc.update("UPDATE payroll_declaration SET file_generated_at = now(), updated_at = now() WHERE organization_id = ? AND kind = ? AND period = ?",
                orgId, CNSS, c.state().period());
        return new PayslipPdfService.File(CnssBds.fileName(pre.affiliate, c.state().period()), file);
    }

    private record Draft(UUID employeeId, boolean entrant, String insured, String cin, String name, int children, BigDecimal afPay,
                         BigDecimal afDeduct, BigDecimal afNet, int days, BigDecimal real, BigDecimal capped, String situation,
                         boolean onPayroll) {}

    private List<Draft> build(UUID orgId, YearMonth ym, PreRow pre, BigDecimal ceiling) {
        List<Slip> slips = slips(orgId, ym.toString(), ym.toString());
        Map<String, CnssBds.Insured> onPre = new LinkedHashMap<>();
        if (pre != null) pre.parsed.insured().forEach(i -> onPre.put(i.number(), i));
        List<Draft> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        // The préétabli's insured first, in its order (the CNSS sorts them by number), then the entrants.
        Map<String, Slip> byNumber = new HashMap<>();
        for (Slip s : slips) if (!blank(s.cnss)) byNumber.put(digits(s.cnss), s);
        for (CnssBds.Insured i : onPre.values()) {
            Slip s = byNumber.get(i.number());
            seen.add(i.number());
            if (s == null) {
                out.add(new Draft(null, false, i.number(), null, i.name(), i.children(), cents(i.afToPay()), cents(i.afToDeduct()),
                        cents(i.afNet()), 0, ZERO, ZERO, null, false));
            } else {
                out.add(new Draft(s.employeeId, false, i.number(), s.cin, i.name(), i.children(), cents(i.afToPay()), cents(i.afToDeduct()),
                        cents(i.afNet()), days(s), s.grossCnss, capped(s, ceiling), null, true));
            }
        }
        for (Slip s : slips) {
            String number = digits(s.cnss);
            if (!blank(number) && seen.contains(number)) continue;
            out.add(new Draft(s.employeeId, true, blank(number) ? null : number, s.cin, CnssBds.ascii(s.lastName + " " + s.firstName), 0, ZERO,
                    ZERO, ZERO, days(s), s.grossCnss, capped(s, ceiling), null, true));
        }
        return out;
    }

    /**
     * [CONVENTION, editable per line] Days declared: 26 for a full month, in proportion to the days of the month the
     * employee was employed, less the days of unpaid absence and of sick leave paid by the CNSS or unpaid; 0 to 26.
     */
    static int days(Slip s) {
        BigDecimal employed = s.daysInMonth == 0 ? CNSS_DAYS
                : CNSS_DAYS.multiply(BigDecimal.valueOf(s.daysWorked)).divide(BigDecimal.valueOf(s.daysInMonth), 0, RoundingMode.HALF_UP);
        BigDecimal absent = z(s.otherAbsence).add(BigDecimal.valueOf(s.sickCnss + s.sickUnpaid)).setScale(0, RoundingMode.HALF_UP);
        return Math.max(0, Math.min(26, employed.subtract(absent).intValue()));
    }

    /** The CNSS base the payslip used (its CNSS_EMPLOYEE line), or the real salary within the ceiling. */
    static BigDecimal capped(Slip s, BigDecimal ceiling) {
        if (s.cnssBase != null) return s.cnssBase.min(s.grossCnss).setScale(2, RoundingMode.HALF_UP);
        return ceiling == null ? s.grossCnss : s.grossCnss.min(ceiling).setScale(2, RoundingMode.HALF_UP);
    }

    private CnssLine view(UUID id, Draft d) {
        return line(id, d.employeeId, d.entrant, d.insured, d.cin, d.name, d.children, d.afPay, d.afDeduct, d.afNet, d.days, d.real,
                d.capped, d.situation, d.onPayroll);
    }

    static CnssLine line(UUID id, UUID employeeId, boolean entrant, String insured, String cin, String name, int children, BigDecimal afPay,
                         BigDecimal afDeduct, BigDecimal afNet, int days, BigDecimal real, BigDecimal capped, String situation, boolean onPayroll) {
        boolean valid = insured != null && CnssBds.validInsured(insured);
        String problem = null;
        boolean noSalary = real.signum() == 0 && capped.signum() == 0;
        if (entrant && blank(insured) && blank(cin)) problem = "MISSING_ID";
        else if (entrant && !blank(insured) && !valid) problem = "INSURED_NUMBER";
        else if (situation == null && !onPayroll) problem = "NEEDS_SITUATION";
        else if (situation == null && (days < 1 || days > 26)) problem = "DAYS";
        else if (situation != null && Set.of("SO", "CS", "MS").contains(situation) && (!noSalary || days != 0)) problem = "SITUATION_WITH_SALARY";
        return new CnssLine(id == null ? null : id.toString(), employeeId == null ? null : employeeId.toString(), entrant, insured, valid,
                cin, name, children, afPay, afDeduct, afNet, days, real, capped, situation, onPayroll, problem);
    }

    private boolean hasLines(UUID declarationId) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM payroll_cnss_line WHERE declaration_id = ?", Integer.class, declarationId);
        return n != null && n > 0;
    }

    private List<CnssLine> savedLines(UUID declarationId) {
        return jdbc.query("SELECT * FROM payroll_cnss_line WHERE declaration_id = ? ORDER BY position", (rs, i) -> line(
                rs.getObject("id", UUID.class), rs.getObject("employee_id", UUID.class), rs.getBoolean("entrant"), rs.getString("insured_number"),
                rs.getString("cin"), rs.getString("full_name"), rs.getInt("children"), rs.getBigDecimal("af_to_pay"), rs.getBigDecimal("af_to_deduct"),
                rs.getBigDecimal("af_net"), rs.getInt("days"), rs.getBigDecimal("salary_real"), rs.getBigDecimal("salary_capped"),
                rs.getString("situation"), rs.getObject("employee_id") != null), declarationId);
    }

    private record PreRow(String fileName, String affiliate, String transferId, Instant importedAt, CnssBds.Preetabli parsed) {}

    private PreRow preetabli(UUID orgId, String period) {
        return jdbc.query("SELECT * FROM payroll_cnss_preetabli WHERE organization_id = ? AND period = ?", (rs, i) -> new PreRow(
                rs.getString("file_name"), rs.getString("affiliate_number"), rs.getString("transfer_id"),
                rs.getTimestamp("imported_at").toInstant(), CnssBds.read(rs.getString("content").getBytes(StandardCharsets.ISO_8859_1))),
                orgId, period).stream().findFirst().orElse(null);
    }

    // ── IR ──

    public Ir ir(String period) {
        YearMonth ym = PayrollCalcService.period(period);
        UUID orgId = org();
        List<Slip> slips = slips(orgId, ym.toString(), ym.toString());
        List<IrRow> rows = slips.stream().map(s -> new IrRow(s.employeeId.toString(), s.name, s.gross.add(s.nonTaxable), s.gross, s.netTaxable,
                s.ir)).toList();
        BigDecimal ir = sum(rows, IrRow::ir);
        boolean validated = validatedRun(orgId, ym.toString()) != null;
        return new Ir(state(IR, ym.toString(), find(orgId, IR, ym.toString()), irDue(ym), validated, validated ? ir : null), employer(orgId),
                rows.size(), sum(rows, IrRow::paid), sum(rows, IrRow::grossTaxable), sum(rows, IrRow::netTaxable), ir, rows);
    }

    // ── CIMR ──

    public Cimr cimr(String period) {
        String p = PayrollCalcService.period(period).toString();
        UUID orgId = org();
        UUID run = validatedRun(orgId, p);
        List<CimrRow> rows = run == null ? List.of() : jdbc.query("""
                SELECT p.employee_id, p.employee_name, p.cimr_number, p.cimr_employee, p.cimr_employer, coalesce(ee.base, er.base) AS base,
                       ee.rate AS employee_rate, er.rate AS employer_rate
                FROM payslip p
                LEFT JOIN payslip_line ee ON ee.payslip_id = p.id AND ee.code = 'CIMR_EMPLOYEE'
                LEFT JOIN payslip_line er ON er.payslip_id = p.id AND er.code = 'CIMR_EMPLOYER'
                WHERE p.calc_run_id = ? AND (ee.id IS NOT NULL OR er.id IS NOT NULL)
                ORDER BY p.employee_name
                """, (rs, i) -> new CimrRow(rs.getString("employee_id"), rs.getString("employee_name"), rs.getString("cimr_number"),
                rs.getBigDecimal("base"), rs.getBigDecimal("employee_rate"), rs.getBigDecimal("cimr_employee"), rs.getBigDecimal("employer_rate"),
                rs.getBigDecimal("cimr_employer"), rs.getBigDecimal("cimr_employee").add(rs.getBigDecimal("cimr_employer"))), run);
        BigDecimal total = sum(rows, CimrRow::total);
        return new Cimr(state(CIMR, p, find(orgId, CIMR, p), null, run != null, run == null ? null : total), sum(rows, CimrRow::employee),
                sum(rows, CimrRow::employer), total, rows);
    }

    // ── DTS ──

    public Dts dts(int year) {
        if (year < 2000 || year > 2100) throw new IllegalArgumentException("Not a year: " + year);
        UUID orgId = org();
        Employer employer = employer(orgId);
        List<Slip> slips = slips(orgId, year + "-01", year + "-12");
        Map<String, String> natures = new HashMap<>();
        jdbc.query("SELECT line_code, nature_code FROM payroll_dgi_exempt_nature WHERE organization_id = ?",
                rs -> { natures.put(rs.getString("line_code"), rs.getString("nature_code")); }, orgId);
        // Exempt payslip lines (added to the net, free of IR) per employee and code.
        Map<UUID, Map<String, BigDecimal>> exempt = new HashMap<>();
        Map<String, String> labels = new TreeMap<>();
        Map<String, BigDecimal> byCode = new TreeMap<>();
        jdbc.query("""
                SELECT p.employee_id, l.code, max(l.label) AS label, sum(l.amount) AS amount
                FROM payslip_line l JOIN payslip p ON p.id = l.payslip_id JOIN payroll_calc_run r ON r.id = p.calc_run_id
                WHERE r.organization_id = ? AND r.status = 'VALIDATED' AND r.deleted_at IS NULL AND r.period LIKE ?
                  AND l.grp = 'ADD_TO_NET' AND l.section = 'GAIN'
                GROUP BY p.employee_id, l.code
                """, rs -> {
            String code = rs.getString("code");
            BigDecimal a = rs.getBigDecimal("amount");
            exempt.computeIfAbsent(rs.getObject("employee_id", UUID.class), k -> new TreeMap<>()).merge(code, a, BigDecimal::add);
            labels.putIfAbsent(code, rs.getString("label").replace(" (exonéré)", "").replace(" (non imposable)", ""));
            byCode.merge(code, a, BigDecimal::add);
        }, orgId, year + "-%");

        Map<UUID, List<Slip>> byEmployee = slips.stream().collect(Collectors.groupingBy(s -> s.employeeId, LinkedHashMap::new, Collectors.toList()));
        List<DtsRow> rows = new ArrayList<>();
        boolean anyIntern = false;
        for (Map.Entry<UUID, List<Slip>> e : byEmployee.entrySet()) {
            List<Slip> ss = e.getValue();
            Slip last = ss.get(ss.size() - 1);
            List<String> problems = new ArrayList<>();
            BigDecimal gross = ZERO, nonTaxable = ZERO, taxable = ZERO, pro = ZERO, pension = ZERO, amo = ZERO, loan = ZERO, net = ZERO,
                    ir = ZERO;
            int days = 0;
            Map<Integer, Integer> rates = new HashMap<>();
            for (Slip s : ss) {
                gross = gross.add(s.gross).add(s.nonTaxable);
                nonTaxable = nonTaxable.add(s.nonTaxable);
                taxable = taxable.add(s.gross);
                pro = pro.add(s.proExpenses);
                pension = pension.add(s.cnssEmployee).add(s.cimrEmployee).add(s.pension);
                amo = amo.add(s.amoEmployee);
                loan = loan.add(s.homeLoan);
                net = net.add(s.netTaxable);
                ir = ir.add(s.ir);
                days += s.daysWorked;
                if (s.proRate != null) rates.merge(s.proRate.movePointRight(2).setScale(0, RoundingMode.HALF_UP).intValue(), 1, Integer::sum);
            }
            BigDecimal deductions = pro.add(pension).add(amo).add(loan);
            String marital = last.marital == null ? null : MARITAL.get(last.marital);
            Integer rate = rates.entrySet().stream().max(Map.Entry.<Integer, Integer>comparingByValue().thenComparing(Map.Entry.comparingByKey()))
                    .map(Map.Entry::getKey).orElse(null);
            String rateCode = rate != null && PRO_RATE_CODES.contains(rate) ? "TPP." + rate + ".2009" : null;
            boolean intern = last.contract != null && INTERN_CONTRACTS.contains(last.contract);
            if (blank(last.cin)) problems.add("MISSING_CIN");
            if (!intern && marital == null) problems.add("MISSING_MARITAL");
            if (!intern && rateCode == null) problems.add("RATE");
            if (rates.size() > 1) problems.add("RATE_CHANGED");
            if (!intern && exempt.getOrDefault(e.getKey(), Map.of()).keySet().stream().anyMatch(c -> !natures.containsKey(c))) {
                problems.add("EXEMPT_NATURE");
            }
            if (taxable.subtract(deductions).subtract(net).abs().compareTo(new BigDecimal("0.05")) > 0 && net.signum() > 0) problems.add("NET_MISMATCH");
            rows.add(new DtsRow(e.getKey().toString(), last.name, intern ? "INTERN" : "PERMANENT", last.cin, last.cnss, ss.size(), days,
                    gross, nonTaxable, taxable, deductions, net, ir, marital, rateCode, problems));
            anyIntern |= intern;
        }
        List<ExemptNature> exemptNatures = byCode.entrySet().stream()
                .map(x -> new ExemptNature(x.getKey(), labels.get(x.getKey()), x.getValue(), natures.get(x.getKey()))).toList();

        List<DtsPayment> payments = new ArrayList<>();
        List<DtsXml.Payment> xmlPayments = new ArrayList<>();
        jdbc.query("SELECT * FROM payroll_declaration WHERE organization_id = ? AND kind = ? AND period LIKE ? AND status = 'PAID' ORDER BY period",
                rs -> {
                    int month = Integer.parseInt(rs.getString("period").substring(5, 7));
                    DtsXml.Payment p = new DtsXml.Payment(month, rs.getString("payment_reference"), rs.getBigDecimal("principal"),
                            rs.getBigDecimal("penalty"), rs.getBigDecimal("surcharge"), rs.getObject("paid_on", LocalDate.class),
                            rs.getString("payment_method"), rs.getString("receipt_number"));
                    xmlPayments.add(p);
                    payments.add(new DtsPayment(month, p.total(), p.date(), p.method(), p.receipt()));
                }, orgId, IR, year + "-%");

        Set<String> validatedMonths = slips.stream().map(s -> s.period).collect(Collectors.toSet());
        List<String> notValidated = new ArrayList<>();
        for (int m = 1; m <= 12; m++) {
            YearMonth ym = YearMonth.of(year, m);
            if (!ym.isAfter(YearMonth.from(today())) && !validatedMonths.contains(ym.toString())) notValidated.add(ym.toString());
        }
        Integer headcount = jdbc.queryForObject("""
                SELECT count(*) FROM employee WHERE organization_id = ? AND deleted_at IS NULL AND hire_date <= ?
                    AND (exit_date IS NULL OR exit_date >= ?)
                """, Integer.class, orgId, LocalDate.of(year, 12, 31), LocalDate.of(year, 12, 31));
        List<String> warnings = new ArrayList<>();
        warnings.add("XSD_NOT_PUBLISHED");
        if (!notValidated.isEmpty()) warnings.add("MONTHS_NOT_VALIDATED");
        if (YearMonth.of(year, 12).isAfter(YearMonth.from(today()))) warnings.add("YEAR_NOT_OVER");
        if (anyIntern) warnings.add("INTERNS_LIST");
        warnings.add("DAYS_TO_CHECK");
        boolean blocking = rows.stream().anyMatch(r -> r.problems().stream().anyMatch(p -> Set.of("MISSING_MARITAL", "RATE", "EXEMPT_NATURE").contains(p)));
        boolean ready = !rows.isEmpty() && !blank(employer.fiscalId()) && !blank(employer.communeCode()) && !blank(employer.name()) && !blocking;
        Row row = find(orgId, DTS, String.valueOf(year));
        return new Dts(state(DTS, String.valueOf(year), row, dtsDue(year), !slips.isEmpty(), null), employer, headcount == null ? 0 : headcount,
                rows, exemptNatures, payments, notValidated, ready, DtsXml.fileName(employer.fiscalId(), year), warnings);
    }

    public PayslipPdfService.File dtsFile(int year) {
        Dts d = dts(year);
        Employer e = d.employer();
        if (blank(e.fiscalId())) throw new IllegalArgumentException("Fill in the company's tax ID (IF) in Settings → Invoice template first");
        if (blank(e.communeCode())) throw new IllegalArgumentException("Choose the DGI commune of the head office first");
        if (d.rows().isEmpty()) throw new IllegalArgumentException("No payroll month of " + year + " is validated");
        if (!d.fileReady()) throw new IllegalArgumentException("Some employees' lines must be completed first (family situation, professional-expense rate or exempt element nature)");
        // Rebuild the XML records the preview counted (dts() keeps them local to stay a plain read).
        return new PayslipPdfService.File(d.fileName(), xml(year, d));
    }

    private byte[] xml(int year, Dts d) {
        UUID orgId = org();
        Employer e = d.employer();
        List<Slip> slips = slips(orgId, year + "-01", year + "-12");
        Map<UUID, List<Slip>> byEmployee = slips.stream().collect(Collectors.groupingBy(s -> s.employeeId, LinkedHashMap::new, Collectors.toList()));
        Map<String, String> natures = new HashMap<>();
        jdbc.query("SELECT line_code, nature_code FROM payroll_dgi_exempt_nature WHERE organization_id = ?",
                rs -> { natures.put(rs.getString("line_code"), rs.getString("nature_code")); }, orgId);
        Map<UUID, Map<String, BigDecimal>> exempt = new HashMap<>();
        jdbc.query("""
                SELECT p.employee_id, l.code, sum(l.amount) AS amount
                FROM payslip_line l JOIN payslip p ON p.id = l.payslip_id JOIN payroll_calc_run r ON r.id = p.calc_run_id
                WHERE r.organization_id = ? AND r.status = 'VALIDATED' AND r.deleted_at IS NULL AND r.period LIKE ?
                  AND l.grp = 'ADD_TO_NET' AND l.section = 'GAIN'
                GROUP BY p.employee_id, l.code ORDER BY l.code
                """, rs -> { exempt.computeIfAbsent(rs.getObject("employee_id", UUID.class), k -> new TreeMap<>())
                .put(rs.getString("code"), rs.getBigDecimal("amount")); }, orgId, year + "-%");
        Map<String, DtsRow> rows = d.rows().stream().collect(Collectors.toMap(DtsRow::employeeId, r -> r));
        List<DtsXml.Permanent> staff = new ArrayList<>();
        List<DtsXml.Intern> interns = new ArrayList<>();
        for (Map.Entry<UUID, List<Slip>> en : byEmployee.entrySet()) {
            DtsRow r = rows.get(en.getKey().toString());
            Slip last = en.getValue().get(en.getValue().size() - 1);
            BigDecimal pension = ZERO, amo = ZERO, loan = ZERO, base = ZERO, pro = ZERO, internDeductions = ZERO;
            for (Slip s : en.getValue()) {
                pension = pension.add(s.cnssEmployee).add(s.cimrEmployee).add(s.pension);
                amo = amo.add(s.amoEmployee);
                loan = loan.add(s.homeLoan);
                base = base.add(s.base);
                pro = pro.add(s.proExpenses);
                internDeductions = internDeductions.add(s.cnssEmployee).add(s.amoEmployee).add(s.cimrEmployee);
            }
            if ("INTERN".equals(r.list())) {
                interns.add(new DtsXml.Intern(last.lastName, last.firstName, last.address, last.cin, last.cnss, r.grossTaxable(), r.exempt(),
                        internDeductions, r.netTaxable(), r.days()));
            } else {
                List<DtsXml.Exempt> ex = exempt.getOrDefault(en.getKey(), Map.of()).entrySet().stream()
                        .map(x -> new DtsXml.Exempt(natures.get(x.getKey()), x.getValue())).toList();
                staff.add(new DtsXml.Permanent(last.lastName, last.firstName, last.address, last.cin, last.cnss, base, r.gross(), r.days(),
                        r.exempt(), loan, last.familyDeduction.signum() > 0 ? last.dependents : 0, ZERO, ZERO, r.grossTaxable(), pro, pension,
                        amo, r.netTaxable(), r.deductions(), r.ir(), r.maritalCode(), r.rateCode(), ex));
            }
        }
        List<DtsXml.Payment> payments = jdbc.query("""
                SELECT * FROM payroll_declaration WHERE organization_id = ? AND kind = ? AND period LIKE ? AND status = 'PAID' ORDER BY period
                """, (rs, i) -> new DtsXml.Payment(Integer.parseInt(rs.getString("period").substring(5, 7)), rs.getString("payment_reference"),
                rs.getBigDecimal("principal"), rs.getBigDecimal("penalty"), rs.getBigDecimal("surcharge"), rs.getObject("paid_on", LocalDate.class),
                rs.getString("payment_method"), rs.getString("receipt_number")), orgId, IR, year + "-%");
        DtsXml.Header h = new DtsXml.Header(e.fiscalId(), e.name(), year, e.communeCode(), e.address(), e.cnss(), e.rc(), e.patente(), e.phone(),
                e.email(), d.headcount());
        jdbc.update("""
                INSERT INTO payroll_declaration (organization_id, kind, period, file_generated_at) VALUES (?, ?, ?, now())
                ON CONFLICT (organization_id, kind, period) DO UPDATE SET file_generated_at = now(), updated_at = now()
                """, orgId, DTS, String.valueOf(year));
        return DtsXml.write(h, staff, interns, payments);
    }

    @Transactional
    public void setExemptNature(String lineCode, String natureCode) {
        String n = natureCode == null ? "" : natureCode.trim();
        if (!n.matches("NAT_ELEM_EXO_([1-9]|1[1-9]|2[0-5])")) throw new IllegalArgumentException("Unknown nature of exempt element: " + n);
        jdbc.update("""
                INSERT INTO payroll_dgi_exempt_nature (organization_id, line_code, nature_code, updated_by) VALUES (?, ?, ?, ?)
                ON CONFLICT (organization_id, line_code) DO UPDATE SET nature_code = EXCLUDED.nature_code, updated_at = now(),
                    updated_by = EXCLUDED.updated_by
                """, org(), lineCode, n, user());
    }

    // ── Status ──

    /**
     * FILED (the file is sent or the form filed; not the CIMR), PAID (with the payment; not the DTS), or TO_PREPARE (undoes
     * both). A month's declaration needs its payroll validated.
     */
    @Transactional
    public State setStatus(String kind, String period, StatusRequest r) {
        UUID orgId = org();
        String k = kind(kind);
        String p = DTS.equals(k) ? String.valueOf(year(period)) : PayrollCalcService.period(period).toString();
        String status = r.status() == null ? "" : r.status().trim().toUpperCase(Locale.ROOT);
        boolean validated = DTS.equals(k)
                ? Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM payroll_calc_run WHERE organization_id = ? AND period LIKE ? AND status = 'VALIDATED' AND deleted_at IS NULL)",
                        Boolean.class, orgId, p + "-%"))
                : validatedRun(orgId, p) != null;
        LocalDate today = today();
        switch (status) {
            case "TO_PREPARE" -> {
                UUID id = ensure(orgId, k, p);
                jdbc.update("""
                        UPDATE payroll_declaration SET status = 'TO_PREPARE', filed_on = NULL, filed_by = NULL, paid_on = NULL, paid_by = NULL,
                            payment_method = NULL, payment_reference = NULL, receipt_number = NULL, principal = NULL, penalty = NULL,
                            surcharge = NULL, updated_at = now() WHERE id = ?
                        """, id);
            }
            case "FILED" -> {
                if (CIMR.equals(k)) throw new IllegalArgumentException("The CIMR contributions are paid, not filed here");
                if (!validated) throw new IllegalArgumentException("Validate the payroll of " + p + " first");
                if (CNSS.equals(k) && !hasLines(ensure(orgId, k, p))) throw new IllegalArgumentException("Prepare the CNSS declaration of " + p + " first");
                LocalDate on = r.filedOn() == null ? today : r.filedOn();
                if (on.isAfter(today)) throw new IllegalArgumentException("The filing date can't be in the future");
                UUID id = ensure(orgId, k, p);
                jdbc.update("""
                        UPDATE payroll_declaration SET status = 'FILED', filed_on = ?, filed_by = ?, paid_on = NULL, paid_by = NULL,
                            payment_method = NULL, payment_reference = NULL, receipt_number = NULL, principal = NULL, penalty = NULL,
                            surcharge = NULL, note = coalesce(?, note), updated_at = now() WHERE id = ?
                        """, on, user(), trim(r.note()), id);
            }
            case "PAID" -> {
                if (DTS.equals(k)) throw new IllegalArgumentException("The annual declaration is filed, not paid");
                if (!validated) throw new IllegalArgumentException("Validate the payroll of " + p + " first");
                if (r.paidOn() == null) throw new IllegalArgumentException("Give the payment date");
                if (r.paidOn().isAfter(today)) throw new IllegalArgumentException("The payment date can't be in the future");
                String method = blank(r.paymentMethod()) ? null : r.paymentMethod().trim().toUpperCase(Locale.ROOT);
                if (method != null && !PAYMENT_METHODS.contains(method)) throw new IllegalArgumentException("Payment method: ES, CH or SIR");
                if (IR.equals(k) && method == null) throw new IllegalArgumentException("Give the payment method (ES, CH or SIR)");
                for (BigDecimal v : new BigDecimal[]{r.principal(), r.penalty(), r.surcharge()}) {
                    if (v != null && v.signum() < 0) throw new IllegalArgumentException("Amounts can't be negative");
                }
                UUID id = ensure(orgId, k, p);
                if (CNSS.equals(k) && !"FILED".equals(find(orgId, k, p).status)) {
                    throw new IllegalArgumentException("Mark the CNSS declaration of " + p + " as filed first");
                }
                if (CIMR.equals(k) && "SIR".equals(method)) throw new IllegalArgumentException("Simpl-IR does not pay the CIMR");
                if (CIMR.equals(k) && cimr(p).total().signum() == 0) throw new IllegalArgumentException("No CIMR contribution is due for " + p);
                BigDecimal principal = r.principal();
                if (principal == null && IR.equals(k)) {
                    principal = jdbc.queryForObject("SELECT coalesce(sum(p.ir), 0) FROM payslip p WHERE p.calc_run_id = ?", BigDecimal.class,
                            validatedRun(orgId, p));
                }
                if (principal == null && CIMR.equals(k)) principal = cimr(p).total();
                LocalDate filed = CIMR.equals(k) ? null : r.paidOn();
                jdbc.update("""
                        UPDATE payroll_declaration SET status = 'PAID', filed_on = coalesce(filed_on, ?), filed_by = coalesce(filed_by, ?),
                            paid_on = ?, paid_by = ?, payment_method = ?, payment_reference = ?, receipt_number = ?, principal = ?,
                            penalty = ?, surcharge = ?, note = coalesce(?, note), updated_at = now() WHERE id = ?
                        """, filed, filed == null ? null : user(), r.paidOn(), user(), method, trim(r.paymentReference()), trim(r.receiptNumber()), principal,
                        r.penalty(), r.surcharge(), trim(r.note()), id);
            }
            default -> throw new IllegalArgumentException("Status: TO_PREPARE, FILED or PAID");
        }
        Row row = find(orgId, k, p);
        return switch (k) {
            case CNSS -> cnss(p).state();
            case IR -> ir(p).state();
            case CIMR -> cimr(p).state();
            default -> state(DTS, p, row, dtsDue(Integer.parseInt(p)), validated, null);
        };
    }

    static String kind(String kind) {
        String k = kind == null ? "" : kind.trim().toUpperCase(Locale.ROOT);
        return switch (k) {
            case "CNSS", CNSS -> CNSS;
            case "IR", IR -> IR;
            case "DTS", DTS -> DTS;
            case CIMR -> CIMR;
            default -> throw new IllegalArgumentException("Declaration: CNSS, IR, CIMR or DTS");
        };
    }

    static int year(String s) {
        try {
            int y = Integer.parseInt(s.trim());
            if (y >= 2000 && y <= 2100) return y;
        } catch (RuntimeException ignored) { }
        throw new IllegalArgumentException("Not a year: " + s);
    }

    // ── Rows and states ──

    private record Row(UUID id, String kind, String period, String status, LocalDate filedOn, LocalDate paidOn, String method, String reference,
                       String receipt, BigDecimal principal, BigDecimal penalty, BigDecimal surcharge, String note, Instant fileGeneratedAt) {}

    private static Row row(ResultSet rs) throws SQLException {
        Timestamp f = rs.getTimestamp("file_generated_at");
        return new Row(rs.getObject("id", UUID.class), rs.getString("kind"), rs.getString("period"), rs.getString("status"),
                rs.getObject("filed_on", LocalDate.class), rs.getObject("paid_on", LocalDate.class), rs.getString("payment_method"),
                rs.getString("payment_reference"), rs.getString("receipt_number"), rs.getBigDecimal("principal"), rs.getBigDecimal("penalty"),
                rs.getBigDecimal("surcharge"), rs.getString("note"), f == null ? null : f.toInstant());
    }

    private Row find(UUID orgId, String kind, String period) {
        return jdbc.query("SELECT * FROM payroll_declaration WHERE organization_id = ? AND kind = ? AND period = ?", (rs, i) -> row(rs),
                orgId, kind, period).stream().findFirst().orElse(null);
    }

    private UUID ensure(UUID orgId, String kind, String period) {
        jdbc.update("INSERT INTO payroll_declaration (organization_id, kind, period) VALUES (?, ?, ?) ON CONFLICT (organization_id, kind, period) DO NOTHING",
                orgId, kind, period);
        return find(orgId, kind, period).id;
    }

    private void requireEditable(UUID orgId, String kind, String period) {
        Row r = find(orgId, kind, period);
        if (r != null && !"TO_PREPARE".equals(r.status)) {
            throw new IllegalArgumentException("The declaration of " + period + " is filed: set it back to prepare to change it");
        }
    }

    private static State state(String kind, String period, Row r, LocalDate due, boolean validated, BigDecimal amount) {
        String status = r == null ? "TO_PREPARE" : r.status;
        boolean done = DTS.equals(kind) ? !"TO_PREPARE".equals(status) : "PAID".equals(status);
        // Late only for what Bento has to declare: a month (or a year) with validated payroll.
        boolean overdue = !done && due != null && today().isAfter(due) && validated;
        return new State(kind, period, status, due, overdue, validated, amount, r == null ? null : r.filedOn, r == null ? null : r.paidOn,
                r == null ? null : r.method, r == null ? null : r.reference, r == null ? null : r.receipt, r == null ? null : r.principal,
                r == null ? null : r.penalty, r == null ? null : r.surcharge, r == null ? null : r.note, r == null ? null : r.fileGeneratedAt);
    }

    private UUID validatedRun(UUID orgId, String period) {
        return jdbc.query("SELECT id FROM payroll_calc_run WHERE organization_id = ? AND period = ? AND status = 'VALIDATED' AND deleted_at IS NULL",
                (rs, i) -> rs.getObject("id", UUID.class), orgId, period).stream().findFirst().orElse(null);
    }

    // ── Payslips of validated months ──

    /**
     * The validated payslips: amounts as validated; the CIN, CNSS number and family situation as the employee record
     * has them now (what the declaration must carry), or as the payslip had them when the record has none.
     */

    record Slip(String period, UUID employeeId, String name, String firstName, String lastName, String address, String cin, String cnss,
                String marital, int dependents, String contract, BigDecimal gross, BigDecimal grossCnss, BigDecimal nonTaxable,
                BigDecimal cnssEmployee, BigDecimal amoEmployee, BigDecimal cimrEmployee, BigDecimal proExpenses, BigDecimal netTaxable,
                BigDecimal ir, BigDecimal familyDeduction, int daysWorked, int daysInMonth, BigDecimal otherAbsence, int sickCnss,
                int sickUnpaid, BigDecimal base, BigDecimal cnssBase, BigDecimal proRate, BigDecimal homeLoan, BigDecimal pension) {}

    private List<Slip> slips(UUID orgId, String from, String to) {
        Map<UUID, FamilyRules.Situation> family = families.current(orgId, null);
        return jdbc.query("""
                SELECT r.period, p.*, e.first_name, e.last_name, e.address AS employee_address,
                       coalesce(nullif(e.cin, ''), p.cin) AS id_cin, coalesce(nullif(e.cnss_number, ''), p.cnss_number) AS id_cnss,
                       coalesce(e.marital_status, p.marital_status) AS id_marital,
                       (SELECT l.amount FROM payslip_line l WHERE l.payslip_id = p.id AND l.code = 'BASE' LIMIT 1) AS base_amount,
                       (SELECT l.base FROM payslip_line l WHERE l.payslip_id = p.id AND l.code = 'CNSS_EMPLOYEE' LIMIT 1) AS cnss_base,
                       (SELECT l.rate FROM payslip_line l WHERE l.payslip_id = p.id AND l.code = 'PRO_EXPENSES' LIMIT 1) AS pro_rate,
                       (SELECT coalesce(sum(l.amount), 0) FROM payslip_line l WHERE l.payslip_id = p.id AND l.code = 'IR_HOME_LOAN') AS home_loan,
                       (SELECT coalesce(sum(l.amount), 0) FROM payslip_line l WHERE l.payslip_id = p.id AND l.code = 'IR_PENSION') AS pension
                FROM payslip p
                JOIN payroll_calc_run r ON r.id = p.calc_run_id
                JOIN employee e ON e.id = p.employee_id
                WHERE r.organization_id = ? AND r.status = 'VALIDATED' AND r.deleted_at IS NULL AND r.period BETWEEN ? AND ?
                ORDER BY r.period, e.last_name, e.first_name
                """, (rs, i) -> new Slip(rs.getString("period"), rs.getObject("employee_id", UUID.class), rs.getString("employee_name"),
                rs.getString("first_name"), rs.getString("last_name"), rs.getString("employee_address"), rs.getString("id_cin"),
                rs.getString("id_cnss"), marital(family.get(rs.getObject("employee_id", UUID.class)), rs.getString("id_marital")), rs.getInt("dependents"), rs.getString("contract_type"),
                rs.getBigDecimal("gross"), rs.getBigDecimal("gross_cnss"), rs.getBigDecimal("non_taxable"), rs.getBigDecimal("cnss_employee"),
                rs.getBigDecimal("amo_employee"), z(rs.getBigDecimal("cimr_employee")), rs.getBigDecimal("pro_expenses"),
                rs.getBigDecimal("net_taxable"), rs.getBigDecimal("ir"), rs.getBigDecimal("family_deduction"), rs.getInt("days_worked"),
                rs.getInt("days_in_month"), rs.getBigDecimal("other_absence_days"), rs.getInt("sick_days_cnss"), rs.getInt("sick_days_unpaid"),
                z(rs.getBigDecimal("base_amount")), rs.getBigDecimal("cnss_base"), rs.getBigDecimal("pro_rate"), z(rs.getBigDecimal("home_loan")),
                z(rs.getBigDecimal("pension"))), orgId, from, to);
    }

    /** As the family records say now, when there is a marriage in them. */
    private static String marital(FamilyRules.Situation family, String recorded) {
        return family == null || family.maritalStatus() == null ? recorded : family.maritalStatus();
    }

    // ── Small helpers ──

    private static BigDecimal cents(long c) { return BigDecimal.valueOf(c, 2); }

    private static BigDecimal z(BigDecimal v) { return v == null ? ZERO : v; }

    private static <T> BigDecimal sum(List<T> rows, java.util.function.Function<T, BigDecimal> f) {
        return rows.stream().map(f).map(PayrollDeclarationService::z).reduce(ZERO, BigDecimal::add);
    }

    static boolean blank(String s) { return s == null || s.isBlank(); }

    private static String trim(String s) { return blank(s) ? null : s.trim(); }

    static String digits(String s) { return s == null ? null : s.replaceAll("[^0-9]", ""); }
}
