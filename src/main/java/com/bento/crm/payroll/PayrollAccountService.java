package com.bento.crm.payroll;

import com.bento.crm.common.context.TenantContext;
import com.bento.crm.ledger.model.LedgerAccount;
import com.bento.crm.ledger.service.LedgerPostingService;
import com.bento.crm.ledger.service.LedgerPostingService.PostingLine;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * The breakdown of a calculated month (employee x element x cost center, both shares) and its journal entry: one
 * line per element and cost center on the expense side, one per element on the side of what is owed. The accounts
 * are Bento's defaults below, the element's own account, then the organization's mapping (payroll_account_mapping).
 * The defaults keep 4432 (net pay), 4441 (CNSS / AMO) and 4452 (IR), which bank lines clear as before; CIMR goes
 * to 4443, which bank lines clear too (LedgerAutoPostingService reads this mapping).
 */
@Service
@RequiredArgsConstructor
public class PayrollAccountService {

    private static final BigDecimal ZERO = BigDecimal.ZERO.setScale(2);

    /** A contribution: employee line code, employer line codes, label, expense (employer share) and owed accounts. */
    record Contribution(String employeeCode, List<String> employerCodes, String label, String debit, String credit) {}

    static final Map<String, Contribution> CONTRIBUTIONS = new LinkedHashMap<>();

    static {
        CONTRIBUTIONS.put("CNSS", new Contribution("CNSS_EMPLOYEE", List.of("CNSS_EMPLOYER"), "CNSS – prestations sociales", "6174", "4441"));
        CONTRIBUTIONS.put("AMO", new Contribution("AMO_EMPLOYEE", List.of("AMO_EMPLOYER"), "AMO", "6174", "4441"));
        CONTRIBUTIONS.put("AMO_SOLIDARITY", new Contribution(null, List.of("AMO_SOLIDARITY"), "AMO – participation solidaire", "6174", "4441"));
        CONTRIBUTIONS.put("FAMILY_ALLOWANCE", new Contribution(null, List.of("FAMILY_ALLOWANCE"), "Allocations familiales", "6174", "4441"));
        CONTRIBUTIONS.put("TRAINING_TAX", new Contribution(null, List.of("TRAINING_TAX"), "Taxe de formation professionnelle", "6174", "4441"));
        CONTRIBUTIONS.put("CIMR", new Contribution("CIMR_EMPLOYEE", List.of("CIMR_EMPLOYER"), "CIMR – retraite complémentaire", "6174", "4443"));
        CONTRIBUTIONS.put("IR", new Contribution("IR", List.of(), "Impôt sur le revenu", null, "4452"));
    }

    /** Pay lines of the engine itself (not catalogue elements): label and expense account. */
    static final Map<String, String> PAY_LINES = new LinkedHashMap<>();

    static {
        PAY_LINES.put("BASE", "Salaire de base");
        PAY_LINES.put("UNPAID_LEAVE", "Absences non rémunérées");
        PAY_LINES.put("SICK_WAITING", "Maladie – délai de carence non payé");
        PAY_LINES.put("SICK_CNSS", "Absence maladie – indemnisée par la CNSS");
        PAY_LINES.put("CNSS_LEAVE", "Congé indemnisé par la CNSS");
        PAY_LINES.put("SENIORITY", "Prime d'ancienneté");
        PAY_LINES.put("OVERTIME_25", "Heures supplémentaires 25 %");
        PAY_LINES.put("OVERTIME_50", "Heures supplémentaires 50 %");
        PAY_LINES.put("OVERTIME_100", "Heures supplémentaires 100 %");
        PAY_LINES.put("LEAVE_PAYOUT", "Indemnité compensatrice de congés payés");
        PAY_LINES.put("ALLOWANCE_TAXABLE", "Indemnités imposables");
        PAY_LINES.put("ALLOWANCE_NON_TAXABLE", "Indemnités non imposables");
        PAY_LINES.put("BONUS_TAXABLE", "Primes imposables");
        PAY_LINES.put("BONUS_NON_TAXABLE", "Primes non imposables");
        PAY_LINES.put("ADVANCE", "Avances sur salaire");
        PAY_LINES.put("NET_PAY", "Salaires nets à payer");
    }

