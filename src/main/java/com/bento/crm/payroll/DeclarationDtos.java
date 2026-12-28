package com.bento.crm.payroll;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/** HR plan step 5: the payroll declarations (CNSS BDS, monthly IR, annual DTS ex 9421). */
public final class DeclarationDtos {

    private DeclarationDtos() {}

    /**
     * The employer as the declarations print it, read from Settings → Invoice template (one source for the company's
     * identifiers) and the organization; communeCode from the payroll settings. missing: the fields still to fill in.
     */
    public record Employer(String name, String address, String activity, String fiscalId, String ice, String rc, String patente,
                           String cnss, boolean cnssValid, String phone, String email, String communeCode, String communeName,
                           List<String> missing) {}

    /**
     * A declaration's state. status TO_PREPARE, FILED or PAID; payrollValidated false while the month's payroll is not
     * validated (nothing to declare yet). amount: what is due (CNSS contributions, IR withheld). overdue: past the due
     * date and not paid (or, for the DTS, not filed). CIMR: only its payment is recorded, and Bento knows no due date (null).
     */
    public record State(String kind, String period, String status, LocalDate dueDate, boolean overdue, boolean payrollValidated,
                        BigDecimal amount, LocalDate filedOn, LocalDate paidOn, String paymentMethod, String paymentReference,
                        String receiptNumber, BigDecimal principal, BigDecimal penalty, BigDecimal surcharge, String note,
                        Instant fileGeneratedAt) {}

    public record Month(String period, State cnss, State ir, State cimr) {}

    public record Overview(int year, Employer employer, List<Month> months, State dts) {}

    // ── CNSS ──

    public record Preetabli(String fileName, String affiliate, String transferId, int insured, Instant importedAt,
                            boolean affiliateMatches) {}

    /**
     * A BDS line. entrant: not on the préétabli (record B04). problem: what stops the file (null when none): NEEDS_SITUATION,
     * DAYS, SITUATION_WITH_SALARY, INSURED_NUMBER, MISSING_ID.
     */
    public record CnssLine(String id, String employeeId, boolean entrant, String insuredNumber, boolean insuredValid, String cin,
                           String name, int children, BigDecimal afToPay, BigDecimal afToDeduct, BigDecimal afNet, int days,
                           BigDecimal salaryReal, BigDecimal salaryCapped, String situation, boolean onPayroll, String problem) {}

    public record CnssTotals(int insured, int entrants, int days, BigDecimal salaryReal, BigDecimal salaryCapped, BigDecimal afNet,
                             BigDecimal contributions) {}

    /**
     * The month's BDS. prepared false: lines shown from the payroll, not saved yet. fileReady: a file can be produced (a
     * préétabli is imported and no line has a problem). editable: lines may still change (not filed).
     */
    public record Cnss(State state, Preetabli preetabli, boolean prepared, boolean editable, boolean fileReady, String fileName,
                       BigDecimal ceiling, List<CnssLine> lines, CnssTotals totals, List<String> warnings) {}

    public record LineUpdate(@Min(0) @Max(26) int days, String situation) {}

    // ── IR ──

    public record IrRow(String employeeId, String name, BigDecimal paid, BigDecimal grossTaxable, BigDecimal netTaxable, BigDecimal ir) {}

    public record Ir(State state, Employer employer, int employees, BigDecimal paid, BigDecimal grossTaxable, BigDecimal netTaxable,
                     BigDecimal ir, List<IrRow> rows) {}

    // ── CIMR ──

    public record CimrRow(String employeeId, String name, String cimrNumber, BigDecimal base, BigDecimal employeeRate, BigDecimal employee,
                          BigDecimal employerRate, BigDecimal employer, BigDecimal total) {}

    /** The month's CIMR contributions, of the affiliated employees only, and their payment. */
    public record Cimr(State state, BigDecimal employee, BigDecimal employer, BigDecimal total, List<CimrRow> rows) {}

    // ── DTS ──

    public record DtsRow(String employeeId, String name, String list, String cin, String cnss, int months, int days, BigDecimal gross,
                         BigDecimal exempt, BigDecimal grossTaxable, BigDecimal deductions, BigDecimal netTaxable, BigDecimal ir,
                         String maritalCode, String rateCode, List<String> problems) {}

    /** An exempt payslip line code met in the year and the DGI nature it is declared as (null: not chosen yet). */
    public record ExemptNature(String lineCode, String label, BigDecimal amount, String natureCode) {}

    public record DtsPayment(int month, BigDecimal amount, LocalDate paidOn, String method, String receiptNumber) {}

    /** fileReady: the employer's fiscal ID, name and commune are known and some payroll month of the year is validated. */
    public record Dts(State state, Employer employer, int headcount, List<DtsRow> rows, List<ExemptNature> exempts,
                      List<DtsPayment> payments, List<String> monthsNotValidated, boolean fileReady, String fileName,
                      List<String> warnings) {}

    public record NatureRequest(@NotBlank String natureCode) {}

    public record CommuneRequest(String communeCode) {}

    public record Commune(String code, String name) {}

    /**
     * Moves a declaration on: FILED (filedOn), PAID (paidOn and the payment), or back to TO_PREPARE (undoes the last step).
     */
    public record StatusRequest(@NotBlank String status, LocalDate filedOn, LocalDate paidOn, String paymentMethod,
                                String paymentReference, String receiptNumber, BigDecimal principal, BigDecimal penalty,
                                BigDecimal surcharge, String note) {}
}
