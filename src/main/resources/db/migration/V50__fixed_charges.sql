-- Fixed charges: an expense or a supplier bill that comes back (rent, electricity, internet,
-- salaries...). The cash plan repeats the latest one of each series at its frequency until
-- fixed_until, instead of guessing the charge from bank lines.
--
-- fixed_frequency holds a RecurringInvoice.Frequency (WEEKLY, MONTHLY, QUARTERLY, YEARLY).
-- fixed_category (bills only; an expense has its own category) names what the charge is, so the
-- cash plan does not count it a second time from the bank lines of that category.

ALTER TABLE expense ADD COLUMN fixed_charge BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE expense ADD COLUMN fixed_frequency VARCHAR(20);
ALTER TABLE expense ADD COLUMN fixed_until DATE;
CREATE INDEX idx_expense_fixed_charge ON expense (organization_id) WHERE fixed_charge;

ALTER TABLE invoice ADD COLUMN fixed_charge BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE invoice ADD COLUMN fixed_frequency VARCHAR(20);
ALTER TABLE invoice ADD COLUMN fixed_until DATE;
ALTER TABLE invoice ADD COLUMN fixed_category VARCHAR(60);
CREATE INDEX idx_invoice_fixed_charge ON invoice (organization_id) WHERE fixed_charge;