    private static final java.util.Set<String> ABSENCE_CODES = PayrollEngine.ABSENCES.stream()
            .map(PayrollEngine.Absence::code).collect(java.util.stream.Collectors.toSet());

    private static final String SALARIES = "6171";
    private static final String PAYABLE = "4432";

    private final JdbcTemplate jdbc;
    private final LedgerPostingService posting;
    private final PayrollElementService elements;

    private static UUID org() {
        return TenantContext.getCurrentOrganizationId();
    }

    // ── The mapping ──

    /** The accounts of every engine line, element and contribution, with the organization's changes. */
    public List<PayrollCoreDtos.AccountMapping> mapping() {
        UUID orgId = org();
        Map<String, String[]> own = own(orgId);
        List<PayrollCoreDtos.AccountMapping> out = new ArrayList<>();
        PAY_LINES.forEach((code, label) -> {
            String[] d = defaults(code, null);
            out.add(row(code, label, d, own.get(code)));
        });
        for (PayrollElementService.Def d : elements.definitions(orgId).values()) {
            out.add(row(d.code(), d.label(), defaults(d.code(), d), own.get(d.code())));
        }
        CONTRIBUTIONS.forEach((code, c) -> out.add(row(code, c.label(), defaults(code, null), own.get(code))));
        return out;
    }

    private static PayrollCoreDtos.AccountMapping row(String code, String label, String[] def, String[] own) {
        String debit = own != null && own[0] != null ? own[0] : def[0];
        String credit = own != null && own[1] != null ? own[1] : def[1];
        return new PayrollCoreDtos.AccountMapping(code, label, debit, credit, own == null);
    }

    /** Saves the organization's accounts; an empty account goes back to Bento's default. Each account must exist. */
    @Transactional
    public List<PayrollCoreDtos.AccountMapping> saveMapping(List<PayrollCoreDtos.AccountMappingRequest> in) {
        UUID orgId = org();
        Map<String, PayrollElementService.Def> defs = elements.definitions(orgId);
        for (PayrollCoreDtos.AccountMappingRequest r : in == null ? List.<PayrollCoreDtos.AccountMappingRequest>of() : in) {
            if (r == null || r.elementCode() == null) continue;
            String code = r.elementCode().trim().toUpperCase(java.util.Locale.ROOT);
            if (!PAY_LINES.containsKey(code) && !CONTRIBUTIONS.containsKey(code) && !defs.containsKey(code)) {
                throw new IllegalArgumentException("Unknown payroll line: " + code);
            }
            String debit = blank(r.debitAccount());
            String credit = blank(r.creditAccount());
            for (String a : new String[]{debit, credit}) {
                if (a != null) posting.accountId(orgId, a); // refuses an account the chart does not have
            }
            String[] def = defaults(code, defs.get(code));
            if (Objects.equals(debit, def[0])) debit = null;
            if (Objects.equals(credit, def[1])) credit = null;
            if (debit == null && credit == null) {
                jdbc.update("DELETE FROM payroll_account_mapping WHERE organization_id = ? AND element_code = ?", orgId, code);
            } else {
                jdbc.update("""
                        INSERT INTO payroll_account_mapping (organization_id, element_code, debit_account, credit_account, updated_by)
                        VALUES (?, ?, ?, ?, ?)
                        ON CONFLICT (organization_id, element_code) DO UPDATE SET debit_account = EXCLUDED.debit_account,
                            credit_account = EXCLUDED.credit_account, updated_by = EXCLUDED.updated_by, updated_at = now()
                        """, orgId, code, debit, credit, PayrollParameterService.currentUser());
            }
        }
        return mapping();
    }

    private Map<String, String[]> own(UUID orgId) {
        Map<String, String[]> out = new HashMap<>();
        jdbc.query("SELECT * FROM payroll_account_mapping WHERE organization_id = ?", rs -> {
            out.put(rs.getString("element_code"), new String[]{rs.getString("debit_account"), rs.getString("credit_account")});
        }, orgId);
        return out;
    }

