-- Payroll engine: Bento calculates the payroll itself. Additive only: payroll_run, payroll_run_allocation
-- and the existing employee columns are unchanged. A validated calculated run posts through payroll_run,
-- so the payroll entry (6171/6174 against 4441/4452/4432) and the bank clearing stay as they are.

-- Rates and thresholds as data, with the dates they apply and their official source. A NULL value is a
-- rate not yet confirmed from an official text (status A_VERIFIER): the engine refuses to calculate with it.
CREATE TABLE payroll_parameter (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    code            VARCHAR(60) NOT NULL,
    value           NUMERIC(19, 6),
    -- RATE (0.0448 = 4.48 %), MAD, HOURS, COUNT
    unit            VARCHAR(10) NOT NULL,
    effective_from  DATE NOT NULL,
    effective_to    DATE,
    source_ref      VARCHAR(300) NOT NULL,
    source_url      VARCHAR(500),
    -- CONFIRMED: read in an official text. A_VERIFIER: not confirmed, value NULL. CONVENTION: a calculation choice.
    status          VARCHAR(12) NOT NULL CHECK (status IN ('CONFIRMED', 'A_VERIFIER', 'CONVENTION')),
    notes           VARCHAR(1000),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_payroll_parameter UNIQUE (code, effective_from),
    CONSTRAINT ck_payroll_parameter_null CHECK ((value IS NULL) = (status = 'A_VERIFIER'))
);

-- Scales: the yearly IR brackets, the seniority bonus brackets, the overtime majorations.
CREATE TABLE payroll_scale (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    -- IR_ANNUAL (bounds in MAD a year), SENIORITY (bounds in completed years), OVERTIME (lower_bound = kind %)
    scale           VARCHAR(20) NOT NULL,
    effective_from  DATE NOT NULL,
    effective_to    DATE,
    position        INT NOT NULL,
    lower_bound     NUMERIC(19, 2),
    upper_bound     NUMERIC(19, 2),
    rate            NUMERIC(9, 6),
    source_ref      VARCHAR(300) NOT NULL,
    source_url      VARCHAR(500),
    status          VARCHAR(12) NOT NULL CHECK (status IN ('CONFIRMED', 'A_VERIFIER', 'CONVENTION')),
    notes           VARCHAR(1000),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_payroll_scale UNIQUE (scale, effective_from, position)
);

-- Employee data the calculation and the payslip need that the employee table lacks.
ALTER TABLE employee ADD COLUMN marital_status VARCHAR(10)
    CHECK (marital_status IN ('SINGLE', 'MARRIED', 'DIVORCED', 'WIDOWED'));
-- When seniority runs from another date than the hire date (staff transferred with their seniority).
ALTER TABLE employee ADD COLUMN seniority_date DATE;

-- Recurring monthly allowances, each taxable or not, subject to CNSS or not.
CREATE TABLE employee_allowance (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id UUID NOT NULL REFERENCES organization(id),
    employee_id     UUID NOT NULL REFERENCES employee(id),
    label           VARCHAR(120) NOT NULL,
    amount          NUMERIC(19, 2) NOT NULL CHECK (amount >= 0),
    taxable         BOOLEAN NOT NULL,
    cnss_subject    BOOLEAN NOT NULL,
    position        INT NOT NULL DEFAULT 0,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted_at      TIMESTAMPTZ
);
CREATE INDEX idx_employee_allowance_employee ON employee_allowance (employee_id) WHERE deleted_at IS NULL;

-- Per organization: type the provider's totals (MANUAL, as before) or calculate in Bento (CALCULATED).
CREATE TABLE payroll_settings (
    organization_id UUID PRIMARY KEY REFERENCES organization(id),
    mode            VARCHAR(12) NOT NULL DEFAULT 'MANUAL' CHECK (mode IN ('MANUAL', 'CALCULATED')),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_by      UUID
);

-- A month calculated in Bento: DRAFT while items are added, VALIDATED once locked and posted.
CREATE TABLE payroll_calc_run (
    id                  UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id     UUID NOT NULL REFERENCES organization(id),
    period              CHAR(7) NOT NULL,
    status              VARCHAR(10) NOT NULL DEFAULT 'DRAFT' CHECK (status IN ('DRAFT', 'VALIDATED')),
    payment_date        DATE NOT NULL,
    -- Every parameter and scale row used, so a validated payslip never changes with the data.
    parameters_snapshot JSONB,
    payroll_run_id      UUID REFERENCES payroll_run(id),
    calculated_at       TIMESTAMPTZ,
    validated_at        TIMESTAMPTZ,
    validated_by        UUID,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_by          UUID,
    updated_by          UUID,
    version             BIGINT NOT NULL DEFAULT 0,
    deleted_at          TIMESTAMPTZ
);
CREATE UNIQUE INDEX uq_payroll_calc_run_period ON payroll_calc_run (organization_id, period) WHERE deleted_at IS NULL;

