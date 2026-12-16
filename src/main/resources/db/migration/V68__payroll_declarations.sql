-- HR plan step 5: Declarations. The monthly CNSS BDS (DAMANCOM e-BDS file exchange), the monthly IR withheld on
-- salaries (CGI art. 174-I) and the annual déclaration des traitements et salaires (ex 9421, CGI art. 79, Simpl-IR EDI).
-- Additive only. The employer's own identifiers (raison sociale, address, IF, ICE, RC, CNSS) stay in invoice_template.

-- The one employer field no table holds yet: the DGI commune code of the head office (DTS <commune><code>).
ALTER TABLE payroll_settings ADD COLUMN dgi_commune_code VARCHAR(12) CHECK (dgi_commune_code IS NULL OR dgi_commune_code ~ '^[0-9]{3}\.[0-9]{2}\.[0-9]{2}$');

-- One declaration of a period and its life: to prepare, filed, paid. CNSS_BDS and IR_MONTHLY: period 'YYYY-MM';
-- DTS_ANNUAL: period 'YYYY'. No row yet means "to prepare".
CREATE TABLE payroll_declaration (
    id                  UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id     UUID NOT NULL REFERENCES organization(id),
    kind                VARCHAR(12) NOT NULL CHECK (kind IN ('CNSS_BDS', 'IR_MONTHLY', 'DTS_ANNUAL')),
    period              VARCHAR(7) NOT NULL CHECK (period ~ '^[0-9]{4}(-[0-9]{2})?$'),
    status              VARCHAR(10) NOT NULL DEFAULT 'TO_PREPARE' CHECK (status IN ('TO_PREPARE', 'FILED', 'PAID')),
    filed_on            DATE,
    filed_by            UUID,
    -- The payment (CNSS contributions, or IR with its bordereau-avis): the DTS lists each IR payment in <listVersements>.
    paid_on             DATE,
    paid_by             UUID,
    payment_method      VARCHAR(3) CHECK (payment_method IS NULL OR payment_method IN ('ES', 'CH', 'SIR')),
    payment_reference   VARCHAR(60),
    receipt_number      VARCHAR(60),
    principal           NUMERIC(19, 2) CHECK (principal IS NULL OR principal >= 0),
    penalty             NUMERIC(19, 2) CHECK (penalty IS NULL OR penalty >= 0),
    surcharge           NUMERIC(19, 2) CHECK (surcharge IS NULL OR surcharge >= 0),
    note                VARCHAR(500),
    file_generated_at   TIMESTAMPTZ,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (organization_id, kind, period)
);

-- The CNSS préétabli of a month (file AFFEBDS_<affilié>_<période>, records A00 to A03), as received: the BDS repeats
-- its A00 and A01 records and its insured (A02) with their family allowances.
CREATE TABLE payroll_cnss_preetabli (
    id                  UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id     UUID NOT NULL REFERENCES organization(id),
    period              CHAR(7) NOT NULL,
    file_name           VARCHAR(120),
    affiliate_number    CHAR(7) NOT NULL,
    transfer_id         CHAR(14) NOT NULL,
    content             TEXT NOT NULL,
    imported_at         TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    imported_by         UUID,
    UNIQUE (organization_id, period)
);

-- The BDS lines of a month as prepared from the validated payroll and the préétabli; HR may correct the days and the
-- situation of each line until the declaration is filed. Amounts in MAD (written in centimes in the file).
CREATE TABLE payroll_cnss_line (
    id                  UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    declaration_id      UUID NOT NULL REFERENCES payroll_declaration(id) ON DELETE CASCADE,
    employee_id         UUID REFERENCES employee(id),
    -- FALSE: an insured of the préétabli (record B02); TRUE: an entrant, not on the préétabli (record B04).
    entrant             BOOLEAN NOT NULL,
    insured_number      VARCHAR(9),
    cin                 VARCHAR(20),
    full_name           VARCHAR(60) NOT NULL,
    children            INT NOT NULL DEFAULT 0,
    af_to_pay           NUMERIC(19, 2) NOT NULL DEFAULT 0,
    af_to_deduct        NUMERIC(19, 2) NOT NULL DEFAULT 0,
    af_net              NUMERIC(19, 2) NOT NULL DEFAULT 0,
    af_to_return        NUMERIC(19, 2) NOT NULL DEFAULT 0,
    days                INT NOT NULL CHECK (days BETWEEN 0 AND 26),
    salary_real         NUMERIC(19, 2) NOT NULL CHECK (salary_real >= 0),
    salary_capped       NUMERIC(19, 2) NOT NULL CHECK (salary_capped >= 0),
    -- Blank, or a situation of the cahier des charges: SO, DE, AT, CS, MS, MP (IT and IL are not offered: [À VÉRIFIER]).
    situation           VARCHAR(2),
    position            INT NOT NULL
);
CREATE INDEX idx_payroll_cnss_line_declaration ON payroll_cnss_line (declaration_id);

-- Which DTS "nature de l'élément exonéré" (NAT_ELEM_EXO_1 to 25, Annexe 2) each exempt payslip line code is declared as.
CREATE TABLE payroll_dgi_exempt_nature (
    organization_id     UUID NOT NULL REFERENCES organization(id),
    line_code           VARCHAR(40) NOT NULL,
    nature_code         VARCHAR(16) NOT NULL CHECK (nature_code ~ '^NAT_ELEM_EXO_([1-9]|1[0-9]|2[0-5])$'),
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_by          UUID,
    PRIMARY KEY (organization_id, line_code)
);
