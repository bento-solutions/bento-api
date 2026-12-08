package com.bento.crm.cashplan;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** GET /bank/cash-plan: the cash expected week by week, and whether it covers what goes out. */
public final class CashPlanDtos {

    private CashPlanDtos() {}

    /** Where a flow comes from. */
    public static final String RECEIVABLE = "RECEIVABLE", PAYABLE = "PAYABLE", RECURRING_INVOICE = "RECURRING_INVOICE",
            PIPELINE = "PIPELINE", FIXED_CHARGE = "FIXED_CHARGE", RECURRING_COST = "RECURRING_COST",
            PURCHASE_ORDER = "PURCHASE_ORDER", VAT = "VAT", TAX = "TAX", PAYROLL = "PAYROLL";

    /** Categories of a PAYROLL flow: net pay, CNSS (employee and employer shares), IR withheld on salaries. */
    public static final String PAYROLL_NET = "NET_PAY", PAYROLL_CNSS = "CNSS", PAYROLL_IR = "IR_SALARIES";

    /** Coverage of a week: below -band, within ±band, above band. */
    public static final String RED = "RED", BLUE = "BLUE", GREEN = "GREEN";

    /**
     * @param pipelineIncluded whether open deals count (the "pipeline" query parameter)
     * @param band             the ±amount around zero that counts as "barely covered"
     */
    public record Plan(LocalDate today, LocalDate end, boolean pipelineIncluded, BigDecimal band, Cash cash,
                       Totals totals, Coverage coverage, List<Week> weeks, List<Item> items, List<Gap> gaps,
                       Assumptions assumptions) {}

    /** Cash today: the active bank accounts and the cash register (null when the ledger has none). */
    public record Cash(BigDecimal bank, BigDecimal cashRegister, BigDecimal total) {}

    /**
     * Over the plan. receivables and payables are the open invoices and bills; netWorkingCapital is
     * cash + receivables - payables. pipeline is the open deals' expected cash, counted or not.
     * payroll is the net pay, CNSS and IR of the employees (positive).
     */
    public record Totals(BigDecimal receivables, BigDecimal payables, BigDecimal netWorkingCapital, BigDecimal pipeline,
                         BigDecimal recurringInvoices, BigDecimal fixedCharges, BigDecimal purchaseOrders, BigDecimal vat,
                         BigDecimal otherTaxes, BigDecimal inflow, BigDecimal outflow, BigDecimal endBalance,
                         BigDecimal payroll) {}

    /** The worst status of the plan, its lowest balance and how many weeks fall in each status. */
    public record Coverage(String status, BigDecimal lowestBalance, LocalDate lowestWeek, LocalDate firstRedWeek,
                           int redWeeks, int blueWeeks, int greenWeeks) {}

    /** A week from Monday: in and out per source (positive amounts), and the balance at its end. */
    public record Week(LocalDate weekStart, Map<String, BigDecimal> inflow, Map<String, BigDecimal> outflow,
                       BigDecimal totalIn, BigDecimal totalOut, BigDecimal balance, String status) {}

    /**
     * One expected flow: amount positive in, negative out; vat is the VAT it holds (positive collected,
     * negative recoverable). category is the expense or bank category, or the tax kind. basisDate is
     * the day the flow is counted from: a deal's finish (its invoicing day), a fixed charge's or a
     * recurring invoice's occurrence, a purchase order's delivery, a tax period's end; null for open
     * invoices and bills. estimated is false only for open invoices and bills.
     */
    public record Item(LocalDate date, LocalDate basisDate, String source, String label, String category, BigDecimal amount,
                       BigDecimal vat, String refType, UUID refId, boolean estimated) {}

    /**
     * Something the plan could not count or had to guess:
     * DEALS_WITHOUT_DATE, OVERDUE_RECEIVABLES, FIXED_CHARGES_FROM_BANK, NO_TAX_PROFILE,
     * TAX_AMOUNT_UNKNOWN, VAT_FROM_LEDGER_FAILED, PAYROLL_WITHOUT_RUN (employees but no payroll run yet:
     * their gross pay counts as paid at month end, CNSS and IR still come from the tax calendar).
     */
    public record Gap(String code, int count, BigDecimal amount, List<GapItem> items) {}

    public record GapItem(UUID id, String label, BigDecimal amount, LocalDate date) {}

    /** The defaults the estimates use. Deal amounts are read as before VAT. */
    public record Assumptions(BigDecimal defaultVatRate, int customerTermsDays, int supplierTermsDays,
                              boolean dealAmountsBeforeVat) {}
}
