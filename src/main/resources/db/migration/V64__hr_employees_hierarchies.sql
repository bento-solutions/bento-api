-- HR plan step 2: the full employee profile, the org chart (4 levels, each unit tied to a cost centre), grades with dated
-- salary brackets, the promotion grid, and each employee's career history. Additive only.

-- ── Org chart ──
-- Level 1 Direction générale, 2 Direction, 3 Département, 4 Cellule. Payroll posts an employee's cost to their unit's
-- cost centre (or the nearest parent unit that has one).
CREATE TABLE hr_org_unit (
    id                  UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id     UUID NOT NULL REFERENCES organization(id),
    parent_id           UUID REFERENCES hr_org_unit(id),
    level               SMALLINT NOT NULL CHECK (level BETWEEN 1 AND 4),
    name                VARCHAR(120) NOT NULL,
    cost_center_id      UUID REFERENCES ledger_cost_center(id),
    manager_employee_id UUID REFERENCES employee(id),
    position            INT NOT NULL DEFAULT 0,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    created_by          UUID,
    updated_by          UUID,
    deleted_at          TIMESTAMPTZ,
    CONSTRAINT ck_org_unit_root CHECK ((level = 1) = (parent_id IS NULL))
);
CREATE INDEX idx_hr_org_unit_org ON hr_org_unit (organization_id) WHERE deleted_at IS NULL;

-- ── Grades and their salary brackets ──
CREATE TABLE hr_grade (
    id                  UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id     UUID NOT NULL REFERENCES organization(id),
    code                VARCHAR(20) NOT NULL,
    name                VARCHAR(120) NOT NULL,
    rank                INT NOT NULL DEFAULT 0,
    active              BOOLEAN NOT NULL DEFAULT TRUE,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    deleted_at          TIMESTAMPTZ
);
CREATE UNIQUE INDEX uq_hr_grade_code ON hr_grade (organization_id, upper(code)) WHERE deleted_at IS NULL;

-- A bracket applies from its date until the next one of the same grade.
CREATE TABLE hr_grade_bracket (
    id                  UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id     UUID NOT NULL REFERENCES organization(id),
    grade_id            UUID NOT NULL REFERENCES hr_grade(id),
    effective_from      DATE NOT NULL,
    min_salary          NUMERIC(19, 2) NOT NULL CHECK (min_salary >= 0),
    mid_salary          NUMERIC(19, 2) NOT NULL,
    max_salary          NUMERIC(19, 2) NOT NULL,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    created_by          UUID,
    CONSTRAINT ck_bracket_order CHECK (min_salary <= mid_salary AND mid_salary <= max_salary)
);
CREATE UNIQUE INDEX uq_hr_grade_bracket ON hr_grade_bracket (grade_id, effective_from);

-- ── Promotion grid: the allowed steps, set in advance ──
CREATE TABLE hr_promotion_rule (
    id                  UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id     UUID NOT NULL REFERENCES organization(id),
    from_grade_id       UUID NOT NULL REFERENCES hr_grade(id),
    to_grade_id         UUID NOT NULL REFERENCES hr_grade(id),
    raise_type          VARCHAR(8) NOT NULL CHECK (raise_type IN ('AMOUNT', 'PERCENT')),
    -- An amount in MAD, or a rate (0.08 for 8 %).
    raise_value         NUMERIC(19, 6) NOT NULL CHECK (raise_value >= 0),
    min_months_in_grade INT NOT NULL DEFAULT 0 CHECK (min_months_in_grade >= 0),
    active              BOOLEAN NOT NULL DEFAULT TRUE,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    deleted_at          TIMESTAMPTZ,
    CONSTRAINT ck_promotion_step CHECK (from_grade_id <> to_grade_id)
);
CREATE UNIQUE INDEX uq_hr_promotion_rule ON hr_promotion_rule (organization_id, from_grade_id, to_grade_id) WHERE deleted_at IS NULL;

