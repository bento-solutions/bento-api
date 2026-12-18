-- HR plan step 4: Pointage (each employee's weekly timesheet and overtime), Validation (the manager's decision) and the
-- HR confirmation of the month's time, which locks it and gives payroll its overtime hours. Additive only.

-- ── The employee's Bento account ──
-- user_id: the account the employee signs in with (Pointage shows their own data). invitation_id: the invitation HR sent
-- from the profile; whoever accepts it is linked to the employee at their first sign-in.
ALTER TABLE employee ADD COLUMN user_id UUID REFERENCES app_user(id);
ALTER TABLE employee ADD COLUMN invitation_id UUID REFERENCES user_invitation(id);
CREATE UNIQUE INDEX uq_employee_user ON employee (organization_id, user_id) WHERE user_id IS NOT NULL AND deleted_at IS NULL;
CREATE INDEX idx_employee_invitation ON employee (invitation_id) WHERE invitation_id IS NOT NULL;

-- ── Weekly timesheets ──
-- DRAFT (being filled), SUBMITTED (sent to the manager), VALIDATED (the manager or HR accepted it), RETURNED (sent back
-- with a note; the employee corrects it and submits again).
CREATE TABLE hr_timesheet (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id UUID NOT NULL REFERENCES organization(id),
    employee_id     UUID NOT NULL REFERENCES employee(id),
    week_start      DATE NOT NULL CHECK (EXTRACT(ISODOW FROM week_start) = 1),
    status          VARCHAR(10) NOT NULL DEFAULT 'DRAFT' CHECK (status IN ('DRAFT', 'SUBMITTED', 'VALIDATED', 'RETURNED')),
    submitted_by    UUID,
    submitted_at    TIMESTAMPTZ,
    decided_by      UUID,
    decided_at      TIMESTAMPTZ,
    decision_note   VARCHAR(500),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (organization_id, employee_id, week_start)
);
CREATE INDEX idx_hr_timesheet_week ON hr_timesheet (organization_id, week_start);

-- One line per day worked: the normal hours and the overtime at each majoration (Code du travail art. 201), with the
-- reason the overtime was needed.
CREATE TABLE hr_timesheet_day (
    timesheet_id    UUID NOT NULL REFERENCES hr_timesheet(id) ON DELETE CASCADE,
    work_date       DATE NOT NULL,
    hours           NUMERIC(4, 2) NOT NULL DEFAULT 0 CHECK (hours >= 0 AND hours <= 24),
    overtime_25     NUMERIC(4, 2) NOT NULL DEFAULT 0 CHECK (overtime_25 >= 0),
    overtime_50     NUMERIC(4, 2) NOT NULL DEFAULT 0 CHECK (overtime_50 >= 0),
    overtime_100    NUMERIC(4, 2) NOT NULL DEFAULT 0 CHECK (overtime_100 >= 0),
    overtime_reason VARCHAR(300),
    note            VARCHAR(300),
    PRIMARY KEY (timesheet_id, work_date),
    CONSTRAINT ck_hr_timesheet_day_total CHECK (hours + overtime_25 + overtime_50 + overtime_100 <= 24),
    CONSTRAINT ck_hr_timesheet_day_reason CHECK (overtime_25 + overtime_50 + overtime_100 = 0 OR overtime_reason IS NOT NULL)
);

-- ── The month's time confirmed by HR ──
-- Once confirmed, no timesheet day of the month changes and payroll takes the validated overtime of the month.
-- Reopening is possible while the month's payroll is not validated.
CREATE TABLE hr_time_month (
    organization_id UUID NOT NULL REFERENCES organization(id),
    period          VARCHAR(7) NOT NULL CHECK (period ~ '^[0-9]{4}-[0-9]{2}$'),
    confirmed_by    UUID,
    confirmed_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (organization_id, period)
);

-- ── Overtime limit ──
-- Not confirmed from an official text yet: NULL until verified, and Bento then only warns.
INSERT INTO payroll_parameter (code, value, unit, effective_from, source_ref, source_url, status, notes) VALUES
('OVERTIME_ANNUAL_HOURS', NULL, 'HOURS', DATE '2004-06-08',
 '[À VÉRIFIER] Code du travail (loi 65-99), art. 196, et son décret d''application sur les heures supplémentaires',
 NULL, 'A_VERIFIER', 'Contingent annuel d''heures supplémentaires par salarié : à confirmer dans le texte officiel.');
