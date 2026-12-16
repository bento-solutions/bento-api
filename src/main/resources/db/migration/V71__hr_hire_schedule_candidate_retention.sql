-- HR step 7, the gaps left by step 6. Additive: new nullable columns and one parameter row.

-- ── 1. Time basis and schedule follow the hire from the opening onto the employee ──
ALTER TABLE employee ADD COLUMN time_basis VARCHAR(10)
    CHECK (time_basis IS NULL OR time_basis IN ('FULL_TIME', 'PART_TIME'));
ALTER TABLE employee ADD COLUMN work_schedule VARCHAR(10)
    CHECK (work_schedule IS NULL OR work_schedule IN ('DAY', 'SHIFT', 'NIGHT'));

-- Employees already hired through Recruitment get them from their opening.
UPDATE employee e SET time_basis = o.time_basis, work_schedule = o.schedule
FROM hr_candidate c JOIN hr_opening o ON o.id = c.opening_id
WHERE c.employee_id = e.id AND e.time_basis IS NULL AND e.work_schedule IS NULL;

-- ── 2. Candidates' personal data is not kept longer than needed (loi 09-08) ──
-- A purged candidate keeps an anonymous row (stage, dates) so the recruitment figures stay right.
ALTER TABLE hr_candidate ADD COLUMN purged_at TIMESTAMPTZ;
ALTER TABLE hr_candidate ADD COLUMN purged_by UUID;

-- No official text fixes the period: loi 09-08 art. 3 and CNDP délibération n° 298-AU-2014 (art. 6) only say "no longer
-- than necessary for the purpose". Left NULL [À VÉRIFIER]: each organization sets its own in Payroll → Settings, and
-- nothing is purged until it does.
INSERT INTO payroll_parameter (code, value, unit, effective_from, source_ref, source_url, status, notes)
VALUES ('CANDIDATE_RETENTION_MONTHS', NULL, 'MONTHS', DATE '2009-03-05',
        '[À VÉRIFIER] Durée de conservation des données des candidats non retenus : loi n° 09-08, art. 3 ; délibération CNDP n° 298-AU-2014 du 11/04/2014, art. 6 (« au-delà de la durée nécessaire à la réalisation des finalités »), sans durée chiffrée',
        'https://www.cndp.ma/wp-content/uploads/2023/01/deliberation-n-298-AU-2014-11-04-2014.pdf', 'A_VERIFIER',
        'À fixer par l''organisation (Paie → Paramètres), par exemple avec son DPO. Tant qu''elle est vide, aucun candidat n''est purgé.')
ON CONFLICT (code, effective_from) DO NOTHING;
