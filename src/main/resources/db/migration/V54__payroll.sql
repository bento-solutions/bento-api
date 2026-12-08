-- Payroll, step 1: the employee list, and the month's payroll totals posted as one OD entry
-- (6171 and 6174 debited, 4441, 4452 and 4432 credited). No payroll calculation yet.

CREATE TABLE employee (
    id                  UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id     UUID NOT NULL REFERENCES organization(id),
    first_name          VARCHAR(80) NOT NULL,
    last_name           VARCHAR(80) NOT NULL,
    cin                 VARCHAR(20),
    cnss_number         VARCHAR(20),
    job_title           VARCHAR(120),
    department          VARCHAR(80),
    -- CDI, CDD, ANAPEC, INTERN, OTHER
    contract_type       VARCHAR(20) NOT NULL DEFAULT 'CDI',
    hire_date           DATE NOT NULL,
    exit_date           DATE,
    monthly_gross       NUMERIC(19, 2) NOT NULL DEFAULT 0,
    cost_center_id      UUID REFERENCES ledger_cost_center(id),
    email               VARCHAR(255),
    phone               VARCHAR(40),
    notes               VARCHAR(2000),
    created_at          TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_by          UUID,
    updated_by          UUID,
    version             BIGINT NOT NULL DEFAULT 0,
    deleted_at          TIMESTAMPTZ
);
CREATE INDEX idx_employee_org ON employee (organization_id) WHERE deleted_at IS NULL;
CREATE UNIQUE INDEX uq_employee_cin ON employee (organization_id, upper(cin)) WHERE deleted_at IS NULL AND cin IS NOT NULL;

CREATE TABLE payroll_run (
    id                  UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id     UUID NOT NULL REFERENCES organization(id),
    -- YYYY-MM
    period              CHAR(7) NOT NULL,
    run_date            DATE NOT NULL,
    gross_salaries      NUMERIC(19, 2) NOT NULL,
    employee_social     NUMERIC(19, 2) NOT NULL DEFAULT 0,
    income_tax          NUMERIC(19, 2) NOT NULL DEFAULT 0,
    other_deductions    NUMERIC(19, 2) NOT NULL DEFAULT 0,
    net_pay             NUMERIC(19, 2) NOT NULL,
    employer_social     NUMERIC(19, 2) NOT NULL DEFAULT 0,
    notes               VARCHAR(2000),
    entry_id            UUID,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_by          UUID,
    updated_by          UUID,
    version             BIGINT NOT NULL DEFAULT 0,
    deleted_at          TIMESTAMPTZ
);
CREATE UNIQUE INDEX uq_payroll_run_period ON payroll_run (organization_id, period) WHERE deleted_at IS NULL;

-- How a run's 6171 and 6174 split across cost centers; the rest has none.
CREATE TABLE payroll_run_allocation (
    id                  UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id     UUID NOT NULL REFERENCES organization(id),
    run_id              UUID NOT NULL REFERENCES payroll_run(id) ON DELETE CASCADE,
    cost_center_id      UUID NOT NULL REFERENCES ledger_cost_center(id),
    percent             NUMERIC(5, 2) NOT NULL,
    position            INT NOT NULL DEFAULT 0
);
CREATE INDEX idx_payroll_run_allocation_run ON payroll_run_allocation (run_id);
