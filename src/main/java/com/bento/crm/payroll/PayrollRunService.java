package com.bento.crm.payroll;

import com.bento.crm.common.context.TenantContext;
import com.bento.crm.common.exception.ResourceNotFoundException;
import com.bento.crm.ledger.model.LedgerEntry;
import com.bento.crm.ledger.repository.LedgerCostCenterRepository;
import com.bento.crm.ledger.repository.LedgerEntryRepository;
import com.bento.crm.ledger.service.LedgerPostingService;
import com.bento.crm.ledger.service.LedgerPostingService.PostingLine;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The month's payroll totals as the payroll provider gives them (no calculation). Each run posts
 * one OD entry: 6171 gross and 6174 employer social debited (split by cost center when asked, the
 * rest without one), 4441 employee + employer social, 4452 income tax, 4432 other deductions and
 * net pay credited. Saving again reverses the entry and posts a new one; deleting reverses it.
 */
@Service
@RequiredArgsConstructor
public class PayrollRunService {

    public static final String SOURCE = "PAYROLL";
    private static final BigDecimal ZERO = BigDecimal.ZERO.setScale(2);
    private static final BigDecimal HUNDRED = new BigDecimal("100");

    private final JdbcTemplate jdbc;
    private final LedgerPostingService posting;
    private final LedgerEntryRepository entries;
    private final LedgerCostCenterRepository costCenters;

    private static UUID org() {
        return TenantContext.getCurrentOrganizationId();
    }

    public List<PayrollDtos.Run> list(Integer year) {
        UUID orgId = org();
        String sql = "SELECT * FROM payroll_run WHERE organization_id = ? AND deleted_at IS NULL"
                + (year == null ? "" : " AND period LIKE ?") + " ORDER BY period";
        Object[] args = year == null ? new Object[]{orgId} : new Object[]{orgId, year + "-%"};
        List<PayrollDtos.Run> runs = jdbc.query(sql, (rs, i) -> new PayrollDtos.Run(rs.getObject("id", UUID.class),
                rs.getString("period"), rs.getObject("run_date", LocalDate.class), rs.getBigDecimal("gross_salaries"),
                rs.getBigDecimal("employee_social"), rs.getBigDecimal("income_tax"), rs.getBigDecimal("other_deductions"),
                rs.getBigDecimal("net_pay"), rs.getBigDecimal("employer_social"), List.of(), rs.getString("notes"),
                rs.getObject("entry_id", UUID.class)), args);
        if (runs.isEmpty()) return runs;
        Map<UUID, List<PayrollDtos.Allocation>> splits = new HashMap<>();
        jdbc.query("""
                SELECT a.run_id, a.cost_center_id, a.percent FROM payroll_run_allocation a JOIN payroll_run r ON r.id = a.run_id
                WHERE a.organization_id = ? AND r.deleted_at IS NULL ORDER BY a.position
                """, rs -> {
            splits.computeIfAbsent(rs.getObject("run_id", UUID.class), k -> new ArrayList<>())
                    .add(new PayrollDtos.Allocation(rs.getObject("cost_center_id", UUID.class), rs.getBigDecimal("percent")));
        }, orgId);
        return runs.stream().map(r -> new PayrollDtos.Run(r.id(), r.period(), r.date(), r.grossSalaries(), r.employeeSocial(),
                r.incomeTax(), r.otherDeductions(), r.netPay(), r.employerSocial(), splits.getOrDefault(r.id(), List.of()),
                r.notes(), r.entryId())).toList();
    }

    public PayrollDtos.Run get(UUID id) {
        return list(null).stream().filter(r -> r.id().equals(id)).findFirst()
                .orElseThrow(() -> new ResourceNotFoundException("Payroll run not found"));
    }