-- ── Career history ──
-- HIRE, PROMOTION (from the grid, effective on the 1st of the following month), CHANGE (grade or salary edited on the
-- profile). PLANNED until its date, then APPLIED; a promotion can be CANCELLED until that month's payroll is validated.
CREATE TABLE hr_career_event (
    id                  UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id     UUID NOT NULL REFERENCES organization(id),
    employee_id         UUID NOT NULL REFERENCES employee(id),
    kind                VARCHAR(10) NOT NULL CHECK (kind IN ('HIRE', 'PROMOTION', 'CHANGE')),
    status              VARCHAR(10) NOT NULL CHECK (status IN ('PLANNED', 'APPLIED', 'CANCELLED')),
    rule_id             UUID REFERENCES hr_promotion_rule(id),
    grade_before_id     UUID REFERENCES hr_grade(id),
    grade_after_id      UUID REFERENCES hr_grade(id),
    salary_before       NUMERIC(19, 2),
    salary_after        NUMERIC(19, 2),
    decided_on          DATE NOT NULL,
    effective_date      DATE NOT NULL,
    -- The new salary was raised to the new grade's minimum.
    raised_to_minimum   BOOLEAN NOT NULL DEFAULT FALSE,
    -- Outside the grade's bracket (or the grid's conditions) on purpose: why.
    override_reason     VARCHAR(500),
    note                VARCHAR(500),
    decided_by          UUID,
    applied_at          TIMESTAMPTZ,
    cancelled_at        TIMESTAMPTZ,
    cancelled_by        UUID,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_hr_career_event_employee ON hr_career_event (organization_id, employee_id, effective_date);
CREATE INDEX idx_hr_career_event_planned ON hr_career_event (effective_date) WHERE status = 'PLANNED';

-- ── The full profile ──
ALTER TABLE employee ADD COLUMN address VARCHAR(300);
-- Moroccan RIB: 24 digits.
ALTER TABLE employee ADD COLUMN rib VARCHAR(24) CHECK (rib IS NULL OR rib ~ '^[0-9]{24}$');
ALTER TABLE employee ADD COLUMN bank_name VARCHAR(80);
ALTER TABLE employee ADD COLUMN weekly_hours NUMERIC(5, 2) CHECK (weekly_hours IS NULL OR (weekly_hours > 0 AND weekly_hours <= 80));
ALTER TABLE employee ADD COLUMN insurance_provider VARCHAR(120);
ALTER TABLE employee ADD COLUMN insurance_number VARCHAR(60);
ALTER TABLE employee ADD COLUMN grade_id UUID REFERENCES hr_grade(id);
ALTER TABLE employee ADD COLUMN org_unit_id UUID REFERENCES hr_org_unit(id);
-- ONSITE, REMOTE, HYBRID (remote_days a week).
ALTER TABLE employee ADD COLUMN work_mode VARCHAR(8) CHECK (work_mode IS NULL OR work_mode IN ('ONSITE', 'REMOTE', 'HYBRID'));
ALTER TABLE employee ADD COLUMN remote_days SMALLINT CHECK (remote_days IS NULL OR remote_days BETWEEN 1 AND 6);
-- NONE; FREE (housed, nothing on the payslip); BENEFIT (benefit in kind: its value is added to the taxable gross and
-- taken back from the net); ALLOWANCE (a housing allowance paid with the salary).
ALTER TABLE employee ADD COLUMN housing VARCHAR(10) CHECK (housing IS NULL OR housing IN ('NONE', 'FREE', 'BENEFIT', 'ALLOWANCE'));
ALTER TABLE employee ADD COLUMN housing_amount NUMERIC(19, 2) CHECK (housing_amount IS NULL OR housing_amount >= 0);
CREATE INDEX idx_employee_org_unit ON employee (org_unit_id) WHERE deleted_at IS NULL;
CREATE INDEX idx_employee_grade ON employee (grade_id) WHERE deleted_at IS NULL;
