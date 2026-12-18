-- HR plan step 6: recruitment. Openings (the post to fill), the candidates on each, their notes and stage changes, and
-- Hire, which creates the employee from the opening. Additive only: new tables, nothing existing is changed.

-- ── Openings ──
-- DRAFT (being written), OPEN (taking candidates), ON_HOLD, FILLED (every position hired), CLOSED (given up).
CREATE TABLE hr_opening (
    id                   UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id      UUID NOT NULL REFERENCES organization(id),
    title                VARCHAR(160) NOT NULL,
    -- Department in Hierarchies; the hired employee is placed in it.
    org_unit_id          UUID REFERENCES hr_org_unit(id),
    -- Who follows the candidates with HR. Signed in with their own account, they see this opening in Recruitment.
    hiring_manager_id    UUID REFERENCES employee(id),
    grade_id             UUID REFERENCES hr_grade(id),
    contract_type        VARCHAR(20) NOT NULL DEFAULT 'CDI'
        CHECK (contract_type IN ('CDI', 'CDD', 'ANAPEC', 'INTERN', 'OTHER')),
    positions            SMALLINT NOT NULL DEFAULT 1 CHECK (positions BETWEEN 1 AND 500),
    -- Profile sought
    education            VARCHAR(300),
    experience           VARCHAR(300),
    skills               VARCHAR(1000),
    languages            VARCHAR(300),
    -- Job description, and an optional file in the drive ("Recrutement" folder, HR only)
    description          TEXT,
    description_file_id  UUID REFERENCES stored_file(id) ON DELETE SET NULL,
    -- Hours
    weekly_hours         NUMERIC(5, 2) CHECK (weekly_hours IS NULL OR (weekly_hours > 0 AND weekly_hours <= 80)),
    time_basis           VARCHAR(10) NOT NULL DEFAULT 'FULL_TIME' CHECK (time_basis IN ('FULL_TIME', 'PART_TIME')),
    schedule             VARCHAR(10) NOT NULL DEFAULT 'DAY' CHECK (schedule IN ('DAY', 'SHIFT', 'NIGHT')),
    work_mode            VARCHAR(8) CHECK (work_mode IS NULL OR work_mode IN ('ONSITE', 'REMOTE', 'HYBRID')),
    remote_days          SMALLINT CHECK (remote_days IS NULL OR remote_days BETWEEN 1 AND 6),
    status               VARCHAR(10) NOT NULL DEFAULT 'DRAFT' CHECK (status IN ('DRAFT', 'OPEN', 'ON_HOLD', 'FILLED', 'CLOSED')),
    opened_on            DATE,
    target_start         DATE,
    -- Planned monthly base salary (gross); its cost to the company comes from the payroll simulation.
    planned_salary       NUMERIC(19, 2) CHECK (planned_salary IS NULL OR planned_salary >= 0),
    -- A saved simulation the budget was made from, if any.
    simulation_id        UUID REFERENCES payroll_simulation(id) ON DELETE SET NULL,
    closed_on            DATE,
    created_at           TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at           TIMESTAMPTZ NOT NULL DEFAULT now(),
    created_by           UUID,
    updated_by           UUID,
    deleted_at           TIMESTAMPTZ
);
CREATE INDEX idx_hr_opening_org ON hr_opening (organization_id, status) WHERE deleted_at IS NULL;
CREATE INDEX idx_hr_opening_manager ON hr_opening (hiring_manager_id) WHERE deleted_at IS NULL;

-- ── Candidates ──
-- RECEIVED, SCREENING, INTERVIEW, OFFER, HIRED (only through Hire), REJECTED.
CREATE TABLE hr_candidate (
    id                   UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id      UUID NOT NULL REFERENCES organization(id),
    opening_id           UUID NOT NULL REFERENCES hr_opening(id),
    first_name           VARCHAR(80) NOT NULL,
    last_name            VARCHAR(80) NOT NULL,
    email                VARCHAR(255),
    phone                VARCHAR(40),
    -- Where the application came from (job board, referral, spontaneous...): free text.
    source               VARCHAR(120),
    cv_file_id           UUID REFERENCES stored_file(id) ON DELETE SET NULL,
    stage                VARCHAR(10) NOT NULL DEFAULT 'RECEIVED'
        CHECK (stage IN ('RECEIVED', 'SCREENING', 'INTERVIEW', 'OFFER', 'HIRED', 'REJECTED')),
    stage_changed_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    expected_salary      NUMERIC(19, 2) CHECK (expected_salary IS NULL OR expected_salary >= 0),
    -- The salary offered, used by Hire when set.
    offered_salary       NUMERIC(19, 2) CHECK (offered_salary IS NULL OR offered_salary >= 0),
    interview_at         TIMESTAMPTZ,
    rejection_reason     VARCHAR(500),
    -- Set by Hire: the employee created from this candidate.
    employee_id          UUID REFERENCES employee(id),
    hired_at             TIMESTAMPTZ,
    created_at           TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at           TIMESTAMPTZ NOT NULL DEFAULT now(),
    created_by           UUID,
    deleted_at           TIMESTAMPTZ,
    CONSTRAINT ck_candidate_hired CHECK ((stage = 'HIRED') = (employee_id IS NOT NULL))
);
CREATE INDEX idx_hr_candidate_opening ON hr_candidate (opening_id, stage) WHERE deleted_at IS NULL;
CREATE UNIQUE INDEX uq_hr_candidate_employee ON hr_candidate (employee_id) WHERE employee_id IS NOT NULL;

-- ── What happened to a candidate: notes and stage changes, who and when ──
CREATE TABLE hr_candidate_event (
    id                   UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id      UUID NOT NULL REFERENCES organization(id),
    candidate_id         UUID NOT NULL REFERENCES hr_candidate(id),
    kind                 VARCHAR(6) NOT NULL CHECK (kind IN ('NOTE', 'STAGE')),
    from_stage           VARCHAR(10),
    to_stage             VARCHAR(10),
    note                 VARCHAR(2000),
    created_by           UUID,
    created_at           TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_hr_candidate_event ON hr_candidate_event (candidate_id, created_at);
