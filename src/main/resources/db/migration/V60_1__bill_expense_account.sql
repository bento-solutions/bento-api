-- The expense account (class 6) of a supplier bill, and the one a supplier's bills usually go to.
-- Null on a bill: it posts on the purchase account of its posting groups, as every bill did before.
-- Version 60.1, not 61: the payroll branch already holds 61 and up, and this may ship before it.
ALTER TABLE invoice ADD COLUMN expense_account_id UUID;
ALTER TABLE invoice ADD CONSTRAINT fk_invoice_expense_account
    FOREIGN KEY (organization_id, expense_account_id) REFERENCES ledger_account (organization_id, id);

ALTER TABLE partner ADD COLUMN expense_account_id UUID;
ALTER TABLE partner ADD CONSTRAINT fk_partner_expense_account
    FOREIGN KEY (organization_id, expense_account_id) REFERENCES ledger_account (organization_id, id);
