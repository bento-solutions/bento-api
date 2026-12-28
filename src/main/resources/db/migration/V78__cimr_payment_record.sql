-- The payment of a month's CIMR contributions (date, amount, reference), kept beside the CNSS and IR ones.
-- Additive only: the kinds allowed so far stay allowed and no row changes; status is TO_PREPARE (not paid) or PAID.
ALTER TABLE payroll_declaration DROP CONSTRAINT payroll_declaration_kind_check;
ALTER TABLE payroll_declaration ADD CONSTRAINT payroll_declaration_kind_check
    CHECK (kind IN ('CNSS_BDS', 'IR_MONTHLY', 'DTS_ANNUAL', 'CIMR'));
