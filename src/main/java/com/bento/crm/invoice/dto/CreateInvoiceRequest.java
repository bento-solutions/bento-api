package com.bento.crm.invoice.dto;

import com.bento.crm.invoice.model.Invoice;
import jakarta.validation.constraints.NotNull;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class CreateInvoiceRequest {

    @NotNull
    private Invoice.InvoiceType type;

    @NotNull
    private UUID partnerId;

    private UUID dealId;

    /** The project; left out keeps the current one (or takes the deal's), null clears it. */
    private UUID missionId;

    /**
     * A supplier bill's expense account. Left out: the supplier's usual one on a new bill, and the
     * bill's own on an update.
     */
    private UUID expenseAccountId;

    /** Keep {@link #expenseAccountId} for the supplier's next bills. Left out: only if it has none yet. */
    private Boolean rememberExpenseAccount;

    @com.fasterxml.jackson.annotation.JsonIgnore
    private boolean missionIdPresent;

    public void setMissionId(UUID missionId) {
        this.missionId = missionId;
        this.missionIdPresent = true;
    }

    private UUID purchaseOrderId;

    @NotNull
    private Invoice.Status status;

    private String invoiceNumber;

    private LocalDate invoiceDate;

    private LocalDate dueDate;

    private Instant sentAt;

    private Instant paidAt;

    private String customerAccount;

    private String customerName;

    private String deliveryAddress;

    private String vatNumber;

    private BigDecimal subtotal;

    private BigDecimal tax;

    private BigDecimal total;

    private List<Map<String, Object>> lines;

    /** INVOICE (default) or ADVANCE; credit notes are issued with POST /invoices/{id}/credit-note. */
    private Invoice.Kind kind;

    private UUID sourceProposalId;

    /** A final invoice's deductions: {@code [{advanceInvoiceId, base?, vat?}]}; amounts default to what is left. */
    private List<Map<String, Object>> advanceDeductions;

    /** True: deduct every open advance of the same deal or proposal and partner, in full. */
    private Boolean deductAdvances;

    /**
     * A supplier bill that comes back (V53). Null keeps what the bill has: older clients do not
     * send it. A customer invoice cannot be one (recurring invoices are for those).
     */
    private Boolean fixedCharge;

    /** WEEKLY, MONTHLY (default), QUARTERLY or YEARLY. */
    private com.bento.crm.invoice.model.RecurringInvoice.Frequency fixedFrequency;

    /** The last day the fixed charge is due; null: no end. */
    private LocalDate fixedUntil;

    /** What the charge is: RENT, UTILITIES, TELECOM, SOFTWARE, SALARIES, SOCIAL_CHARGES, LOAN, INSURANCE... */
    private String fixedCategory;
}
