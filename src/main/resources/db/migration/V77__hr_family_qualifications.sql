-- HR: each employee's family (relatives, marriages, custody) and qualifications. Additive only: new tables and new
-- parameters; employee.dependents and employee.marital_status stay as typed and are used while there is no family record.

-- ── Relatives ──
CREATE TABLE hr_relative (
    id                       UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id          UUID NOT NULL REFERENCES organization(id),
    employee_id              UUID NOT NULL REFERENCES employee(id),
    -- OTHER: anyone else the employee supports. Kept as information: never counted for the income tax.
    relationship             VARCHAR(14) NOT NULL CHECK (relationship IN ('SPOUSE', 'CHILD', 'ADOPTED_CHILD', 'OTHER')),
    name                     VARCHAR(160) NOT NULL,
    cin                      VARCHAR(20),
    birth_date               DATE,
    note                     VARCHAR(500),
    -- At the employee's charge for the income tax (CGI art. 74-II): HR unticks a child with their own income, or a
    -- husband who is not legally at his wife's charge.
    at_charge                BOOLEAN NOT NULL,
    -- SPOUSE only. social_cover: covered by their own insurance (NULL: not known yet).
    work_status              VARCHAR(12) CHECK (work_status IN ('WORKING', 'NOT_WORKING', 'RETIRED')),
    social_cover             BOOLEAN,
    -- Children only.
    other_parent_id          UUID REFERENCES hr_relative(id),
    disabled                 BOOLEAN NOT NULL DEFAULT FALSE,
    disability_approved_on   DATE,
    custody_holder           VARCHAR(12) CHECK (custody_holder IN ('EMPLOYEE', 'OTHER_PARENT', 'OTHER')),
    custody_decided_on       DATE,
    custody_final            BOOLEAN NOT NULL DEFAULT FALSE,
    created_at               TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at               TIMESTAMPTZ NOT NULL DEFAULT now(),
    created_by               UUID,
    updated_by               UUID,
    deleted_at               TIMESTAMPTZ,
    CONSTRAINT ck_hr_relative_birth CHECK (relationship NOT IN ('CHILD', 'ADOPTED_CHILD') OR birth_date IS NOT NULL),
    CONSTRAINT ck_hr_relative_custody CHECK ((custody_holder IS NULL) = (custody_decided_on IS NULL))
);
CREATE INDEX idx_hr_relative_employee ON hr_relative (organization_id, employee_id) WHERE deleted_at IS NULL;

-- One row per marriage: the same two people can divorce and marry again.
CREATE TABLE hr_marriage (
    id                       UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id          UUID NOT NULL REFERENCES organization(id),
    relative_id              UUID NOT NULL REFERENCES hr_relative(id),
    started_on               DATE NOT NULL,
    ended_on                 DATE,
    end_reason               VARCHAR(8) CHECK (end_reason IN ('DIVORCE', 'DEATH')),
    CONSTRAINT ck_hr_marriage_end CHECK ((ended_on IS NULL) = (end_reason IS NULL) AND (ended_on IS NULL OR ended_on >= started_on))
);
CREATE INDEX idx_hr_marriage_relative ON hr_marriage (relative_id);

-- ── Qualifications ──
-- The organization's own lists. Schools and specialties start empty; levels start with a neutral list, added on first use.
CREATE TABLE hr_qualification_reference (
    id                       UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id          UUID NOT NULL REFERENCES organization(id),
    kind                     VARCHAR(10) NOT NULL CHECK (kind IN ('SCHOOL', 'LEVEL', 'SPECIALTY')),
    label                    VARCHAR(200) NOT NULL,
    position                 INT NOT NULL DEFAULT 0,
    created_at               TIMESTAMPTZ NOT NULL DEFAULT now(),
    deleted_at               TIMESTAMPTZ
);
CREATE UNIQUE INDEX uq_hr_qualification_reference ON hr_qualification_reference (organization_id, kind, lower(label)) WHERE deleted_at IS NULL;