    /** Bento's accounts for a line: expense (debit) and owed (credit). */
    static String[] defaults(String code, PayrollElementService.Def def) {
        Contribution c = CONTRIBUTIONS.get(code);
        if (c != null) return new String[]{c.debit(), c.credit()};
        if (code.equals("NET_PAY") || code.equals("ADVANCE")) return new String[]{null, PAYABLE};
        if (def != null && PayrollEngine.G_DEDUCT_FROM_NET.equals(def.group())) {
            // The housing benefit taken back from the net has no default: the organization chooses where it is credited.
            if (PayrollElementService.HOUSING_BENEFIT_BACK.equals(code) && def.account() == null) return new String[]{null, null};
            return new String[]{null, def.account() != null ? def.account() : PAYABLE};
        }
        if (def != null) return new String[]{def.account() != null ? def.account() : SALARIES, null};
        return new String[]{SALARIES, null};
    }

    /** Every line code's accounts for the calculation. */
    Map<String, String[]> accounts(UUID orgId, Map<String, PayrollElementService.Def> defs) {
        Map<String, String[]> own = own(orgId);
        Map<String, String[]> out = new HashMap<>();
        List<String> codes = new ArrayList<>(PAY_LINES.keySet());
        codes.addAll(defs.keySet());
        codes.addAll(CONTRIBUTIONS.keySet());
        for (String code : codes) {
            String[] d = defaults(code, defs.get(code));
            String[] o = own.get(code);
            out.put(code, new String[]{o != null && o[0] != null ? o[0] : d[0], o != null && o[1] != null ? o[1] : d[1]});
        }
        return out;
    }

    // ── The breakdown ──

    /** A row before it is saved. */
    record Row(String elementCode, String label, String group, BigDecimal base, BigDecimal quantity, BigDecimal employeeRate,
               BigDecimal employeeAmount, BigDecimal employerRate, BigDecimal employerAmount, String debit, String credit,
               String employerCredit) {}

    /** The payslip's rows: pay lines and elements, then each contribution with both shares. */
    static List<Row> breakdown(PayrollEngine.Result r, Map<String, PayrollElementService.Def> defs, Map<String, String[]> accounts) {
        List<Row> out = new ArrayList<>();
        Map<String, PayrollEngine.Line> byCode = new HashMap<>();
        for (PayrollEngine.Line l : r.lines()) byCode.putIfAbsent(l.code(), l);
        for (PayrollEngine.Line l : r.lines()) {
            if (l.group() == null || PayrollEngine.EMPLOYER.equals(l.section()) || PayrollEngine.G_CONTRIBUTION.equals(l.group())) continue;
            String code = l.code().endsWith("_EXCESS") ? l.code().substring(0, l.code().length() - "_EXCESS".length()) : l.code();
            String[] acc = accounts.getOrDefault(code, defaults(code, defs.get(code)));
            boolean deduction = PayrollEngine.G_DEDUCT_FROM_NET.equals(l.group());
            out.add(new Row(code, l.label(), l.group(), l.base(), l.quantity(), l.rate(), l.amount(), null, ZERO,
                    deduction ? null : acc[0], deduction ? (acc[1] != null ? acc[1] : PAYABLE) : null, null));
        }
        CONTRIBUTIONS.forEach((code, c) -> {
            PayrollEngine.Line employee = c.employeeCode() == null ? null : byCode.get(c.employeeCode());
            BigDecimal employer = ZERO;
            BigDecimal employerRate = null;
            BigDecimal base = employee == null ? null : employee.base();
            for (String ec : c.employerCodes()) {
                PayrollEngine.Line l = byCode.get(ec);
                if (l == null) continue;
                employer = employer.add(l.amount());
                employerRate = employerRate == null ? l.rate() : employerRate.add(l.rate() == null ? BigDecimal.ZERO : l.rate());
                if (base == null) base = l.base();
            }
            BigDecimal mine = employee == null ? ZERO : employee.amount();
            if (mine.signum() == 0 && employer.signum() == 0) return;
            String[] acc = accounts.getOrDefault(code, defaults(code, null));
            out.add(new Row(code, c.label(), PayrollEngine.G_CONTRIBUTION, code.equals("IR") ? r.netTaxable() : base, null,
                    code.equals("IR") ? null : employee == null ? null : employee.rate(), mine, employerRate, employer, acc[0],
                    acc[1], employer.signum() == 0 ? null : acc[1]));
        });
        return out;
    }

