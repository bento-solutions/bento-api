-- HR step 7: the compliance references, read in official texts (no table or column changes).
--
-- Two rows seeded [À VÉRIFIER] by V62 and V67 are filled in now that the official texts were read:
--   SMIG_HOURLY (2026) and OVERTIME_ANNUAL_HOURS. The other rows are new.
-- LEGAL_HOURS_MONTH stays [À VÉRIFIER]: art. 184 gives 2 288 h a year or 44 h a week, not a monthly figure; the 191 h
-- many payrolls use is a convention for the overtime hourly rate, for the accountant to confirm. The SMIG check uses
-- LEGAL_HOURS_YEAR / 12 instead.

-- ── SMIG, non-agricultural activities ──
UPDATE payroll_parameter
SET value = 17.92, status = 'CONFIRMED',
    source_ref = 'Décret n° 2-25-983 du 29 décembre 2025, art. 1 : 17,92 DH l''heure de travail dans les activités non agricoles, à partir du 1er janvier 2026 (BO n° 7469, édition arabe, p. 10038)',
    source_url = 'https://adala.justice.gov.ma/api/uploads/2026/01/02/',
    notes = 'Lu dans le texte officiel (adala.justice.gov.ma). Sert seulement à avertir quand un salaire est inférieur au SMIG.'
WHERE code = 'SMIG_HOURLY' AND effective_from = DATE '2026-01-01' AND status = 'A_VERIFIER';

INSERT INTO payroll_parameter (code, value, unit, effective_from, effective_to, source_ref, source_url, status, notes)
VALUES ('SMIG_HOURLY', 17.10, 'MAD', DATE '2025-01-01', DATE '2025-12-31',
        'Décret n° 2-24-1122 du 3 janvier 2025, art. 1 : 17,10 DH l''heure, activités non agricoles, à partir du 1er janvier 2025 (BO n° 7367, édition arabe, p. 62)',
        'https://adala.justice.gov.ma/api/uploads/2026/01/05/', 'CONFIRMED', 'Abrogé pour les activités non agricoles par le décret n° 2-25-983 au 1er janvier 2026.')
ON CONFLICT (code, effective_from) DO NOTHING;

-- ── Working hours (Code du travail, loi 65-99, art. 184) ──
INSERT INTO payroll_parameter (code, value, unit, effective_from, source_ref, source_url, status, notes) VALUES
('LEGAL_HOURS_YEAR', 2288, 'HOURS', DATE '2004-06-08',
 'Code du travail, art. 184 : la durée normale de travail est fixée à 2 288 heures par année ou 44 heures par semaine (activités non agricoles)',
 'https://adala.justice.gov.ma/api/uploads/2024/04/30/code%20du%20travail-1714463246806.pdf', 'CONFIRMED',
 'Version consolidée du 26 octobre 2011, p. 73. Activités agricoles : 2 496 heures par an.'),
('LEGAL_HOURS_WEEK', 44, 'HOURS', DATE '2004-06-08',
 'Code du travail, art. 184 : 44 heures par semaine (activités non agricoles)',
 'https://adala.justice.gov.ma/api/uploads/2024/04/30/code%20du%20travail-1714463246806.pdf', 'CONFIRMED',
 'Sert à proratiser le SMIG pour un salarié à temps partiel.'),
('WORK_DAY_MAX_HOURS', 10, 'HOURS', DATE '2004-06-08',
 'Code du travail, art. 184 : la répartition de la durée annuelle ne peut dépasser dix heures par jour',
 'https://adala.justice.gov.ma/api/uploads/2024/04/30/code%20du%20travail-1714463246806.pdf', 'CONFIRMED',
 'Bento avertit pour chaque jour de pointage (heures normales et supplémentaires) au-delà de cette durée.')
ON CONFLICT (code, effective_from) DO NOTHING;

-- ── Annual overtime quota (Code du travail art. 196; décret n° 2-04-570 du 29 décembre 2004, art. 2) ──
UPDATE payroll_parameter
SET value = 80, status = 'CONFIRMED',
    source_ref = 'Décret n° 2-04-570 du 29 décembre 2004 (application de l''art. 196), art. 2 : le contingent annuel d''heures supplémentaires ne dépasse pas 80 heures par salarié',
    source_url = 'https://adala.justice.gov.ma/api/uploads/2024/09/13/',
    notes = 'BO n° 5279 du 3 janvier 2005 (édition arabe). 20 heures de plus après consultation des délégués des salariés ou du comité d''entreprise, sans dépasser 100 heures (OVERTIME_ANNUAL_HOURS_MAX).'
WHERE code = 'OVERTIME_ANNUAL_HOURS' AND effective_from = DATE '2004-06-08' AND status = 'A_VERIFIER';

INSERT INTO payroll_parameter (code, value, unit, effective_from, source_ref, source_url, status, notes)
VALUES ('OVERTIME_ANNUAL_HOURS_MAX', 100, 'HOURS', DATE '2004-06-08',
        'Décret n° 2-04-570 du 29 décembre 2004, art. 2 : au total, les heures supplémentaires ne dépassent pas 100 heures par an et par salarié',
        'https://adala.justice.gov.ma/api/uploads/2024/09/13/', 'CONFIRMED',
        'Au-delà de 80 heures, seulement après consultation des délégués des salariés ou du comité d''entreprise.')
ON CONFLICT (code, effective_from) DO NOTHING;
