-- Payroll audit (step 8): what counts in the seniority and overtime bases, leave paid to leavers, loans, accruals.
-- Additive only: new columns with defaults, new parameters. V61-V71 are untouched.

-- 1. Code du travail, art. 353 (seniority) and art. 202 (overtime): each element and allowance says whether it counts.
--    variable_pay: commission or piece-rate pay (art. 354: seniority on the average of the previous three months).
--    loan_repayment: repays a loan from the employer (art. 386: at most a tenth of the salary due).
ALTER TABLE payroll_element ADD COLUMN in_seniority_base BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE payroll_element ADD COLUMN in_overtime_base BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE payroll_element ADD COLUMN variable_pay BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE payroll_element ADD COLUMN loan_repayment BOOLEAN NOT NULL DEFAULT FALSE;

-- Defaults: salary and its accessories count; expense refunds (202-3, 353-5), the cash-handling allowance (a
-- responsibility, 353-5) and deductions do not.
UPDATE payroll_element SET in_seniority_base = TRUE, in_overtime_base = TRUE
WHERE grp = 'GROSS' AND ir_subject AND code NOT IN ('CAISSE');
UPDATE payroll_element SET in_overtime_base = TRUE WHERE code = 'CAISSE';
UPDATE payroll_element SET variable_pay = TRUE WHERE code = 'COMMISSION';

ALTER TABLE employee_allowance ADD COLUMN in_seniority_base BOOLEAN;
ALTER TABLE employee_allowance ADD COLUMN in_overtime_base BOOLEAN;
UPDATE employee_allowance SET in_seniority_base = taxable, in_overtime_base = taxable;

-- The month's seniority base on each payslip: the average of the previous three (art. 354) is read from it.
ALTER TABLE payslip ADD COLUMN seniority_base NUMERIC(19, 2);
-- Days of the leave paid to a leaver (art. 251-252), and whether HR entered them or Bento proposed them.
ALTER TABLE payslip ADD COLUMN leave_payout_days NUMERIC(8, 2);

INSERT INTO payroll_parameter (code, value, unit, effective_from, source_ref, status, notes) VALUES
('LEAVE_PAY_DAYS_PER_MONTH', 26, 'DAYS', DATE '2004-06-08',
 'Code du travail, art. 238 : un mois de travail correspond à vingt-six jours de travail effectif',
 'CONVENTION',
 'Indemnité de congé par jour = salaire et accessoires du mois (art. 249-250) ÷ 26. Convention de calcul à faire valider par le comptable.'),
('LOAN_REPAYMENT_MAX_RATE', 0.10, 'RATE', DATE '2004-06-08',
 'Code du travail, art. 386 : retenues successives ne dépassant pas le dixième du montant du salaire échu ; les acomptes sur salaire ne sont pas des prêts',
 'CONFIRMED',
 'Salaire échu pris comme le net dû avant les retenues sur le net (convention à faire valider).'),
('YEAR_END_BONUS_MONTHS', 0, 'MONTHS', DATE '2004-06-08',
 'Aucun texte n''impose de 13e mois : il vient du contrat, de la convention collective ou de l''usage',
 'CONVENTION',
 'Mois de salaire de base versés chaque année (13e mois = 1). L''organisation le fixe dans Paie → Paramètres ; il sert aux charges à payer de la clôture.');

-- The days of leave paid to a leaver that HR set for a month (art. 251-252); 0 = nothing owed. Without a row, Bento
-- proposes the balance. Its own table: payslip_item's list of kinds stays as V61 made it.
CREATE TABLE payroll_leave_payout (
    organization_id UUID NOT NULL REFERENCES organization(id),
    calc_run_id     UUID NOT NULL REFERENCES payroll_calc_run(id) ON DELETE CASCADE,
    employee_id     UUID NOT NULL REFERENCES employee(id),
    days            NUMERIC(8, 2) NOT NULL CHECK (days >= 0),
    note            VARCHAR(120),
    PRIMARY KEY (calc_run_id, employee_id)
);
