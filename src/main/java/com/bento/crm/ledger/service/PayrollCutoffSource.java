package com.bento.crm.ledger.service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * What the payroll owes on a cut-off date without having paid it yet (paid leave earned, a year-end bonus accrued),
 * for the cut-off assistant. The payroll module provides it; the ledger does not depend on the payroll.
 */
public interface PayrollCutoffSource {

    /**
     * type: PAY (credited to 4437, charges du personnel à payer) or SOC (credited to 4447, charges sociales à payer);
     * debitAccount: the expense account code (6171 / 6174 or the organization's payroll accounts).
     */
    record Accrual(String type, String key, String debitAccount, String label, BigDecimal amount) {}

    List<Accrual> accruals(UUID orgId, LocalDate date);
}
