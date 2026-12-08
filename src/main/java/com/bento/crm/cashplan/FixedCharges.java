package com.bento.crm.cashplan;

import com.bento.crm.invoice.model.RecurringInvoice;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.LocalDate;
import java.util.Locale;

/**
 * Fixed charges (V53): an expense or a supplier bill marked as coming back (rent, electricity,
 * internet, salaries...). The cash plan repeats the latest one of each series at its frequency.
 */
public final class FixedCharges {

    private FixedCharges() {}

    /**
     * Marks a record as a fixed charge or not. fixedFrequency defaults to MONTHLY; fixedUntil is the
     * last day it is due (null: no end); fixedCategory names what it is (RENT, UTILITIES...) and is
     * read on supplier bills only, an expense having its own category.
     */
    public record Request(@NotNull Boolean fixedCharge, RecurringInvoice.Frequency fixedFrequency,
                          LocalDate fixedUntil, @Size(max = 60) String fixedCategory) {}

    /** The values to store: cleared when the record is not a fixed charge. */
    public record Values(boolean fixedCharge, RecurringInvoice.Frequency frequency, LocalDate until, String category) {}

    /**
     * Checks a request against the record's date. {@code since} is the expense or bill date; the end
     * cannot be before it.
     */
    public static Values of(boolean fixed, RecurringInvoice.Frequency frequency, LocalDate until, String category,
                            LocalDate since) {
        if (!fixed) return new Values(false, null, null, null);
        if (until != null && since != null && until.isBefore(since)) {
            throw new IllegalArgumentException("A fixed charge cannot end before its date");
        }
        String c = category == null || category.isBlank() ? null : category.trim().toUpperCase(Locale.ROOT);
        return new Values(true, frequency == null ? RecurringInvoice.Frequency.MONTHLY : frequency, until, c);
    }
}
