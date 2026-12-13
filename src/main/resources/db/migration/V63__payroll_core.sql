-- Payroll core (HR plan, step 1). Additive only.
--   - pay elements in three groups (added to net, part of gross, deducted from net), with custom elements;
--   - the month's variables (amounts, quantities, product commissions), imported or typed;
--   - per-organization overrides of Bento's legal parameters, each row keeping who, when, old and new value;
--   - CIMR and the employee's IR deductions;
--   - the breakdown per employee x element x cost center, and the account of each element.

-- 1. Overrides of the legal parameters, per organization. Append-only: each row is also the audit.
--    value NULL: back to Bento's legal default from effective_from.
CREATE TABLE payroll_parameter_override (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id UUID NOT NULL REFERENCES organization(id),
    code            VARCHAR(60) NOT NULL,
    value           NUMERIC(19, 6),
    effective_from  DATE NOT NULL,
    old_value       NUMERIC(19, 6),
    reason          VARCHAR(500),
    created_by      UUID,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_payroll_parameter_override ON payroll_parameter_override (organization_id, code, effective_from);

-- A whole scale (IR, seniority, overtime) replaced from a date. rows NULL: back to Bento's default.
CREATE TABLE payroll_scale_override (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id UUID NOT NULL REFERENCES organization(id),
    scale           VARCHAR(20) NOT NULL,
    effective_from  DATE NOT NULL,
    rows            JSONB,
    old_rows        JSONB,
    reason          VARCHAR(500),
    created_by      UUID,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_payroll_scale_override ON payroll_scale_override (organization_id, scale, effective_from);

-- 2. New legal parameters. The allowance caps are set by administrative notes not checked yet: NULL [À VÉRIFIER].
INSERT INTO payroll_parameter (code, value, unit, effective_from, source_ref, source_url, status, notes) VALUES
('TRANSPORT_EXEMPT_CAP_MONTH', NULL, 'MAD', DATE '2026-01-01',
 '[À VÉRIFIER] Plafond d''exonération de l''indemnité de transport (CGI art. 57-1°, plafond fixé par note de service)', NULL, 'A_VERIFIER',
 'Plan RH : un plafond unique de 750 DH par mois (choix de l''organisation). Source officielle à vérifier.'),
('MEAL_EXEMPT_CAP_MONTH', NULL, 'MAD', DATE '2026-01-01',
 '[À VÉRIFIER] Plafond d''exonération de la prime de panier (CGI art. 57-1°)', NULL, 'A_VERIFIER',
 'Source officielle à vérifier.'),
('TRAVEL_EXEMPT_CAP_MONTH', NULL, 'MAD', DATE '2026-01-01',
 '[À VÉRIFIER] Plafond d''exonération de l''indemnité de déplacement (CGI art. 57-1°)', NULL, 'A_VERIFIER',
 'Source officielle à vérifier.'),
('IR_HOME_LOAN_CAP_RATE', 0.10, 'RATE', DATE '2026-01-01',
 'CGI 2026, art. 28-II : intérêts des prêts pour l''habitation principale déductibles dans la limite de 10 % du revenu global imposable',
 'https://www.tax.gov.ma/wps/wcm/connect/08712531-1e81-4e28-a38b-2bd9edf8e09e/CGI+2026+FR.pdf?MOD=AJPERES', 'CONFIRMED',
 'Pour un salarié, appliqué au salaire net imposable du mois.'),
('IR_PENSION_CAP_RATE', 0.50, 'RATE', DATE '2026-01-01',
 'CGI 2026, art. 28-III-A : cotisations de retraite volontaire déductibles dans la limite de 50 % du salaire net imposable (revenus salariaux seuls)',
 'https://www.tax.gov.ma/wps/wcm/connect/08712531-1e81-4e28-a38b-2bd9edf8e09e/CGI+2026+FR.pdf?MOD=AJPERES', 'CONFIRMED', NULL);

-- 3. CIMR (rates set by the employer's contract with the CIMR) and the employee's IR deductions (monthly amounts).
ALTER TABLE employee ADD COLUMN cimr_number VARCHAR(30);
ALTER TABLE employee ADD COLUMN cimr_employee_rate NUMERIC(7, 6) CHECK (cimr_employee_rate IS NULL OR (cimr_employee_rate >= 0 AND cimr_employee_rate < 1));
ALTER TABLE employee ADD COLUMN cimr_employer_rate NUMERIC(7, 6) CHECK (cimr_employer_rate IS NULL OR (cimr_employer_rate >= 0 AND cimr_employer_rate < 1));
ALTER TABLE employee ADD COLUMN ir_home_loan_interest NUMERIC(19, 2) CHECK (ir_home_loan_interest IS NULL OR ir_home_loan_interest >= 0);
ALTER TABLE employee ADD COLUMN ir_voluntary_pension NUMERIC(19, 2) CHECK (ir_voluntary_pension IS NULL OR ir_voluntary_pension >= 0);

-- 4. Pay elements. System elements (transport, meal, travel, advances...) are created per organization by Bento;
--    custom ones by HR. Used in a validated month: deactivated, never deleted.
CREATE TABLE payroll_element (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id UUID NOT NULL REFERENCES organization(id),
    code            VARCHAR(40) NOT NULL,
    label           VARCHAR(120) NOT NULL,
    grp             VARCHAR(16) NOT NULL CHECK (grp IN ('ADD_TO_NET', 'GROSS', 'DEDUCT_FROM_NET')),
    input_mode      VARCHAR(16) NOT NULL CHECK (input_mode IN ('AMOUNT', 'PERCENT_OF_BASE', 'QTY_X_RATE')),
    default_value   NUMERIC(19, 6),
    cnss_subject    BOOLEAN NOT NULL DEFAULT FALSE,
    ir_subject      BOOLEAN NOT NULL DEFAULT FALSE,
    exempt_cap      NUMERIC(19, 2) CHECK (exempt_cap IS NULL OR exempt_cap >= 0),
    cap_parameter   VARCHAR(60),
    recurring       BOOLEAN NOT NULL DEFAULT FALSE,
    account_code    VARCHAR(20),
    system          BOOLEAN NOT NULL DEFAULT FALSE,
    active          BOOLEAN NOT NULL DEFAULT TRUE,
    position        INT NOT NULL DEFAULT 0,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    deleted_at      TIMESTAMPTZ
);
CREATE UNIQUE INDEX uq_payroll_element_code ON payroll_element (organization_id, code) WHERE deleted_at IS NULL;

-- Who receives an element every month, and how much. GRADE targets come with grades (HR plan step 2).
CREATE TABLE payroll_element_assignment (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id UUID NOT NULL REFERENCES organization(id),
    element_id      UUID NOT NULL REFERENCES payroll_element(id),
    target_type     VARCHAR(12) NOT NULL CHECK (target_type IN ('EMPLOYEE', 'DEPARTMENT')),
    employee_id     UUID REFERENCES employee(id),
    department      VARCHAR(80),
    value           NUMERIC(19, 6),
    quantity        NUMERIC(12, 3),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    deleted_at      TIMESTAMPTZ,
    CONSTRAINT ck_assignment_target CHECK ((target_type = 'EMPLOYEE' AND employee_id IS NOT NULL)
                                        OR (target_type = 'DEPARTMENT' AND department IS NOT NULL))
);
CREATE INDEX idx_payroll_element_assignment ON payroll_element_assignment (organization_id, element_id);

-- Commission rate of each product, set once in Settings. daily_threshold: the rate applies only to the sales above
-- that number per day.
CREATE TABLE payroll_commission_rate (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id UUID NOT NULL REFERENCES organization(id),
    product_id      UUID NOT NULL REFERENCES product(id),
    rate            NUMERIC(7, 6) NOT NULL CHECK (rate >= 0 AND rate <= 1),
    daily_threshold NUMERIC(12, 3) CHECK (daily_threshold IS NULL OR daily_threshold >= 0),
    active          BOOLEAN NOT NULL DEFAULT TRUE,
    updated_by      UUID,
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_payroll_commission_rate UNIQUE (organization_id, product_id)
);

-- 5. The month's variables: an element (amount, rate or quantity x rate) or a product commission.
CREATE TABLE payroll_variable (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id UUID NOT NULL REFERENCES organization(id),
    calc_run_id     UUID NOT NULL REFERENCES payroll_calc_run(id) ON DELETE CASCADE,
    employee_id     UUID NOT NULL REFERENCES employee(id),
    element_id      UUID REFERENCES payroll_element(id),
    product_id      UUID REFERENCES product(id),
    label           VARCHAR(120),
    quantity        NUMERIC(12, 3),
    rate            NUMERIC(19, 6),
    amount          NUMERIC(19, 2),
    days            NUMERIC(6, 2),
    unit_price      NUMERIC(19, 2),
    source          VARCHAR(10) NOT NULL DEFAULT 'MANUAL' CHECK (source IN ('MANUAL', 'IMPORT')),
    position        INT NOT NULL DEFAULT 0,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT ck_payroll_variable_target CHECK ((element_id IS NULL) <> (product_id IS NULL))
);
CREATE INDEX idx_payroll_variable_run ON payroll_variable (calc_run_id);

-- 6. The account of each element; the defaults are in the code, this table holds the organization's changes.
CREATE TABLE payroll_account_mapping (
    organization_id UUID NOT NULL REFERENCES organization(id),
    element_code    VARCHAR(40) NOT NULL,
    debit_account   VARCHAR(20),
    credit_account  VARCHAR(20),
    updated_by      UUID,
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (organization_id, element_code)
);

-- 7. The breakdown: one row per employee x element (x the employee's cost center), with both shares.
ALTER TABLE payslip ADD COLUMN cimr_employee NUMERIC(19, 2) NOT NULL DEFAULT 0;
ALTER TABLE payslip ADD COLUMN cimr_employer NUMERIC(19, 2) NOT NULL DEFAULT 0;
ALTER TABLE payslip ADD COLUMN ir_deductions NUMERIC(19, 2) NOT NULL DEFAULT 0;
ALTER TABLE payslip ADD COLUMN department VARCHAR(80);
ALTER TABLE payslip ADD COLUMN cimr_number VARCHAR(30);
ALTER TABLE payslip_line ADD COLUMN grp VARCHAR(16);

CREATE TABLE payslip_breakdown (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id UUID NOT NULL REFERENCES organization(id),
    calc_run_id     UUID NOT NULL REFERENCES payroll_calc_run(id) ON DELETE CASCADE,
    payslip_id      UUID NOT NULL REFERENCES payslip(id) ON DELETE CASCADE,
    employee_id     UUID NOT NULL REFERENCES employee(id),
    cost_center_id  UUID,
    position        INT NOT NULL,
    element_code    VARCHAR(40) NOT NULL,
    label           VARCHAR(160) NOT NULL,
    grp             VARCHAR(16) NOT NULL CHECK (grp IN ('ADD_TO_NET', 'GROSS', 'CONTRIBUTION', 'DEDUCT_FROM_NET')),
    base            NUMERIC(19, 2),
    quantity        NUMERIC(12, 3),
    employee_rate   NUMERIC(12, 6),
    employee_amount NUMERIC(19, 2) NOT NULL DEFAULT 0,
    employer_rate   NUMERIC(12, 6),
    employer_amount NUMERIC(19, 2) NOT NULL DEFAULT 0,
    debit_account   VARCHAR(20),
    credit_account  VARCHAR(20),
    employer_credit_account VARCHAR(20)
);
CREATE INDEX idx_payslip_breakdown_run ON payslip_breakdown (calc_run_id);

-- 8. Saved simulations.
CREATE TABLE payroll_simulation (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id UUID NOT NULL REFERENCES organization(id),
    name            VARCHAR(120) NOT NULL,
    direction       VARCHAR(16) NOT NULL CHECK (direction IN ('GROSS_TO_NET', 'NET_TO_GROSS')),
    input           JSONB NOT NULL,
    result          JSONB NOT NULL,
    created_by      UUID,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    deleted_at      TIMESTAMPTZ
);
CREATE INDEX idx_payroll_simulation ON payroll_simulation (organization_id, created_at);