    @Transactional
    public PayrollDtos.Run save(UUID id, PayrollDtos.RunRequest r) {
        UUID orgId = org();
        Values v = validate(orgId, r);
        UUID previousEntry = null;
        try {
            if (id == null) {
                id = jdbc.queryForObject("""
                        INSERT INTO payroll_run (organization_id, period, run_date, gross_salaries, employee_social, income_tax,
                                                 other_deductions, net_pay, employer_social, notes)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id
                        """, UUID.class, orgId, v.period, v.date, v.gross, v.employeeSocial, v.incomeTax, v.other, v.net,
                        v.employerSocial, v.notes);
            } else {
                refuseCalculated(orgId, id);
                List<UUID> found = jdbc.queryForList(
                        "SELECT entry_id FROM payroll_run WHERE organization_id = ? AND id = ? AND deleted_at IS NULL FOR UPDATE",
                        UUID.class, orgId, id);
                if (found.isEmpty()) throw new ResourceNotFoundException("Payroll run not found");
                previousEntry = found.get(0);
                jdbc.update("""
                        UPDATE payroll_run SET period = ?, run_date = ?, gross_salaries = ?, employee_social = ?, income_tax = ?,
                            other_deductions = ?, net_pay = ?, employer_social = ?, notes = ?, updated_at = now(), version = version + 1
                        WHERE organization_id = ? AND id = ?
                        """, v.period, v.date, v.gross, v.employeeSocial, v.incomeTax, v.other, v.net, v.employerSocial, v.notes,
                        orgId, id);
            }
        } catch (DuplicateKeyException e) {
            throw new IllegalArgumentException("A payroll run already exists for " + v.period);
        }
        jdbc.update("DELETE FROM payroll_run_allocation WHERE organization_id = ? AND run_id = ?", orgId, id);
        int pos = 0;
        for (PayrollDtos.Allocation a : v.splits) {
            jdbc.update("INSERT INTO payroll_run_allocation (organization_id, run_id, cost_center_id, percent, position) VALUES (?, ?, ?, ?, ?)",
                    orgId, id, a.costCenterId(), a.percent(), pos++);
        }
        reverse(orgId, previousEntry);
        LedgerEntry entry = posting.postManual(orgId, "OD", v.date, "Paie " + v.period, SOURCE, id, "Paie " + v.period,
                lines(orgId, v));
        jdbc.update("UPDATE payroll_run SET entry_id = ? WHERE id = ?", entry.getId(), id);
        return get(id);
    }

    /**
     * The run of a validated calculated month: its totals as a payroll run (listed with the others, so bank lines keep
     * clearing 4432 / 4441 / 4452) and the entry posted from the month's breakdown. Only PayrollCalcService calls it.
     */
    @Transactional
    PayrollDtos.Run postCalculated(PayrollDtos.RunRequest r, List<PostingLine> lines) {
        UUID orgId = org();
        Values v = validate(orgId, r);
        UUID id;
        try {
            id = jdbc.queryForObject("""
                    INSERT INTO payroll_run (organization_id, period, run_date, gross_salaries, employee_social, income_tax,
                                             other_deductions, net_pay, employer_social, notes)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id
                    """, UUID.class, orgId, v.period, v.date, v.gross, v.employeeSocial, v.incomeTax, v.other, v.net,
                    v.employerSocial, v.notes);
        } catch (DuplicateKeyException e) {
            throw new IllegalArgumentException("A payroll run already exists for " + v.period);
        }
        LedgerEntry entry = posting.postManual(orgId, "OD", v.date, "Paie " + v.period, SOURCE, id, "Paie " + v.period, lines);
        jdbc.update("UPDATE payroll_run SET entry_id = ? WHERE id = ?", entry.getId(), id);
        return get(id);
    }

    @Transactional
    public void delete(UUID id) {
        refuseCalculated(org(), id);
        reverseAndDelete(id);
    }

    /**
     * Deletes the run and reverses its entry, also for a run a validated calculation posted: only
     * PayrollCalcService calls it, when a calculated month is reopened.
     */
    @Transactional
    void reverseAndDelete(UUID id) {
        UUID orgId = org();
        List<UUID> found = jdbc.queryForList(
                "SELECT entry_id FROM payroll_run WHERE organization_id = ? AND id = ? AND deleted_at IS NULL FOR UPDATE",
                UUID.class, orgId, id);
        if (found.isEmpty()) throw new ResourceNotFoundException("Payroll run not found");
        reverse(orgId, found.get(0));
        jdbc.update("UPDATE payroll_run SET deleted_at = now(), entry_id = NULL WHERE id = ?", id);
    }

