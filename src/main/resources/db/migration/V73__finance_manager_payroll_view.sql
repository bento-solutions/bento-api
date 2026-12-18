-- Access rules for payroll and finance (approved by the user before the pull request):
--   * HR and payroll read the ledger, never write it: this is in the access roles' code (AccessCatalog), nothing to store.
--   * The Finance manager job role sees the payroll read-only: its default access roles change from PAYROLL (which can
--     calculate and validate) to PAYROLL_VIEW (read only).
-- Built-in job roles are copied into each organization on first use, so organizations that already hold the old copy
-- are updated here, only where an admin has not changed it. A job role an admin changed, and access roles added to one
-- user, are left as they are.

UPDATE access_job_role
SET access_roles = 'SELF_SERVICE,COLLABORATION,REPORTS,ACCOUNTS_RECEIVABLE,ACCOUNTS_PAYABLE,PURCHASING,BANK,GENERAL_LEDGER,LEDGER_CLOSING,PAYROLL_VIEW',
    updated_at = CURRENT_TIMESTAMP
WHERE code = 'FINANCE_MANAGER'
  AND built_in = TRUE
  AND access_roles = 'SELF_SERVICE,COLLABORATION,REPORTS,ACCOUNTS_RECEIVABLE,ACCOUNTS_PAYABLE,PURCHASING,BANK,GENERAL_LEDGER,LEDGER_CLOSING,PAYROLL';