-- One employee's month, with the employee as they were when calculated (printed on the payslip).
CREATE TABLE payslip (
    id                      UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id         UUID NOT NULL REFERENCES organization(id),
    calc_run_id             UUID NOT NULL REFERENCES payroll_calc_run(id) ON DELETE CASCADE,
    employee_id             UUID NOT NULL REFERENCES employee(id),
    employee_name           VARCHAR(170) NOT NULL,
    cin                     VARCHAR(20),
    cnss_number             VARCHAR(20),
    job_title               VARCHAR(120),
    marital_status          VARCHAR(10),
    dependents              INT NOT NULL,
    hire_date               DATE NOT NULL,
    contract_type           VARCHAR(20),
    cost_center_id          UUID,
    base_salary             NUMERIC(19, 2) NOT NULL,
    days_worked             INT NOT NULL,
    days_in_month           INT NOT NULL,
    seniority_years         INT NOT NULL,
    seniority_rate          NUMERIC(9, 6) NOT NULL,
    gross                   NUMERIC(19, 2) NOT NULL,
    gross_cnss              NUMERIC(19, 2) NOT NULL,
    cnss_employee           NUMERIC(19, 2) NOT NULL,
    amo_employee            NUMERIC(19, 2) NOT NULL,
    pro_expenses            NUMERIC(19, 2) NOT NULL,
    net_taxable             NUMERIC(19, 2) NOT NULL,
    ir_before_family        NUMERIC(19, 2) NOT NULL,
    family_deduction        NUMERIC(19, 2) NOT NULL,
    ir                      NUMERIC(19, 2) NOT NULL,
    non_taxable             NUMERIC(19, 2) NOT NULL,
    advances                NUMERIC(19, 2) NOT NULL,
    net_pay                 NUMERIC(19, 2) NOT NULL,
    cnss_employer           NUMERIC(19, 2) NOT NULL,
    amo_employer            NUMERIC(19, 2) NOT NULL,
    family_allowance        NUMERIC(19, 2) NOT NULL,
    training_tax            NUMERIC(19, 2) NOT NULL,
    employer_total          NUMERIC(19, 2) NOT NULL,
    warnings                VARCHAR(1000)
);
CREATE INDEX idx_payslip_run ON payslip (calc_run_id);

-- Every calculation step of a payslip, in order: the audit trail and the payslip's lines.
CREATE TABLE payslip_line (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    payslip_id      UUID NOT NULL REFERENCES payslip(id) ON DELETE CASCADE,
    position        INT NOT NULL,
    code            VARCHAR(40) NOT NULL,
    label           VARCHAR(200) NOT NULL,
    -- GAIN, DEDUCTION, EMPLOYER, INFO
    section         VARCHAR(10) NOT NULL,
    base            NUMERIC(19, 2),
    rate            NUMERIC(9, 6),
    quantity        NUMERIC(9, 2),
    amount          NUMERIC(19, 2) NOT NULL,
    parameter_code  VARCHAR(60)
);
CREATE INDEX idx_payslip_line_payslip ON payslip_line (payslip_id);

-- The month's one-off inputs per employee; kept when the month is recalculated.
CREATE TABLE payslip_item (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id UUID NOT NULL REFERENCES organization(id),
    calc_run_id     UUID NOT NULL REFERENCES payroll_calc_run(id) ON DELETE CASCADE,
    employee_id     UUID NOT NULL REFERENCES employee(id),
    kind            VARCHAR(24) NOT NULL CHECK (kind IN ('BONUS_TAXABLE', 'BONUS_NON_TAXABLE', 'OVERTIME_25',
                        'OVERTIME_50', 'OVERTIME_100', 'UNPAID_LEAVE_DAYS', 'ADVANCE')),
    label           VARCHAR(120),
    quantity        NUMERIC(9, 2),
    amount          NUMERIC(19, 2),
    position        INT NOT NULL DEFAULT 0
);
CREATE INDEX idx_payslip_item_run ON payslip_item (calc_run_id);