    /** A run posted by a validated calculated month is changed only by reopening that month (its payslips would differ). */
    private void refuseCalculated(UUID orgId, UUID runId) {
        if (Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM payroll_calc_run WHERE organization_id = ? AND payroll_run_id = ? AND deleted_at IS NULL)
                """, Boolean.class, orgId, runId))) {
            throw new IllegalArgumentException("This payroll run was calculated and validated in Bento: reopen the calculated month to change it");
        }
    }

    /** Whether the organization records its payroll here: bank lines then clear 4432 and 4441. */
    public boolean active(UUID orgId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM payroll_run WHERE organization_id = ? AND deleted_at IS NULL)", Boolean.class, orgId));
    }

    /** Reverses the run's entry on its own date (refused when that period is locked); nothing when already reversed. */
    private void reverse(UUID orgId, UUID entryId) {
        if (entryId == null) return;
        LedgerEntry e = entries.findByOrganizationIdAndId(orgId, entryId).orElse(null);
        if (e == null || e.getReversedById() != null) return;
        posting.reverse(orgId, e, e.getEntryDate(), LedgerPostingService.LockPolicy.REJECT);
    }

    // ── Validation and the entry ──

    record Values(String period, LocalDate date, BigDecimal gross, BigDecimal employeeSocial, BigDecimal incomeTax,
                  BigDecimal other, BigDecimal employerSocial, BigDecimal net, List<PayrollDtos.Allocation> splits, String notes) {}

    private Values validate(UUID orgId, PayrollDtos.RunRequest r) {
        YearMonth ym;
        try {
            ym = YearMonth.parse(r.period() == null ? "" : r.period().trim());
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("The period must be YYYY-MM");
        }
        BigDecimal gross = money(r.grossSalaries());
        if (gross.signum() <= 0) throw new IllegalArgumentException("Gross salaries must be above zero");
        BigDecimal employee = nonNegative(r.employeeSocial(), "employee social contributions");
        BigDecimal ir = nonNegative(r.incomeTax(), "income tax");
        BigDecimal other = nonNegative(r.otherDeductions(), "other deductions");
        BigDecimal employer = nonNegative(r.employerSocial(), "employer social contributions");
        BigDecimal net = gross.subtract(employee).subtract(ir).subtract(other);
        if (net.signum() < 0) throw new IllegalArgumentException("The deductions are more than the gross salaries");
        List<PayrollDtos.Allocation> splits = new ArrayList<>();
        Set<UUID> seen = new HashSet<>();
        BigDecimal total = ZERO;
        for (PayrollDtos.Allocation a : r.costCenterAllocations() == null ? List.<PayrollDtos.Allocation>of() : r.costCenterAllocations()) {
            if (a == null || a.costCenterId() == null) throw new IllegalArgumentException("Each split needs a cost center");
            BigDecimal p = money(a.percent());
            if (p.signum() <= 0 || p.compareTo(HUNDRED) > 0) throw new IllegalArgumentException("A split is between 0 and 100 %");
            if (!seen.add(a.costCenterId())) throw new IllegalArgumentException("A cost center appears twice in the split");
            costCenters.findByOrganizationIdAndId(orgId, a.costCenterId())
                    .orElseThrow(() -> new ResourceNotFoundException("Cost center not found"));
            total = total.add(p);
            splits.add(new PayrollDtos.Allocation(a.costCenterId(), p));
        }
        if (total.compareTo(HUNDRED) > 0) throw new IllegalArgumentException("The split is more than 100 %");
        LocalDate date = r.date() != null ? r.date() : ym.atEndOfMonth();
        String notes = r.notes() == null || r.notes().isBlank() ? null : r.notes().trim();
        return new Values(ym.toString(), date, gross, employee, ir, other, employer, net, splits, notes);
    }

    private List<PostingLine> lines(UUID orgId, Values v) {
        List<PostingLine> out = new ArrayList<>();
        debit(out, posting.accountId(orgId, "6171"), "Salaires bruts " + v.period, v.gross, v.splits);
        debit(out, posting.accountId(orgId, "6174"), "Charges patronales " + v.period, v.employerSocial, v.splits);
        credit(out, posting.accountId(orgId, "4441"), "CNSS " + v.period, v.employeeSocial.add(v.employerSocial));
        credit(out, posting.accountId(orgId, "4452"), "IR sur salaires " + v.period, v.incomeTax);
        UUID payable = posting.accountId(orgId, "4432");
        credit(out, payable, "Autres retenues " + v.period, v.other);
        credit(out, payable, "Salaires nets " + v.period, v.net);
        return out;
    }

    /** Each split gets its percentage, rounded to the cent; what is left goes on a line without cost center. */
    static void debit(List<PostingLine> out, UUID account, String label, BigDecimal amount, List<PayrollDtos.Allocation> splits) {
        if (amount.signum() == 0) return;
        BigDecimal rest = amount;
        for (PayrollDtos.Allocation s : splits) {
            BigDecimal part = amount.multiply(s.percent()).divide(HUNDRED, 2, RoundingMode.HALF_UP);
            if (part.signum() == 0) continue;
            rest = rest.subtract(part);
            out.add(new PostingLine(account, null, s.costCenterId(), label, part, ZERO));
        }
        if (rest.signum() != 0) out.add(new PostingLine(account, null, null, label, rest, ZERO));
    }

    private static void credit(List<PostingLine> out, UUID account, String label, BigDecimal amount) {
        if (amount.signum() != 0) out.add(new PostingLine(account, null, null, label, ZERO, amount));
    }

    private static BigDecimal money(BigDecimal v) {
        return v == null ? ZERO : v.setScale(2, RoundingMode.HALF_UP);
    }

    private static BigDecimal nonNegative(BigDecimal v, String what) {
        BigDecimal m = money(v);
        if (m.signum() < 0) throw new IllegalArgumentException("The " + what + " cannot be negative");
        return m;
    }
}