-- School, level and specialty are kept as text: a CV names schools that are not in the lists.
CREATE TABLE hr_qualification (
    id                       UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id          UUID NOT NULL REFERENCES organization(id),
    employee_id              UUID NOT NULL REFERENCES employee(id),
    title                    VARCHAR(200),
    school                   VARCHAR(200),
    level                    VARCHAR(200),
    specialty                VARCHAR(200),
    -- The exact date when known, otherwise only the year.
    obtained_on              DATE,
    obtained_year            SMALLINT CHECK (obtained_year BETWEEN 1900 AND 2200),
    mention                  VARCHAR(80),
    comment                  VARCHAR(1000),
    category                 VARCHAR(12) NOT NULL CHECK (category IN ('RECRUITMENT', 'PERSONAL', 'COMPANY')),
    document_id              UUID REFERENCES hr_document(id),
    created_at               TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at               TIMESTAMPTZ NOT NULL DEFAULT now(),
    created_by               UUID,
    updated_by               UUID,
    deleted_at               TIMESTAMPTZ,
    CONSTRAINT ck_hr_qualification_named CHECK (title IS NOT NULL OR school IS NOT NULL)
);
CREATE INDEX idx_hr_qualification_employee ON hr_qualification (organization_id, employee_id) WHERE deleted_at IS NULL;

-- ── Parameters ──
-- The income tax's own age limit was read in the official text. The family allowance figures come from an HR reviewer
-- only: A_VERIFIER, so the value stays NULL with the figure in the notes (V61). They are shown on the family tab and
-- are never used by the payroll calculation: the CNSS pays the family allowances, not the employer.
-- The reviewer's 700 DH is FAMILY_DEDUCTION_PER_DEPENDANT for 2027, already there and to verify (V74).
INSERT INTO payroll_parameter (code, value, unit, effective_from, source_ref, source_url, status, notes) VALUES
('FAMILY_DEDUCTION_CHILD_MAX_AGE', 27, 'YEARS', DATE '2013-01-01',
 'CGI 2026, art. 74-II-B (LF n° 115-12, art. 9) : enfants à charge dont l''âge n''excède pas 27 ans ; condition d''âge non applicable aux enfants atteints d''une infirmité',
 'https://www.tax.gov.ma/wps/wcm/connect/08712531-1e81-4e28-a38b-2bd9edf8e09e/CGI+2026+FR.pdf?MOD=AJPERES', 'CONFIRMED',
 'Sert à compter les personnes à charge depuis les fiches de la famille. Tout changement compte à partir du mois suivant (art. 74-II).'),
('FAMILY_ALLOWANCE_PER_CHILD_MONTH', NULL, 'MAD', DATE '2004-06-08',
 '[À VÉRIFIER] Allocations familiales CNSS : montant mensuel par enfant', 'https://www.cnss.ma/fr/content/allocations-familiales?language_content_entity=fr', 'A_VERIFIER',
 'Relecteur RH : 300 DH par enfant. À vérifier aussi : le montant dépend-il du rang de l''enfant, et le nombre d''enfants est-il plafonné ? Information seulement : non utilisé par le calcul de la paie.'),
('FAMILY_ALLOWANCE_CHILD_MAX_AGE', NULL, 'YEARS', DATE '2004-06-08',
 '[À VÉRIFIER] Allocations familiales CNSS : âge limite de l''enfant', 'https://www.cnss.ma/fr/content/allocations-familiales?language_content_entity=fr', 'A_VERIFIER',
 'Relecteur RH : 21 ans. À vérifier aussi : la limite dépend-elle de la scolarité de l''enfant ? Information seulement : non utilisé par le calcul de la paie.'),
('FAMILY_ALLOWANCE_DISABLED_FOR_LIFE', NULL, 'COUNT', DATE '2004-06-08',
 '[À VÉRIFIER] Allocations familiales CNSS : enfant handicapé reconnu par la CNSS, sans limite d''âge', 'https://www.cnss.ma/fr/content/allocations-familiales?language_content_entity=fr', 'A_VERIFIER',
 'Relecteur RH : allocation à vie. 1 = sans limite d''âge, 0 = même limite que les autres enfants. Information seulement : non utilisé par le calcul de la paie.');
