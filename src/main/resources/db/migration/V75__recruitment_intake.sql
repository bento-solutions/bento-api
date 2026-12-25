-- Recruitment intake: HR never retypes a candidate. A public application form per opening (questions, proof documents,
-- consent), the details read from a CV and confirmed by a person, and the documents HR checks before Hire.
-- Additive only: new nullable columns and new tables.

-- ── The opening's public link ──
-- Set when the opening is published, NULL once HR closes it (the old link never works again: a new one is generated).
ALTER TABLE hr_opening ADD COLUMN application_token VARCHAR(64);
-- HR closed the link by hand: publishing the opening again does not bring one back on its own.
ALTER TABLE hr_opening ADD COLUMN application_closed_at TIMESTAMPTZ;
CREATE UNIQUE INDEX uq_hr_opening_application_token ON hr_opening (application_token) WHERE application_token IS NOT NULL;

-- ── What HR asks on it ──
CREATE TABLE hr_opening_question (
    id                   UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id      UUID NOT NULL REFERENCES organization(id),
    opening_id           UUID NOT NULL REFERENCES hr_opening(id),
    position             SMALLINT NOT NULL,
    label                VARCHAR(300) NOT NULL,
    kind                 VARCHAR(10) NOT NULL CHECK (kind IN ('TEXT', 'LONG_TEXT', 'YES_NO', 'NUMBER', 'DATE', 'CHOICE')),
    -- CHOICE only: the answers offered.
    options              JSONB,
    required             BOOLEAN NOT NULL DEFAULT FALSE
);
CREATE INDEX idx_hr_opening_question ON hr_opening_question (opening_id, position);

CREATE TABLE hr_opening_document (
    id                   UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id      UUID NOT NULL REFERENCES organization(id),
    opening_id           UUID NOT NULL REFERENCES hr_opening(id),
    position             SMALLINT NOT NULL,
    label                VARCHAR(160) NOT NULL,
    -- The kind it takes in the employee's documents once hired.
    kind                 VARCHAR(12) NOT NULL CHECK (kind IN ('CIN', 'RIB', 'DIPLOMA', 'CERTIFICATE', 'OTHER')),
    required             BOOLEAN NOT NULL DEFAULT FALSE
);
CREATE INDEX idx_hr_opening_document ON hr_opening_document (opening_id, position);

-- ── The candidate ──
-- City, current title, experience, education, languages, skills: typed, or read from the CV and confirmed.
ALTER TABLE hr_candidate ADD COLUMN profile JSONB;
-- Sent through the public form: when, and the consent given (the exact wording accepted, in the language shown).
ALTER TABLE hr_candidate ADD COLUMN applied_at TIMESTAMPTZ;
ALTER TABLE hr_candidate ADD COLUMN consent_at TIMESTAMPTZ;
ALTER TABLE hr_candidate ADD COLUMN consent_language VARCHAR(2);
ALTER TABLE hr_candidate ADD COLUMN consent_text TEXT;

-- The question is copied: HR may change the form afterwards.
CREATE TABLE hr_candidate_answer (
    id                   UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id      UUID NOT NULL REFERENCES organization(id),
    candidate_id         UUID NOT NULL REFERENCES hr_candidate(id),
    position             SMALLINT NOT NULL,
    label                VARCHAR(300) NOT NULL,
    kind                 VARCHAR(10) NOT NULL,
    answer               VARCHAR(3000) NOT NULL
);
CREATE INDEX idx_hr_candidate_answer ON hr_candidate_answer (candidate_id, position);

CREATE TABLE hr_candidate_document (
    id                   UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id      UUID NOT NULL REFERENCES organization(id),
    candidate_id         UUID NOT NULL REFERENCES hr_candidate(id),
    position             SMALLINT NOT NULL,
    label                VARCHAR(160) NOT NULL,
    kind                 VARCHAR(12) NOT NULL,
    file_id              UUID REFERENCES stored_file(id) ON DELETE SET NULL,
    checked_at           TIMESTAMPTZ,
    checked_by           UUID,
    created_at           TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_hr_candidate_document ON hr_candidate_document (candidate_id, position);

-- ── The organization's consent wording ──
-- NULL: Bento's default text in that language.
CREATE TABLE hr_recruitment_settings (
    organization_id      UUID PRIMARY KEY REFERENCES organization(id),
    consent_en           TEXT,
    consent_fr           TEXT,
    consent_ar           TEXT,
    updated_at           TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_by           UUID
);
