-- HR plan step 3: employee documents, leave types and requests, leave balances, sick leave and public holidays, and
-- what the payslip shows of them. Additive only.

-- ── Employee documents ──
-- The file lives in the drive, in the employee's folder under "Salariés" (HR rights needed to see it).
CREATE TABLE hr_document (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id UUID NOT NULL REFERENCES organization(id),
    employee_id     UUID NOT NULL REFERENCES employee(id),
    -- NULL once the document is deleted: the file goes, the record of it stays.
    file_id         UUID REFERENCES stored_file(id) ON DELETE SET NULL,
    kind            VARCHAR(12) NOT NULL
        CHECK (kind IN ('CONTRACT', 'AMENDMENT', 'CIN', 'RIB', 'DIPLOMA', 'CERTIFICATE', 'MEDICAL', 'OTHER')),
    title           VARCHAR(160) NOT NULL,
    issued_on       DATE,
    expires_on      DATE,
    note            VARCHAR(500),
    uploaded_by     UUID,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    deleted_at      TIMESTAMPTZ,
    deleted_by      UUID
);
CREATE INDEX idx_hr_document_employee ON hr_document (organization_id, employee_id) WHERE deleted_at IS NULL;
CREATE INDEX idx_hr_document_expiry ON hr_document (organization_id, expires_on) WHERE deleted_at IS NULL AND expires_on IS NOT NULL;

-- ── Public holidays: not counted as leave days (Code du travail art. 236) ──
CREATE TABLE hr_holiday (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id UUID NOT NULL REFERENCES organization(id),
    day             DATE NOT NULL,
    name            VARCHAR(120) NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    created_by      UUID,
    CONSTRAINT uq_hr_holiday UNIQUE (organization_id, day)
);

-- ── The organization's leave choices ──
CREATE TABLE hr_leave_settings (
    organization_id        UUID PRIMARY KEY REFERENCES organization(id),
    -- The working days a leave day is counted on (weekly rest days are not: art. 236).
    working_days           VARCHAR(27) NOT NULL DEFAULT 'MON,TUE,WED,THU,FRI,SAT',
    -- Sickness: the law does not oblige the employer to pay (art. 273); the CNSS pays from the 4th day (dahir 1-72-184, art. 34).
    waiting_days_paid      BOOLEAN NOT NULL DEFAULT false,
    sick_salary_maintained BOOLEAN NOT NULL DEFAULT false,
    updated_at             TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_by             UUID
);

-- ── Leave types ──
-- ANNUAL uses the balance; UNPAID and leave paid by the CNSS (maternity) are taken off the gross; the others are paid.
CREATE TABLE hr_leave_type (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id UUID NOT NULL REFERENCES organization(id),
    code            VARCHAR(30) NOT NULL,
    name            VARCHAR(120) NOT NULL,
    kind            VARCHAR(10) NOT NULL CHECK (kind IN ('ANNUAL', 'UNPAID', 'FAMILY', 'MATERNITY', 'PATERNITY', 'OTHER')),
    paid_by         VARCHAR(8) NOT NULL CHECK (paid_by IN ('EMPLOYER', 'CNSS', 'NONE')),
    uses_balance    BOOLEAN NOT NULL DEFAULT false,
    -- Days allowed per event (a warning beyond), with where the number comes from.
    max_days        NUMERIC(6, 1) CHECK (max_days > 0),
    source_ref      VARCHAR(300),
    system          BOOLEAN NOT NULL DEFAULT false,
    active          BOOLEAN NOT NULL DEFAULT true,
    position        INT NOT NULL DEFAULT 0,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    deleted_at      TIMESTAMPTZ
);
CREATE UNIQUE INDEX uq_hr_leave_type_code ON hr_leave_type (organization_id, upper(code)) WHERE deleted_at IS NULL;

-- ── Leave requests ──
CREATE TABLE hr_leave_request (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id UUID NOT NULL REFERENCES organization(id),
    employee_id     UUID NOT NULL REFERENCES employee(id),
    type_id         UUID NOT NULL REFERENCES hr_leave_type(id),
    start_date      DATE NOT NULL,
    end_date        DATE NOT NULL,
    -- Working days counted when it was requested or decided (the balance recounts them, less sick days: art. 235).
    days            NUMERIC(6, 1) NOT NULL,
    status          VARCHAR(10) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'APPROVED', 'REFUSED', 'CANCELLED')),
    reason          VARCHAR(500),
    -- Why it was approved beyond the balance, before the right opens or beyond the days the type allows.
    override_reason VARCHAR(500),
    requested_by    UUID,
    requested_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    decided_by      UUID,
    decided_at      TIMESTAMPTZ,
    decision_note   VARCHAR(500),
    cancelled_by    UUID,
    cancelled_at    TIMESTAMPTZ,
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT ck_hr_leave_dates CHECK (end_date >= start_date)
);
CREATE INDEX idx_hr_leave_request_employee ON hr_leave_request (organization_id, employee_id, start_date);
CREATE INDEX idx_hr_leave_request_status ON hr_leave_request (organization_id, status);