    void saveBreakdown(UUID orgId, UUID runId, UUID payslipId, PayrollEngine.EmployeeInput e, List<Row> rows) {
        List<Object[]> args = new ArrayList<>();
        int pos = 1;
        for (Row r : rows) {
            args.add(new Object[]{orgId, runId, payslipId, e.id(), e.costCenterId(), pos++, r.elementCode(), r.label(), r.group(),
                    r.base(), r.quantity(), r.employeeRate(), r.employeeAmount(), r.employerRate(), r.employerAmount(), r.debit(), r.credit(),
                    r.employerCredit()});
        }
        jdbc.batchUpdate("""
                INSERT INTO payslip_breakdown (organization_id, calc_run_id, payslip_id, employee_id, cost_center_id, position, element_code,
                    label, grp, base, quantity, employee_rate, employee_amount, employer_rate, employer_amount, debit_account,
                    credit_account, employer_credit_account)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, args);
    }

    public PayrollCoreDtos.Breakdown breakdown(UUID runId) {
        UUID orgId = org();
        List<Map<String, Object>> run = jdbc.queryForList("""
                SELECT c.period, c.status, r.entry_id FROM payroll_calc_run c LEFT JOIN payroll_run r ON r.id = c.payroll_run_id
                WHERE c.organization_id = ? AND c.id = ? AND c.deleted_at IS NULL
                """, orgId, runId);
        if (run.isEmpty()) throw new com.bento.crm.common.exception.ResourceNotFoundException("Calculated payroll not found");
        List<PayrollCoreDtos.BreakdownRow> rows = jdbc.query("""
                SELECT b.*, p.employee_name, p.department, cc.code AS cc_code FROM payslip_breakdown b
                JOIN payslip p ON p.id = b.payslip_id LEFT JOIN ledger_cost_center cc ON cc.id = b.cost_center_id
                WHERE b.organization_id = ? AND b.calc_run_id = ? ORDER BY p.employee_name, b.position
                """, (rs, i) -> new PayrollCoreDtos.BreakdownRow(rs.getObject("payslip_id", UUID.class), rs.getObject("employee_id", UUID.class),
                rs.getString("employee_name"), rs.getString("department"), rs.getObject("cost_center_id", UUID.class), rs.getString("cc_code"),
                rs.getString("element_code"), rs.getString("label"), rs.getString("grp"), rs.getBigDecimal("base"),
                rs.getBigDecimal("quantity"), rs.getBigDecimal("employee_rate"), rs.getBigDecimal("employee_amount"),
                rs.getBigDecimal("employer_rate"), rs.getBigDecimal("employer_amount"), rs.getString("debit_account"),
                rs.getString("credit_account"), rs.getString("employer_credit_account")), orgId, runId);
        Map<String, Object> r = run.get(0);
        return new PayrollCoreDtos.Breakdown(runId, (String) r.get("period"), (String) r.get("status"), (UUID) r.get("entry_id"), rows);
    }

    // ── The entry ──

    /**
     * The month's entry from its breakdown: expenses debited per element and cost center (unpaid leave netted into the
     * base), what is owed credited per element, and the net pay credited once. Balanced by construction.
     */
    static String entryLabel(String label) {
        return label == null ? null : label.replace(" (exonéré)", "").replace(" (au-delà du plafond)", "");
    }

    List<PostingLine> entryLines(UUID orgId, UUID runId, String period) {
        ensureAccount(orgId, "4443", "Caisses de retraite");
        ensureAccount(orgId, "3431", "Avances et acomptes au personnel"); // loan repayments (PRET)
        record Key(String account, UUID costCenter, String code, boolean debit) {}
        Map<Key, BigDecimal> sums = new LinkedHashMap<>();
        Map<String, String> labels = new HashMap<>();
        BigDecimal net = ZERO;
        String[] netAccount = {PAYABLE};
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM payslip_breakdown WHERE organization_id = ? AND calc_run_id = ? ORDER BY payslip_id, position", orgId, runId);
        for (Map<String, Object> b : rows) {
            String code = (String) b.get("element_code");
            String group = (String) b.get("grp");
            UUID cc = (UUID) b.get("cost_center_id");
            BigDecimal mine = (BigDecimal) b.get("employee_amount");
            BigDecimal employer = (BigDecimal) b.get("employer_amount");
            String debit = (String) b.get("debit_account");
            String credit = (String) b.get("credit_account");
            // Days not paid (unpaid leave, sick days, leave the CNSS pays) are netted into the base's line.
            String postCode = ABSENCE_CODES.contains(code) ? "BASE" : code;
            // One line sums several employees: the element's own label, without one payslip's detail (cap part, years).
            labels.putIfAbsent(postCode, PAY_LINES.containsKey(postCode) ? PAY_LINES.get(postCode) : entryLabel((String) b.get("label")));
            switch (group) {
                case PayrollEngine.G_GROSS, PayrollEngine.G_ADD_TO_NET -> {
                    // Unpaid leave is already negative: netted into the base's line.
                    sums.merge(new Key(debit, cc, postCode, true), mine, BigDecimal::add);
                    net = net.add(mine);
                }
                case PayrollEngine.G_DEDUCT_FROM_NET -> {
                    sums.merge(new Key(credit, null, postCode, false), mine, BigDecimal::add);
                    net = net.subtract(mine);
                }
                default -> { // contributions
                    if (mine.signum() != 0) {
                        sums.merge(new Key(credit, null, postCode, false), mine, BigDecimal::add);
                        net = net.subtract(mine);
                    }
                    if (employer.signum() != 0) {
                        sums.merge(new Key(debit, cc, postCode, true), employer, BigDecimal::add);
                        sums.merge(new Key((String) b.get("employer_credit_account"), null, postCode, false), employer, BigDecimal::add);
                    }
                }
            }
        }
        Map<String, String[]> own = own(orgId);
        if (own.containsKey("NET_PAY") && own.get("NET_PAY")[1] != null) netAccount[0] = own.get("NET_PAY")[1];
        List<PostingLine> out = new ArrayList<>();
        Map<String, UUID> ids = new HashMap<>();
        sums.forEach((k, amount) -> {
            if (amount.signum() == 0) return;
            UUID account = ids.computeIfAbsent(k.account(), a -> posting.accountId(orgId, a));
            String label = labels.getOrDefault(k.code(), k.code()) + " " + period;
            boolean debit = k.debit() == amount.signum() > 0;
            BigDecimal abs = amount.abs();
            out.add(new PostingLine(account, null, k.costCenter(), label, debit ? abs : ZERO, debit ? ZERO : abs));
        });
        if (net.signum() != 0) {
            UUID account = posting.accountId(orgId, netAccount[0]);
            out.add(new PostingLine(account, null, null, PAY_LINES.get("NET_PAY") + " " + period, net.signum() < 0 ? net.abs() : ZERO,
                    net.signum() > 0 ? net : ZERO));
        }
        return out;
    }

    /** Creates a payroll account the chart does not have yet (4443 for CIMR), as the ledger setup does. */
    private void ensureAccount(UUID orgId, String code, String name) {
        jdbc.update("""
                INSERT INTO ledger_account (organization_id, code, name, account_class, kind, is_system)
                VALUES (?, ?, ?, ?, ?, TRUE)
                ON CONFLICT (organization_id, code) WHERE deleted_at IS NULL DO NOTHING
                """, orgId, code, name, (short) (code.charAt(0) - '0'), LedgerAccount.kindOf(code).name());
    }

    private static String blank(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
