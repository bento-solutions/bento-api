package com.bento.crm.payroll;

import com.bento.crm.common.context.TenantContext;
import com.bento.crm.common.exception.ResourceNotFoundException;
import lombok.RequiredArgsConstructor;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Pay elements (system and custom), who receives the recurring ones, product commission rates, and the month's
 * variables (typed or imported from a spreadsheet). {@link #resolve} turns them into the engine's elements.
 */
@Service
@RequiredArgsConstructor
public class PayrollElementService {

    private static final Pattern CODE = Pattern.compile("^[A-Z][A-Z0-9_]{1,39}$");
    public static final String COMMISSION = "COMMISSION";
    /** Housing from the employee's profile (HR step 2): an allowance paid, or a benefit in kind and its return from the net. */
    public static final String HOUSING_ALLOWANCE = "LOGEMENT";
    public static final String HOUSING_BENEFIT = "AVANTAGE_LOGEMENT";
    public static final String HOUSING_BENEFIT_BACK = "AVANTAGE_LOGEMENT_RET";

    /** Bento's elements, created for each organization the first time it opens them. */
    record SystemElement(String code, String label, String group, String inputMode, boolean cnss, boolean ir, String capParameter,
                         boolean recurring, String account, int position, boolean seniority, boolean overtime, boolean variable,
                         boolean loan) {

        /** The audit defaults (V72): a taxable part of gross counts in both bases, the rest in neither. */
        SystemElement(String code, String label, String group, String inputMode, boolean cnss, boolean ir, String capParameter,
                      boolean recurring, String account, int position) {
            this(code, label, group, inputMode, cnss, ir, capParameter, recurring, account, position,
                    PayrollEngine.G_GROSS.equals(group) && ir, PayrollEngine.G_GROSS.equals(group) && ir, false, false);
        }
    }

    public static final String YEAR_END_BONUS = "TREIZIEME_MOIS";
    public static final String LOAN = "PRET";

    static final List<SystemElement> SYSTEM = List.of(
            new SystemElement("TRANSPORT", "Indemnité de transport", PayrollEngine.G_ADD_TO_NET, "AMOUNT", false, false,
                    PayrollParameters.TRANSPORT_EXEMPT_CAP_MONTH, true, "6171", 10),
            new SystemElement("PANIER", "Prime de panier", PayrollEngine.G_ADD_TO_NET, "QTY_X_RATE", false, false,
                    PayrollParameters.MEAL_EXEMPT_CAP_MONTH, false, "6171", 20),
            new SystemElement("DEPLACEMENT", "Indemnité de déplacement", PayrollEngine.G_ADD_TO_NET, "AMOUNT", false, false,
                    PayrollParameters.TRAVEL_EXEMPT_CAP_MONTH, false, "6171", 30),
            // A responsibility allowance: not in the seniority base (art. 353, 5°), part of the salary for overtime (art. 202).
            new SystemElement("CAISSE", "Allocation de caisse", PayrollEngine.G_GROSS, "AMOUNT", true, true, null, false, "6171", 40,
                    false, true, false, false),
            new SystemElement("PRIME", "Prime", PayrollEngine.G_GROSS, "AMOUNT", true, true, null, false, "6171", 50),
            new SystemElement(COMMISSION, "Commissions sur ventes", PayrollEngine.G_GROSS, "QTY_X_RATE", true, true, null, false, "6171", 60,
                    true, true, true, false),
            // A year-end gratification: out of the seniority base (art. 353, 3°) and of the hourly rate of overtime.
            new SystemElement(YEAR_END_BONUS, "13e mois", PayrollEngine.G_GROSS, "AMOUNT", true, true, null, false, "6171", 55,
                    false, false, false, false),
            // Repays a loan from the employer (3431): at most a tenth of the salary due (art. 386). Not for salary advances.
            new SystemElement(LOAN, "Remboursement de prêt", PayrollEngine.G_DEDUCT_FROM_NET, "AMOUNT", false, false, null, true,
                    "3431", 72, false, false, false, true),
            new SystemElement("RETENUE", "Retenue sur salaire", PayrollEngine.G_DEDUCT_FROM_NET, "AMOUNT", false, false, null, false,
                    "4432", 70),
            new SystemElement(HOUSING_ALLOWANCE, "Indemnité de logement", PayrollEngine.G_GROSS, "AMOUNT", true, true, null, false, "6171", 45),
            new SystemElement(HOUSING_BENEFIT, "Avantage en nature – logement", PayrollEngine.G_GROSS, "AMOUNT", true, true, null, false,
                    "6171", 46),
            // Not paid in cash: taken back from the net. Its credit account has no default: the organization chooses it.
            new SystemElement(HOUSING_BENEFIT_BACK, "Avantage en nature – logement (non versé)", PayrollEngine.G_DEDUCT_FROM_NET, "AMOUNT",
                    false, false, null, false, null, 75));

    private final JdbcTemplate jdbc;

    private static UUID org() {
        return TenantContext.getCurrentOrganizationId();
    }

    void ensure(UUID orgId) {
        jdbc.batchUpdate("""
                INSERT INTO payroll_element (organization_id, code, label, grp, input_mode, cnss_subject, ir_subject, cap_parameter,
                    recurring, account_code, system, position, in_seniority_base, in_overtime_base, variable_pay, loan_repayment)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, TRUE, ?, ?, ?, ?, ?)
                ON CONFLICT (organization_id, code) WHERE deleted_at IS NULL DO NOTHING
                """, SYSTEM, SYSTEM.size(), (ps, s) -> {
            ps.setObject(1, orgId);
            ps.setString(2, s.code());
            ps.setString(3, s.label());
            ps.setString(4, s.group());
            ps.setString(5, s.inputMode());
            ps.setBoolean(6, s.cnss());
            ps.setBoolean(7, s.ir());
            ps.setString(8, s.capParameter());
            ps.setBoolean(9, s.recurring());
            ps.setString(10, s.account());
            ps.setInt(11, s.position());
            ps.setBoolean(12, s.seniority());
            ps.setBoolean(13, s.overtime());
            ps.setBoolean(14, s.variable());
            ps.setBoolean(15, s.loan());
        });
    }

    // ── Elements ──

    public List<PayrollCoreDtos.Element> list() {
        UUID orgId = org();
        ensure(orgId);
        Map<UUID, List<PayrollCoreDtos.Assignment>> assignments = new HashMap<>();
        jdbc.query("""
                SELECT a.*, e.first_name || ' ' || e.last_name AS employee_name FROM payroll_element_assignment a
                LEFT JOIN employee e ON e.id = a.employee_id
                WHERE a.organization_id = ? AND a.deleted_at IS NULL ORDER BY a.created_at
                """, rs -> {
            assignments.computeIfAbsent(rs.getObject("element_id", UUID.class), k -> new ArrayList<>()).add(new PayrollCoreDtos.Assignment(
                    rs.getObject("id", UUID.class), rs.getString("target_type"), rs.getObject("employee_id", UUID.class),
                    rs.getString("employee_name"), rs.getString("department"), rs.getBigDecimal("value"), rs.getBigDecimal("quantity")));
        }, orgId);
        return jdbc.query("""
                SELECT el.*, (EXISTS (SELECT 1 FROM payslip_breakdown b WHERE b.organization_id = el.organization_id
                                        AND b.element_code = el.code)
                           OR EXISTS (SELECT 1 FROM payroll_variable v WHERE v.element_id = el.id)) AS used
                FROM payroll_element el WHERE el.organization_id = ? AND el.deleted_at IS NULL ORDER BY el.position, el.label
                """, (rs, i) -> {
            UUID id = rs.getObject("id", UUID.class);
            return new PayrollCoreDtos.Element(id, rs.getString("code"), rs.getString("label"), rs.getString("grp"),
                    rs.getString("input_mode"), rs.getBigDecimal("default_value"), rs.getBoolean("cnss_subject"),
                    rs.getBoolean("ir_subject"), rs.getBigDecimal("exempt_cap"), rs.getString("cap_parameter"),
                    rs.getBoolean("recurring"), rs.getString("account_code"), rs.getBoolean("system"), rs.getBoolean("active"),
                    rs.getInt("position"), rs.getBoolean("used"), assignments.getOrDefault(id, List.of()),
                    rs.getBoolean("in_seniority_base"), rs.getBoolean("in_overtime_base"), rs.getBoolean("variable_pay"),
                    rs.getBoolean("loan_repayment"));
        }, orgId);
    }

    public PayrollCoreDtos.Element get(UUID id) {
        return list().stream().filter(e -> e.id().equals(id)).findFirst()
                .orElseThrow(() -> new ResourceNotFoundException("Pay element not found"));
    }

    @Transactional
    public PayrollCoreDtos.Element save(UUID id, PayrollCoreDtos.ElementRequest r) {
        UUID orgId = org();
        ensure(orgId);
        String label = required(r.label(), "The element needs a label");
        String account = blank(r.accountCode());
        if (account != null && !account.matches("\\d{4,10}")) throw new IllegalArgumentException("An account is 4 to 10 digits");
        BigDecimal def = r.defaultValue();
        if (def != null && def.signum() < 0) throw new IllegalArgumentException("The default value cannot be negative");
        BigDecimal cap = r.exemptCap() == null ? null : r.exemptCap().setScale(2, RoundingMode.HALF_UP);
        if (cap != null && cap.signum() < 0) throw new IllegalArgumentException("The exempt cap cannot be negative");
        boolean active = r.active() == null || r.active();
        if (id != null) {
            PayrollCoreDtos.Element e = get(id);
            if (e.system()) {
                // Bento's elements: label, default value, account and active only (the cap comes from the parameters).
                // What counts in the seniority and overtime bases is the organization's reading of its contracts: editable.
                boolean gross = PayrollEngine.G_GROSS.equals(e.group()) || PayrollEngine.G_ADD_TO_NET.equals(e.group());
                jdbc.update("""
                        UPDATE payroll_element SET label = ?, default_value = ?, account_code = ?, active = ?,
                            in_seniority_base = ?, in_overtime_base = ?, updated_at = now()
                        WHERE organization_id = ? AND id = ?
                        """, label, def, account, active, gross && flag(r.inSeniorityBase(), e.inSeniorityBase()),
                        gross && flag(r.inOvertimeBase(), e.inOvertimeBase()), orgId, id);
                return get(id);
            }
        }
        String group = upper(r.group());
        if (!PayrollCoreDtos.GROUPS.contains(group)) throw new IllegalArgumentException("Unknown group: " + r.group());
        String mode = upper(r.inputMode());
        if (!PayrollCoreDtos.INPUT_MODES.contains(mode)) throw new IllegalArgumentException("Unknown input mode: " + r.inputMode());
        if ("PERCENT_OF_BASE".equals(mode) && def != null && def.compareTo(BigDecimal.ONE) > 0) {
            throw new IllegalArgumentException("A percentage of the base is a rate between 0 and 1 (0.05 for 5 %)");
        }
        boolean cnss = Boolean.TRUE.equals(r.cnssSubject());
        boolean ir = Boolean.TRUE.equals(r.irSubject());
        if (PayrollEngine.G_ADD_TO_NET.equals(group)) {
            // Added to net: free of IR and CNSS up to its cap; the excess is taxable gross.
            cnss = false;
            ir = false;
        } else {
            cap = null;
        }
        if (PayrollEngine.G_DEDUCT_FROM_NET.equals(group)) {
            cnss = false;
            ir = false;
        }
        boolean recurring = Boolean.TRUE.equals(r.recurring());
        boolean deduction = PayrollEngine.G_DEDUCT_FROM_NET.equals(group);
        boolean defaultBases = PayrollEngine.G_GROSS.equals(group) && ir;
        boolean inSeniority = !deduction && flag(r.inSeniorityBase(), defaultBases);
        boolean inOvertime = !deduction && flag(r.inOvertimeBase(), defaultBases);
        boolean variable = PayrollEngine.G_GROSS.equals(group) && Boolean.TRUE.equals(r.variablePay());
        boolean loan = deduction && Boolean.TRUE.equals(r.loanRepayment());
        if (id == null) {
            String code = upper(r.code());
            if (!CODE.matcher(code).matches()) {
                throw new IllegalArgumentException("A code is 2 to 40 capital letters, digits or _ and starts with a letter");
            }
            if (PayrollEngine.RESERVED_CODES.contains(code) || code.endsWith("_EXCESS")
                    || PayrollAccountService.CONTRIBUTIONS.containsKey(code)) {
                throw new IllegalArgumentException("This code is used by the payroll itself: choose another");
            }
            try {
                id = jdbc.queryForObject("""
                        INSERT INTO payroll_element (organization_id, code, label, grp, input_mode, default_value, cnss_subject, ir_subject,
                            exempt_cap, recurring, account_code, active, position, in_seniority_base, in_overtime_base, variable_pay,
                            loan_repayment)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 100, ?, ?, ?, ?) RETURNING id
                        """, UUID.class, orgId, code, label, group, mode, def, cnss, ir, cap, recurring, account, active, inSeniority,
                        inOvertime, variable, loan);
            } catch (DuplicateKeyException e) {
                throw new IllegalArgumentException("Another element already has the code " + code);
            }
        } else {
            jdbc.update("""
                    UPDATE payroll_element SET label = ?, grp = ?, input_mode = ?, default_value = ?, cnss_subject = ?, ir_subject = ?,
                        exempt_cap = ?, recurring = ?, account_code = ?, active = ?, in_seniority_base = ?, in_overtime_base = ?,
                        variable_pay = ?, loan_repayment = ?, updated_at = now()
                    WHERE organization_id = ? AND id = ?
                    """, label, group, mode, def, cnss, ir, cap, recurring, account, active, inSeniority, inOvertime, variable, loan,
                    orgId, id);
            if (!recurring) {
                jdbc.update("UPDATE payroll_element_assignment SET deleted_at = now() WHERE organization_id = ? AND element_id = ? "
                        + "AND deleted_at IS NULL", orgId, id);
            }
        }
        return get(id);
    }

    /** Deletes an unused custom element; one already used in a month is deactivated instead (its history stays). */
    @Transactional
    public PayrollCoreDtos.Element delete(UUID id) {
        UUID orgId = org();
        PayrollCoreDtos.Element e = get(id);
        if (e.system() || e.used()) {
            jdbc.update("UPDATE payroll_element SET active = FALSE, updated_at = now() WHERE organization_id = ? AND id = ?", orgId, id);
            return get(id);
        }
        jdbc.update("UPDATE payroll_element_assignment SET deleted_at = now() WHERE organization_id = ? AND element_id = ?", orgId, id);
        jdbc.update("UPDATE payroll_element SET deleted_at = now(), active = FALSE WHERE organization_id = ? AND id = ?", orgId, id);
        return null;
    }

    /** Replaces who receives a recurring element every month. */
    @Transactional
    public PayrollCoreDtos.Element saveAssignments(UUID id, List<PayrollCoreDtos.Assignment> in) {
        UUID orgId = org();
        PayrollCoreDtos.Element e = get(id);
        if (!e.recurring()) throw new IllegalArgumentException("Only a recurring element is given every month: enter the others as variables");
        List<Object[]> rows = new ArrayList<>();
        for (PayrollCoreDtos.Assignment a : in == null ? List.<PayrollCoreDtos.Assignment>of() : in) {
            if (a == null) continue;
            String target = upper(a.targetType());
            if (!PayrollCoreDtos.TARGETS.contains(target)) throw new IllegalArgumentException("Assign to an employee or a department");
            UUID employee = null;
            String department = null;
            if (target.equals("EMPLOYEE")) {
                employee = a.employeeId();
                requireEmployee(orgId, employee);
            } else {
                department = required(a.department(), "Each assignment needs a department");
            }
            BigDecimal value = a.value() != null ? a.value() : e.defaultValue();
            if (value == null || value.signum() <= 0) throw new IllegalArgumentException("Each assignment needs a value above zero");
            if (e.inputMode().equals("PERCENT_OF_BASE") && value.compareTo(BigDecimal.ONE) > 0) {
                throw new IllegalArgumentException("A percentage of the base is a rate between 0 and 1 (0.05 for 5 %)");
            }
            BigDecimal qty = a.quantity();
            if (e.inputMode().equals("QTY_X_RATE") && (qty == null || qty.signum() <= 0)) {
                throw new IllegalArgumentException("Each assignment of " + e.label() + " needs a quantity");
            }
            rows.add(new Object[]{orgId, id, target, employee, department, a.value(), qty});
        }
        jdbc.update("UPDATE payroll_element_assignment SET deleted_at = now() WHERE organization_id = ? AND element_id = ? AND deleted_at IS NULL",
                orgId, id);
        jdbc.batchUpdate("""
                INSERT INTO payroll_element_assignment (organization_id, element_id, target_type, employee_id, department, value, quantity)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, rows);
        return get(id);
    }

    // ── Commission rates ──

    /** Every active product, with its commission rate when it has one. */
    public List<PayrollCoreDtos.CommissionRate> commissionRates() {
        return jdbc.query("""
                SELECT p.id, p.sku, p.name, p.unit_price, c.rate, c.daily_threshold, COALESCE(c.active, FALSE) AS active
                FROM product p LEFT JOIN payroll_commission_rate c ON c.product_id = p.id AND c.organization_id = p.organization_id
                WHERE p.organization_id = ? AND p.deleted_at IS NULL AND (p.is_active OR c.rate IS NOT NULL)
                ORDER BY p.sku
                """, (rs, i) -> new PayrollCoreDtos.CommissionRate(rs.getObject("id", UUID.class), rs.getString("sku"), rs.getString("name"),
                rs.getBigDecimal("unit_price"), rs.getBigDecimal("rate"), rs.getBigDecimal("daily_threshold"), rs.getBoolean("active")), org());
    }

    @Transactional
    public List<PayrollCoreDtos.CommissionRate> saveCommissionRates(List<PayrollCoreDtos.CommissionRate> in) {
        UUID orgId = org();
        for (PayrollCoreDtos.CommissionRate c : in == null ? List.<PayrollCoreDtos.CommissionRate>of() : in) {
            if (c == null || c.productId() == null) continue;
            if (!Boolean.TRUE.equals(jdbc.queryForObject(
                    "SELECT EXISTS (SELECT 1 FROM product WHERE organization_id = ? AND id = ? AND deleted_at IS NULL)",
                    Boolean.class, orgId, c.productId()))) {
                throw new ResourceNotFoundException("Product not found");
            }
            if (c.rate() == null) {
                jdbc.update("UPDATE payroll_commission_rate SET active = FALSE, updated_at = now(), updated_by = ? "
                        + "WHERE organization_id = ? AND product_id = ?", PayrollParameterService.currentUser(), orgId, c.productId());
                continue;
            }
            if (c.rate().signum() < 0 || c.rate().compareTo(BigDecimal.ONE) > 0) {
                throw new IllegalArgumentException("A commission rate is between 0 and 1 (0.03 for 3 %)");
            }
            if (c.dailyThreshold() != null && c.dailyThreshold().signum() < 0) {
                throw new IllegalArgumentException("A daily threshold cannot be negative");
            }
            jdbc.update("""
                    INSERT INTO payroll_commission_rate (organization_id, product_id, rate, daily_threshold, active, updated_by)
                    VALUES (?, ?, ?, ?, ?, ?)
                    ON CONFLICT (organization_id, product_id) DO UPDATE SET rate = EXCLUDED.rate,
                        daily_threshold = EXCLUDED.daily_threshold, active = EXCLUDED.active, updated_by = EXCLUDED.updated_by,
                        updated_at = now()
                    """, orgId, c.productId(), c.rate(), c.dailyThreshold(), c.active(), PayrollParameterService.currentUser());
        }
        return commissionRates();
    }

    // ── The month's variables ──

    public List<PayrollCoreDtos.Variable> variables(UUID runId) {
        return jdbc.query("""
                SELECT v.*, e.first_name || ' ' || e.last_name AS employee_name, el.code AS element_code, p.sku
                FROM payroll_variable v JOIN employee e ON e.id = v.employee_id
                LEFT JOIN payroll_element el ON el.id = v.element_id LEFT JOIN product p ON p.id = v.product_id
                WHERE v.organization_id = ? AND v.calc_run_id = ? ORDER BY v.position
                """, (rs, i) -> new PayrollCoreDtos.Variable(rs.getObject("id", UUID.class), rs.getObject("employee_id", UUID.class),
                rs.getString("employee_name"), rs.getObject("element_id", UUID.class), rs.getString("element_code"),
                rs.getObject("product_id", UUID.class), rs.getString("sku"), rs.getString("label"), rs.getBigDecimal("quantity"),
                rs.getBigDecimal("rate"), rs.getBigDecimal("amount"), rs.getBigDecimal("days"), rs.getBigDecimal("unit_price"),
                rs.getString("source")), org(), runId);
    }

    /** Replaces the variables of a DRAFT month (the caller locks it and recalculates). */
    void replaceVariables(UUID orgId, UUID runId, List<PayrollCoreDtos.Variable> in) {
        List<PayrollCoreDtos.Variable> valid = new ArrayList<>();
        int n = 0;
        for (PayrollCoreDtos.Variable v : in == null ? List.<PayrollCoreDtos.Variable>of() : in) {
            n++;
            if (v == null) continue;
            try {
                valid.add(validate(orgId, v, v.source()));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("Variable " + n + ": " + e.getMessage());
            }
        }
        jdbc.update("DELETE FROM payroll_variable WHERE organization_id = ? AND calc_run_id = ?", orgId, runId);
        insert(orgId, runId, valid, 0);
    }

    /**
     * Adds the rows of a spreadsheet (xlsx or csv) to a DRAFT month's variables; nothing is added when a row is wrong.
     * Columns (first row, in any order): employee (CIN or "first last name"), element (code) or product (SKU), quantity,
     * rate, amount, days, unit_price, label.
     */
    PayrollCoreDtos.ImportResult importVariables(UUID orgId, UUID runId, String filename, byte[] bytes) {
        List<List<String>> table = table(filename, bytes);
        if (table.size() < 2) return new PayrollCoreDtos.ImportResult(0, List.of(new PayrollCoreDtos.ImportError(1, "The file has no rows")));
        Map<String, Integer> col = new HashMap<>();
        List<String> header = table.get(0);
        for (int c = 0; c < header.size(); c++) {
            String h = norm(header.get(c));
            String key = switch (h) {
                case "employee", "employe", "salarie", "cin", "matricule", "name", "nom" -> "employee";
                case "element", "code", "rubrique" -> "element";
                case "product", "produit", "sku", "reference", "ref" -> "product";
                case "quantity", "quantite", "qty", "qte" -> "quantity";
                case "rate", "taux" -> "rate";
                case "amount", "montant" -> "amount";
                case "days", "jours" -> "days";
                case "unit_price", "unitprice", "prix", "prix_unitaire" -> "unit_price";
                case "label", "libelle" -> "label";
                default -> null;
            };
            if (key != null) col.putIfAbsent(key, c);
        }
        if (!col.containsKey("employee") || (!col.containsKey("element") && !col.containsKey("product"))) {
            return new PayrollCoreDtos.ImportResult(0, List.of(new PayrollCoreDtos.ImportError(1,
                    "The first row needs the columns employee and element (or product)")));
        }
        Map<String, UUID> employees = new HashMap<>();
        jdbc.query("SELECT id, cin, first_name, last_name FROM employee WHERE organization_id = ? AND deleted_at IS NULL", rs -> {
            UUID id = rs.getObject("id", UUID.class);
            if (rs.getString("cin") != null) employees.put(norm(rs.getString("cin")), id);
            employees.putIfAbsent(norm(rs.getString("first_name") + " " + rs.getString("last_name")), id);
            employees.putIfAbsent(norm(rs.getString("last_name") + " " + rs.getString("first_name")), id);
        }, orgId);
        Map<String, UUID> elements = new HashMap<>();
        jdbc.query("SELECT id, code FROM payroll_element WHERE organization_id = ? AND deleted_at IS NULL AND active", rs -> {
            elements.put(rs.getString("code"), rs.getObject("id", UUID.class));
        }, orgId);
        Map<String, UUID> products = new HashMap<>();
        jdbc.query("SELECT id, sku FROM product WHERE organization_id = ? AND deleted_at IS NULL", rs -> {
            products.put(rs.getString("sku").trim().toUpperCase(Locale.ROOT), rs.getObject("id", UUID.class));
        }, orgId);
        List<PayrollCoreDtos.Variable> valid = new ArrayList<>();
        List<PayrollCoreDtos.ImportError> errors = new ArrayList<>();
        for (int r = 1; r < table.size(); r++) {
            List<String> row = table.get(r);
            if (row.stream().allMatch(s -> s == null || s.isBlank())) continue;
            try {
                String who = cell(row, col.get("employee"));
                UUID employee = who == null ? null : employees.get(norm(who));
                if (employee == null) throw new IllegalArgumentException("Employee not found: " + (who == null ? "(empty)" : who));
                String el = cell(row, col.get("element"));
                String sku = cell(row, col.get("product"));
                UUID elementId = null, productId = null;
                if (el != null) {
                    elementId = elements.get(el.trim().toUpperCase(Locale.ROOT));
                    if (elementId == null) throw new IllegalArgumentException("Unknown or inactive element: " + el);
                } else if (sku != null) {
                    productId = products.get(sku.trim().toUpperCase(Locale.ROOT));
                    if (productId == null) throw new IllegalArgumentException("Unknown product: " + sku);
                } else {
                    throw new IllegalArgumentException("Each row needs an element or a product");
                }
                valid.add(validate(orgId, new PayrollCoreDtos.Variable(null, employee, null, elementId, null, productId, null,
                        cell(row, col.get("label")), number(row, col.get("quantity")), number(row, col.get("rate")),
                        number(row, col.get("amount")), number(row, col.get("days")), number(row, col.get("unit_price")), "IMPORT"),
                        "IMPORT"));
            } catch (IllegalArgumentException e) {
                errors.add(new PayrollCoreDtos.ImportError(r + 1, e.getMessage()));
            }
        }
        if (!errors.isEmpty()) return new PayrollCoreDtos.ImportResult(0, errors);
        Integer last = jdbc.queryForObject("SELECT COALESCE(max(position), -1) FROM payroll_variable WHERE organization_id = ? AND calc_run_id = ?",
                Integer.class, orgId, runId);
        insert(orgId, runId, valid, last == null ? 0 : last + 1);
        return new PayrollCoreDtos.ImportResult(valid.size(), List.of());
    }

    private void insert(UUID orgId, UUID runId, List<PayrollCoreDtos.Variable> valid, int from) {
        List<Object[]> rows = new ArrayList<>();
        int pos = from;
        for (PayrollCoreDtos.Variable v : valid) {
            rows.add(new Object[]{orgId, runId, v.employeeId(), v.elementId(), v.productId(), v.label(), v.quantity(), v.rate(), v.amount(),
                    v.days(), v.unitPrice(), v.source(), pos++});
        }
        jdbc.batchUpdate("""
                INSERT INTO payroll_variable (organization_id, calc_run_id, employee_id, element_id, product_id, label, quantity, rate,
                    amount, days, unit_price, source, position)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, rows);
    }

    private PayrollCoreDtos.Variable validate(UUID orgId, PayrollCoreDtos.Variable v, String source) {
        requireEmployee(orgId, v.employeeId());
        String label = blank(v.label());
        String src = "IMPORT".equals(source) ? "IMPORT" : "MANUAL";
        UUID elementId = v.elementId();
        if (elementId == null && blank(v.elementCode()) != null) {
            List<UUID> found = jdbc.queryForList("SELECT id FROM payroll_element WHERE organization_id = ? AND code = ? AND deleted_at IS NULL",
                    UUID.class, orgId, v.elementCode().trim().toUpperCase(Locale.ROOT));
            if (found.isEmpty()) throw new IllegalArgumentException("Unknown element: " + v.elementCode());
            elementId = found.get(0);
        }
        if ((elementId == null) == (v.productId() == null)) throw new IllegalArgumentException("Choose an element or a product");
        if (v.productId() != null) {
            List<Map<String, Object>> rate = jdbc.queryForList("""
                    SELECT c.rate, c.daily_threshold FROM payroll_commission_rate c JOIN product p ON p.id = c.product_id
                    WHERE c.organization_id = ? AND c.product_id = ? AND c.active AND p.deleted_at IS NULL
                    """, orgId, v.productId());
            if (rate.isEmpty()) throw new IllegalArgumentException("This product has no commission rate: set it in the payroll settings");
            BigDecimal qty = positive(v.quantity(), "a quantity sold");
            BigDecimal days = v.days();
            if (rate.get(0).get("daily_threshold") != null && (days == null || days.signum() <= 0)) {
                throw new IllegalArgumentException("This product has a daily threshold: give the number of days worked");
            }
            BigDecimal price = v.unitPrice();
            if (price != null && price.signum() < 0) throw new IllegalArgumentException("A unit price cannot be negative");
            return new PayrollCoreDtos.Variable(null, v.employeeId(), null, null, null, v.productId(), null, label, qty, null, null, days,
                    price == null ? null : price.setScale(2, RoundingMode.HALF_UP), src);
        }
        List<Map<String, Object>> found = jdbc.queryForList("""
                SELECT input_mode, default_value, active, label FROM payroll_element WHERE organization_id = ? AND id = ? AND deleted_at IS NULL
                """, orgId, elementId);
        if (found.isEmpty()) throw new IllegalArgumentException("Pay element not found");
        if (!Boolean.TRUE.equals(found.get(0).get("active"))) throw new IllegalArgumentException(found.get(0).get("label") + " is deactivated");
        String mode = (String) found.get(0).get("input_mode");
        BigDecimal def = (BigDecimal) found.get(0).get("default_value");
        return switch (mode) {
            case "AMOUNT" -> new PayrollCoreDtos.Variable(null, v.employeeId(), null, elementId, null, null, null, label, null, null,
                    positive(v.amount(), "an amount").setScale(2, RoundingMode.HALF_UP), null, null, src);
            case "PERCENT_OF_BASE" -> {
                BigDecimal rate = v.rate() != null ? v.rate() : def;
                if (rate == null || rate.signum() <= 0 || rate.compareTo(BigDecimal.ONE) > 0) {
                    throw new IllegalArgumentException("A percentage of the base is a rate between 0 and 1 (0.05 for 5 %)");
                }
                yield new PayrollCoreDtos.Variable(null, v.employeeId(), null, elementId, null, null, null, label, null, rate, null, null,
                        null, src);
            }
            default -> {
                BigDecimal qty = positive(v.quantity(), "a quantity");
                BigDecimal rate = v.rate() != null ? v.rate() : def;
                if (rate == null || rate.signum() <= 0) throw new IllegalArgumentException("Give a rate per unit (or a default on the element)");
                yield new PayrollCoreDtos.Variable(null, v.employeeId(), null, elementId, null, null, null, label, qty, rate, null, null,
                        null, src);
            }
        };
    }

    // ── For the calculation ──

    /** An element as the calculation reads it. */
    record Def(UUID id, String code, String label, String group, String inputMode, BigDecimal defaultValue, boolean cnss, boolean ir,
               BigDecimal exemptCap, String capParameter, boolean recurring, String account, boolean active, boolean inSeniorityBase,
               boolean inOvertimeBase, boolean variablePay, boolean loanRepayment) {}

    Map<String, Def> definitions(UUID orgId) {
        ensure(orgId);
        Map<String, Def> out = new LinkedHashMap<>();
        jdbc.query("SELECT * FROM payroll_element WHERE organization_id = ? AND deleted_at IS NULL ORDER BY position, label", rs -> {
            out.put(rs.getString("code"), new Def(rs.getObject("id", UUID.class), rs.getString("code"), rs.getString("label"),
                    rs.getString("grp"), rs.getString("input_mode"), rs.getBigDecimal("default_value"), rs.getBoolean("cnss_subject"),
                    rs.getBoolean("ir_subject"), rs.getBigDecimal("exempt_cap"), rs.getString("cap_parameter"),
                    rs.getBoolean("recurring"), rs.getString("account_code"), rs.getBoolean("active"), rs.getBoolean("in_seniority_base"),
                    rs.getBoolean("in_overtime_base"), rs.getBoolean("variable_pay"), rs.getBoolean("loan_repayment")));
        }, orgId);
        return out;
    }

    /**
     * Each employee's elements for the month: the recurring elements assigned to them (or to their department; their
     * own assignment wins) then the month's variables. A cap from a parameter not confirmed yet stops the calculation.
     */
    Map<UUID, List<PayrollEngine.Element>> resolve(UUID orgId, UUID runId, List<PayrollEngine.EmployeeInput> staff,
                                                   Map<String, Def> defs, PayrollParameters p) {
        return resolve(orgId, runId, staff, defs, p, Map.of(), Map.of());
    }

    /**
     * departments: what each employee's department assignments match (their department, then their org unit and its
     * parents, the unit first); housing: [BENEFIT or ALLOWANCE, monthly amount] from the profile.
     */
    Map<UUID, List<PayrollEngine.Element>> resolve(UUID orgId, UUID runId, List<PayrollEngine.EmployeeInput> staff,
                                                   Map<String, Def> defs, PayrollParameters p, Map<UUID, List<String>> departments,
                                                   Map<UUID, Object[]> housing) {
        Map<UUID, Def> byId = new HashMap<>();
        defs.values().forEach(d -> byId.put(d.id(), d));
        Map<UUID, Map<UUID, Object[]>> own = new HashMap<>();
        Map<String, Map<UUID, Object[]>> dept = new HashMap<>();
        jdbc.query("""
                SELECT a.* FROM payroll_element_assignment a JOIN payroll_element el ON el.id = a.element_id
                WHERE a.organization_id = ? AND a.deleted_at IS NULL AND el.deleted_at IS NULL AND el.active AND el.recurring
                ORDER BY a.created_at
                """, rs -> {
            Object[] v = {rs.getBigDecimal("value"), rs.getBigDecimal("quantity")};
            UUID el = rs.getObject("element_id", UUID.class);
            if ("EMPLOYEE".equals(rs.getString("target_type"))) {
                own.computeIfAbsent(rs.getObject("employee_id", UUID.class), k -> new LinkedHashMap<>()).put(el, v);
            } else {
                dept.computeIfAbsent(norm(rs.getString("department")), k -> new LinkedHashMap<>()).put(el, v);
            }
        }, orgId);
        Map<UUID, List<PayrollEngine.Element>> out = new HashMap<>();
        for (PayrollEngine.EmployeeInput e : staff) {
            Map<UUID, Object[]> mine = new LinkedHashMap<>();
            List<String> names = new ArrayList<>(departments.getOrDefault(e.id(),
                    e.department() == null ? List.of() : List.of(e.department())));
            java.util.Collections.reverse(names); // the top unit first: the closer the unit, the more it wins
            for (String n : names) mine.putAll(dept.getOrDefault(norm(n), Map.of()));
            mine.putAll(own.getOrDefault(e.id(), Map.of()));
            List<PayrollEngine.Element> list = new ArrayList<>();
            // In the catalogue's order.
            for (Def d : defs.values()) {
                Object[] v = mine.get(d.id());
                if (v == null) continue;
                BigDecimal value = v[0] != null ? (BigDecimal) v[0] : d.defaultValue();
                list.add(element(d, null, value, (BigDecimal) v[1], e.baseSalary(), true, p));
            }
            Object[] h = housing.get(e.id());
            if (h != null) {
                List<String> codes = "ALLOWANCE".equals(h[0]) ? List.of(HOUSING_ALLOWANCE) : List.of(HOUSING_BENEFIT, HOUSING_BENEFIT_BACK);
                for (String c : codes) {
                    Def d = defs.get(c);
                    if (d != null && d.active()) list.add(element(d, null, (BigDecimal) h[1], null, e.baseSalary(), true, p));
                }
            }
            out.put(e.id(), list);
        }
        Def commission = defs.get(COMMISSION);
        jdbc.query("""
                SELECT v.*, p.sku, p.name AS product_name, p.unit_price AS product_price, c.rate AS commission_rate, c.daily_threshold
                FROM payroll_variable v LEFT JOIN product p ON p.id = v.product_id
                LEFT JOIN payroll_commission_rate c ON c.product_id = v.product_id AND c.organization_id = v.organization_id
                WHERE v.organization_id = ? AND v.calc_run_id = ? ORDER BY v.position
                """, rs -> {
            UUID employee = rs.getObject("employee_id", UUID.class);
            List<PayrollEngine.Element> list = out.get(employee);
            if (list == null) return; // not employed this month
            UUID productId = rs.getObject("product_id", UUID.class);
            String label = rs.getString("label");
            if (productId != null) {
                BigDecimal rate = rs.getBigDecimal("commission_rate");
                if (rate == null) throw new IllegalArgumentException("The product " + rs.getString("sku") + " has no commission rate");
                BigDecimal price = rs.getBigDecimal("unit_price") != null ? rs.getBigDecimal("unit_price") : rs.getBigDecimal("product_price");
                BigDecimal units = rs.getBigDecimal("quantity");
                BigDecimal threshold = rs.getBigDecimal("daily_threshold");
                BigDecimal days = rs.getBigDecimal("days");
                if (threshold != null && days != null) units = units.subtract(threshold.multiply(days)).max(BigDecimal.ZERO);
                BigDecimal sales = PayrollEngine.money(units.multiply(price));
                list.add(new PayrollEngine.Element(COMMISSION, label != null ? label : "Commission " + rs.getString("sku") + " – "
                        + rs.getString("product_name"), PayrollEngine.G_GROSS, commission == null || commission.cnss(),
                        commission == null || commission.ir(), null, null, sales, rate, units, PayrollEngine.money(sales.multiply(rate)), false,
                        commission == null || commission.inSeniorityBase(), commission == null || commission.inOvertimeBase(),
                        commission == null || commission.variablePay(), false));
                return;
            }
            Def d = byId.get(rs.getObject("element_id", UUID.class));
            if (d == null) return;
            BigDecimal value = switch (d.inputMode()) {
                case "AMOUNT" -> rs.getBigDecimal("amount");
                default -> rs.getBigDecimal("rate") != null ? rs.getBigDecimal("rate") : d.defaultValue();
            };
            PayrollEngine.EmployeeInput e = staff.stream().filter(s -> s.id().equals(employee)).findFirst().orElseThrow();
            list.add(element(d, label, value, rs.getBigDecimal("quantity"), e.baseSalary(), false, p));
        }, orgId, runId);
        return out;
    }

    private static PayrollEngine.Element element(Def d, String label, BigDecimal value, BigDecimal qty, BigDecimal baseSalary,
                                                 boolean recurring, PayrollParameters p) {
        BigDecimal v = value == null ? BigDecimal.ZERO : value;
        BigDecimal base = null, rate = null, amount;
        switch (d.inputMode()) {
            case "PERCENT_OF_BASE" -> {
                base = baseSalary;
                rate = v;
                amount = PayrollEngine.money(baseSalary.multiply(v));
            }
            case "QTY_X_RATE" -> {
                // The unit rate is an amount (30 MAD a meal), shown as the base with the quantity, not as a percentage.
                base = v;
                amount = PayrollEngine.money((qty == null ? BigDecimal.ZERO : qty).multiply(v));
            }
            default -> amount = PayrollEngine.money(v);
        }
        BigDecimal cap = null;
        if (PayrollEngine.G_ADD_TO_NET.equals(d.group())) {
            if (d.exemptCap() != null) cap = d.exemptCap();
            else if (d.capParameter() != null && amount.signum() > 0) cap = p.get(d.capParameter());
        }
        boolean prorate = recurring && !"QTY_X_RATE".equals(d.inputMode());
        return new PayrollEngine.Element(d.code(), label != null ? label : d.label(), d.group(), d.cnss(), d.ir(), cap,
                d.exemptCap() == null ? d.capParameter() : null, base, rate, "QTY_X_RATE".equals(d.inputMode()) ? qty : null, amount,
                prorate, d.inSeniorityBase(), d.inOvertimeBase(), d.variablePay(), d.loanRepayment());
    }

    // ── Helpers ──

    private static boolean flag(Boolean asked, boolean otherwise) {
        return asked == null ? otherwise : asked;
    }

    private void requireEmployee(UUID orgId, UUID employeeId) {
        if (employeeId == null || !Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM employee WHERE organization_id = ? AND id = ? AND deleted_at IS NULL)",
                Boolean.class, orgId, employeeId))) {
            throw new ResourceNotFoundException("Employee not found");
        }
    }

    private static List<List<String>> table(String filename, byte[] bytes) {
        String name = filename == null ? "" : filename.toLowerCase(Locale.ROOT);
        List<List<String>> out = new ArrayList<>();
        if (name.endsWith(".csv") || name.endsWith(".txt")) {
            String text = new String(bytes, StandardCharsets.UTF_8).replace("﻿", "");
            String[] lines = text.split("\\r?\\n");
            String sep = lines.length > 0 && lines[0].contains(";") ? ";" : ",";
            for (String l : lines) {
                List<String> row = new ArrayList<>();
                for (String c : l.split(Pattern.quote(sep), -1)) row.add(c.trim().replaceAll("^\"|\"$", ""));
                out.add(row);
            }
            return out;
        }
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(bytes))) {
            DataFormatter fmt = new DataFormatter(Locale.ROOT);
            Sheet sheet = wb.getSheetAt(0);
            for (Row r : sheet) {
                List<String> row = new ArrayList<>();
                for (int c = 0; c < Math.max(0, r.getLastCellNum()); c++) {
                    Cell cell = r.getCell(c);
                    row.add(cell == null ? "" : fmt.formatCellValue(cell).trim());
                }
                while (out.size() < r.getRowNum()) out.add(List.of());
                out.add(row);
            }
            return out;
        } catch (IOException | RuntimeException e) {
            throw new IllegalArgumentException("The file could not be read: send an .xlsx or .csv file");
        }
    }

    private static String cell(List<String> row, Integer c) {
        if (c == null || c >= row.size()) return null;
        String s = row.get(c);
        return s == null || s.isBlank() ? null : s.trim();
    }

    private static BigDecimal number(List<String> row, Integer c) {
        String s = cell(row, c);
        if (s == null) return null;
        String t = s.replace(" ", "").replace(" ", "");
        if (t.contains(",") && !t.contains(".")) t = t.replace(',', '.');
        else t = t.replace(",", "");
        try {
            return new BigDecimal(t);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Not a number: " + s);
        }
    }

    static String norm(String s) {
        if (s == null) return "";
        String n = Normalizer.normalize(s, Normalizer.Form.NFD).replaceAll("\\p{M}", "");
        return n.trim().toLowerCase(Locale.ROOT).replaceAll("[\\s_]+", "_");
    }

    private static BigDecimal positive(BigDecimal v, String what) {
        if (v == null || v.signum() <= 0) throw new IllegalArgumentException("Give " + what + " above zero");
        return v;
    }

    private static String required(String s, String message) {
        String v = blank(s);
        if (v == null) throw new IllegalArgumentException(message);
        return v;
    }

    private static String blank(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    private static String upper(String s) {
        return s == null ? "" : s.trim().toUpperCase(Locale.ROOT);
    }
}