-- ── Balance corrections ──
-- OPENING: the balance on a date (staff who joined before Bento); accrual counts from that date. ADJUSTMENT: ± days.
CREATE TABLE hr_leave_adjustment (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id UUID NOT NULL REFERENCES organization(id),
    employee_id     UUID NOT NULL REFERENCES employee(id),
    kind            VARCHAR(10) NOT NULL CHECK (kind IN ('OPENING', 'ADJUSTMENT')),
    on_date         DATE NOT NULL,
    days            NUMERIC(6, 1) NOT NULL,
    reason          VARCHAR(500) NOT NULL,
    created_by      UUID,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    deleted_at      TIMESTAMPTZ,
    deleted_by      UUID,
    CONSTRAINT ck_hr_leave_adjustment_days CHECK (kind = 'OPENING' OR days <> 0)
);
CREATE INDEX idx_hr_leave_adjustment_employee ON hr_leave_adjustment (organization_id, employee_id) WHERE deleted_at IS NULL;
CREATE UNIQUE INDEX uq_hr_leave_opening ON hr_leave_adjustment (organization_id, employee_id)
    WHERE kind = 'OPENING' AND deleted_at IS NULL;

-- ── Sick leave ──
-- An extension continues the same sickness: the waiting days are not counted again.
CREATE TABLE hr_sick_leave (
    id                      UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id         UUID NOT NULL REFERENCES organization(id),
    employee_id             UUID NOT NULL REFERENCES employee(id),
    start_date              DATE NOT NULL,
    end_date                DATE NOT NULL,
    extends_id              UUID REFERENCES hr_sick_leave(id),
    doctor                  VARCHAR(160),
    certificate_received_on DATE,
    -- When HR sent the work-stoppage notice to the CNSS (due within 30 days: dahir 1-72-184, art. 33).
    cnss_filed_on           DATE,
    document_id             UUID REFERENCES hr_document(id),
    status                  VARCHAR(10) NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'CANCELLED')),
    note                    VARCHAR(500),
    created_by              UUID,
    created_at              TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at              TIMESTAMPTZ NOT NULL DEFAULT now(),
    cancelled_by            UUID,
    cancelled_at            TIMESTAMPTZ,
    CONSTRAINT ck_hr_sick_dates CHECK (end_date >= start_date)
);
CREATE INDEX idx_hr_sick_leave_employee ON hr_sick_leave (organization_id, employee_id, start_date);

-- ── What the payslip shows: days present, paid leave and sick days of the month ──
ALTER TABLE payslip ADD COLUMN days_present INT;
ALTER TABLE payslip ADD COLUMN paid_leave_days NUMERIC(6, 2);
ALTER TABLE payslip ADD COLUMN paid_leave_balance NUMERIC(6, 2);
ALTER TABLE payslip ADD COLUMN sick_days_employer INT;
ALTER TABLE payslip ADD COLUMN sick_days_cnss INT;
ALTER TABLE payslip ADD COLUMN sick_days_unpaid INT;
ALTER TABLE payslip ADD COLUMN other_absence_days NUMERIC(6, 2);

-- ── Leave values, from the texts (read in full; see the step 3 report) ──
INSERT INTO payroll_parameter (code, value, unit, effective_from, source_ref, source_url, status, notes) VALUES
('LEAVE_DAYS_PER_MONTH', 1.5, 'DAYS', DATE '2004-06-08',
 'Code du travail (loi 65-99), art. 231 : un jour et demi de travail effectif par mois de service',
 'https://adala.justice.gov.ma/api/uploads/2024/04/30/code%20du%20travail-1714463246806.pdf', 'CONFIRMED',
 '2 jours par mois pour les salariés de moins de 18 ans (non géré : la date de naissance n''est pas saisie).'),
('LEAVE_ELIGIBILITY_MONTHS', 6, 'MONTHS', DATE '2004-06-08',
 'Code du travail, art. 231 : droit au congé après six mois de service continu',
 'https://adala.justice.gov.ma/api/uploads/2024/04/30/code%20du%20travail-1714463246806.pdf', 'CONFIRMED', NULL),
('LEAVE_SENIORITY_DAYS', 1.5, 'DAYS', DATE '2004-06-08',
 'Code du travail, art. 232 : un jour et demi par période de cinq années de service',
 'https://adala.justice.gov.ma/api/uploads/2024/04/30/code%20du%20travail-1714463246806.pdf', 'CONFIRMED', NULL),
('LEAVE_SENIORITY_YEARS', 5, 'YEARS', DATE '2004-06-08',
 'Code du travail, art. 232 : par période, continue ou non, de cinq années de service',
 'https://adala.justice.gov.ma/api/uploads/2024/04/30/code%20du%20travail-1714463246806.pdf', 'CONFIRMED', NULL),
('LEAVE_ANNUAL_MAX', 30, 'DAYS', DATE '2004-06-08',
 'Code du travail, art. 232 : la durée totale du congé ne peut dépasser trente jours de travail effectif',
 'https://adala.justice.gov.ma/api/uploads/2024/04/30/code%20du%20travail-1714463246806.pdf', 'CONFIRMED', NULL),
('SICK_WAITING_DAYS', 3, 'DAYS', DATE '2004-06-08',
 'Dahir 1-72-184 (sécurité sociale), art. 34 : indemnité journalière due à partir du quatrième jour d''incapacité',
 'https://acaps.ma/file/1566', 'CONFIRMED',
 'La CNSS verse 2/3 du salaire journalier moyen (art. 35) directement au salarié ; elle n''est pas calculée ici.'),
('SICK_CNSS_NOTICE_DAYS', 30, 'DAYS', DATE '2004-06-08',
 'Dahir 1-72-184, art. 33 : avis d''arrêt de travail adressé à la CNSS dans les trente jours',
 'https://acaps.ma/file/1566', 'CONFIRMED', NULL),
('SICK_CERTIFICATE_AFTER_DAYS', 4, 'DAYS', DATE '2004-06-08',
 'Code du travail, art. 271 : certificat médical si l''absence dépasse quatre jours',
 'https://adala.justice.gov.ma/api/uploads/2024/04/30/code%20du%20travail-1714463246806.pdf', 'CONFIRMED', NULL);
