-- Payroll parameters in force on 1 January 2026, each with its source.
-- CONFIRMED: read in the official text cited. A_VERIFIER: no official text could be read, so the value is
-- NULL (never guessed) and the engine refuses to calculate until a later migration fills it in. The notes
-- give the figure that secondary (non-official) sites publish, for the chartered accountant to check.

INSERT INTO payroll_parameter (code, value, unit, effective_from, source_ref, source_url, status, notes) VALUES
-- Frais inhérents à la fonction ou à l'emploi
('PRO_EXPENSES_RATE_LOW', 0.35, 'RATE', DATE '2026-01-01',
 'CGI 2026, art. 59-I-A (LF n° 50-22, art. 6) : 35 % si le revenu brut annuel imposable n''excède pas 78 000 DH',
 'https://www.tax.gov.ma/wps/wcm/connect/08712531-1e81-4e28-a38b-2bd9edf8e09e/CGI+2026+FR.pdf?MOD=AJPERES', 'CONFIRMED',
 'Base : revenu brut imposable hors avantages en argent ou en nature.'),
('PRO_EXPENSES_RATE_HIGH', 0.25, 'RATE', DATE '2026-01-01',
 'CGI 2026, art. 59-I-A : 25 % au-delà de 78 000 DH de revenu brut annuel imposable',
 'https://www.tax.gov.ma/wps/wcm/connect/08712531-1e81-4e28-a38b-2bd9edf8e09e/CGI+2026+FR.pdf?MOD=AJPERES', 'CONFIRMED', NULL),
('PRO_EXPENSES_THRESHOLD_YEAR', 78000, 'MAD', DATE '2026-01-01',
 'CGI 2026, art. 59-I-A : seuil de 78 000 DH de revenu brut annuel imposable',
 'https://www.tax.gov.ma/wps/wcm/connect/08712531-1e81-4e28-a38b-2bd9edf8e09e/CGI+2026+FR.pdf?MOD=AJPERES', 'CONFIRMED',
 'Appliqué au mois : brut imposable du mois × 12.'),
('PRO_EXPENSES_CAP_YEAR', 35000, 'MAD', DATE '2026-01-01',
 'CGI 2026, art. 59-I-A : déduction plafonnée à 35 000 DH par an',
 'https://www.tax.gov.ma/wps/wcm/connect/08712531-1e81-4e28-a38b-2bd9edf8e09e/CGI+2026+FR.pdf?MOD=AJPERES', 'CONFIRMED',
 'Appliqué au mois : 35 000 / 12.'),
-- Réduction pour charges de famille
('FAMILY_DEDUCTION_PER_DEPENDANT', 600, 'MAD', DATE '2026-01-01',
 'CGI 2026, art. 74-I, modifié par la LF n° 50-25 (art. 7) ; Note circulaire DGI n° 737, § II-1 : 600 DH par an et par personne à charge',
 'https://www.finances.gov.ma/Publication/dgi/2026/NC737LF2026.pdf', 'CONFIRMED',
 'Revenus acquis à compter du 1er janvier 2026 (500 DH en 2025). Personnes à charge : conjoint, enfants (art. 74-II).'),
('FAMILY_DEDUCTION_MAX', 3600, 'MAD', DATE '2026-01-01',
 'CGI 2026, art. 74-I ; Note circulaire DGI n° 737, § II-1 : plafond de 3 600 DH par an (6 personnes)',
 'https://www.finances.gov.ma/Publication/dgi/2026/NC737LF2026.pdf', 'CONFIRMED', NULL),
-- AMO : part de solidarité
('AMO_SOLIDARITY_EMPLOYER', 0.0185, 'RATE', DATE '2026-01-01',
 'CNSS, « Paiement des cotisations » : cotisation de solidarité de 1,85 % (art. 114 de la loi n° 65-00)',
 'https://www.cnss.ma/fr/employeur/affilie/demarches-et-procedures/paiement-des-cotisations', 'CONFIRMED',
 'À la charge de l''employeur, sur la totalité du salaire.'),
-- Cotisations CNSS non confirmées par un texte officiel lisible
('CNSS_PS_EMPLOYEE', NULL, 'RATE', DATE '2026-01-01',
 '[À VÉRIFIER] Prestations sociales (court et long terme, IPE comprise), part salariale : barème CNSS / décret',
 'https://www.cnss.ma/fr/employeur/affilie/demarches-et-procedures/paiement-des-cotisations', 'A_VERIFIER',
 'Sites secondaires : 4,48 %. La CNSS indique seulement que l''IPE (0,19 % salarié) est comprise dans le taux global.'),
('CNSS_PS_EMPLOYER', NULL, 'RATE', DATE '2026-01-01',
 '[À VÉRIFIER] Prestations sociales (court et long terme, IPE comprise), part patronale : barème CNSS / décret',
 'https://www.cnss.ma/fr/employeur/affilie/demarches-et-procedures/paiement-des-cotisations', 'A_VERIFIER',
 'Sites secondaires : 8,98 %. La CNSS indique seulement que l''IPE (0,38 % employeur) est comprise dans le taux global.'),
('CNSS_PS_CEILING_MONTH', NULL, 'MAD', DATE '2026-01-01',
 '[À VÉRIFIER] Plafond mensuel des prestations sociales CNSS', NULL, 'A_VERIFIER',
 'Sites secondaires : 6 000 DH par mois.'),
('AMO_EMPLOYEE', NULL, 'RATE', DATE '2026-01-01',
 '[À VÉRIFIER] AMO, part salariale (sans plafond)',
 'https://www.cnss.ma/fr/content/quel-est-le-taux-de-cotisation-de-lamo-pour-les-salari%C3%A9s', 'A_VERIFIER',
 'Sites secondaires et extrait de la FAQ CNSS (page illisible) : 2,26 %.'),
('AMO_EMPLOYER', NULL, 'RATE', DATE '2026-01-01',
 '[À VÉRIFIER] AMO, part patronale hors solidarité (sans plafond)',
 'https://www.cnss.ma/fr/content/quel-est-le-taux-de-cotisation-de-lamo-pour-les-salari%C3%A9s', 'A_VERIFIER',
 'Sites secondaires : 2,26 % (+ 1,85 % de solidarité = 4,11 %).'),
('FAMILY_ALLOWANCE_EMPLOYER', NULL, 'RATE', DATE '2026-01-01',
 '[À VÉRIFIER] Prestations familiales, part patronale (sans plafond)',
 'https://www.cnss.ma/fr/content/allocations-familiales?language_content_entity=fr', 'A_VERIFIER',
 'Sites secondaires et extrait de la FAQ CNSS (page illisible) : 6,40 %.'),
('TRAINING_TAX_EMPLOYER', NULL, 'RATE', DATE '2026-01-01',
 '[À VÉRIFIER] Taxe de formation professionnelle (décret n° 2-73-633 du 22 mai 1974 et textes modificatifs)', NULL, 'A_VERIFIER',
 'Sites secondaires : 1,60 %, employeur, sans plafond.'),
('SMIG_HOURLY', NULL, 'MAD', DATE '2026-01-01',
 '[À VÉRIFIER] SMIG horaire, secteurs non agricoles (décret n° 2-25-983, BO n° 7469 du 29 décembre 2025, d''après des sites secondaires)', NULL, 'A_VERIFIER',
 'Sites secondaires : 17,92 DH. Sert seulement à avertir quand un salaire paraît inférieur au SMIG.'),
('LEGAL_HOURS_MONTH', NULL, 'HOURS', DATE '2026-01-01',
 '[À VÉRIFIER] Durée légale du travail : Code du travail, art. 184 (2 288 heures par an)', NULL, 'A_VERIFIER',
 'Pratique courante : 191 heures par mois. Sert au taux horaire des heures supplémentaires.'),
-- Convention de calcul (pas un taux légal)
('AMOUNT_ROUNDING', 0.01, 'MAD', DATE '2026-01-01',
 'Convention Bento : chaque montant du bulletin est arrondi au centime, demi supérieur', NULL, 'CONVENTION',
 'À confirmer par l''expert-comptable : le CGI, art. 167, arrondit les bases à la dizaine supérieure et chaque versement au dirham supérieur.');

-- Barème annuel de l'IR (CGI 2026, art. 73-I ; LF n° 60-24, art. 8). Tranches : au-delà de lower_bound, jusqu'à upper_bound.
INSERT INTO payroll_scale (scale, effective_from, position, lower_bound, upper_bound, rate, source_ref, source_url, status) VALUES
('IR_ANNUAL', DATE '2026-01-01', 1, 0, 40000, 0, 'CGI 2026, art. 73-I : tranche jusqu''à 40 000 DH exonérée',
 'https://www.tax.gov.ma/wps/wcm/connect/08712531-1e81-4e28-a38b-2bd9edf8e09e/CGI+2026+FR.pdf?MOD=AJPERES', 'CONFIRMED'),
('IR_ANNUAL', DATE '2026-01-01', 2, 40000, 60000, 0.10, 'CGI 2026, art. 73-I : 10 % de 40 001 à 60 000 DH',
 'https://www.tax.gov.ma/wps/wcm/connect/08712531-1e81-4e28-a38b-2bd9edf8e09e/CGI+2026+FR.pdf?MOD=AJPERES', 'CONFIRMED'),
('IR_ANNUAL', DATE '2026-01-01', 3, 60000, 80000, 0.20, 'CGI 2026, art. 73-I : 20 % de 60 001 à 80 000 DH',
 'https://www.tax.gov.ma/wps/wcm/connect/08712531-1e81-4e28-a38b-2bd9edf8e09e/CGI+2026+FR.pdf?MOD=AJPERES', 'CONFIRMED'),
('IR_ANNUAL', DATE '2026-01-01', 4, 80000, 100000, 0.30, 'CGI 2026, art. 73-I : 30 % de 80 001 à 100 000 DH',
 'https://www.tax.gov.ma/wps/wcm/connect/08712531-1e81-4e28-a38b-2bd9edf8e09e/CGI+2026+FR.pdf?MOD=AJPERES', 'CONFIRMED'),
('IR_ANNUAL', DATE '2026-01-01', 5, 100000, 180000, 0.34, 'CGI 2026, art. 73-I : 34 % de 100 001 à 180 000 DH',
 'https://www.tax.gov.ma/wps/wcm/connect/08712531-1e81-4e28-a38b-2bd9edf8e09e/CGI+2026+FR.pdf?MOD=AJPERES', 'CONFIRMED'),
('IR_ANNUAL', DATE '2026-01-01', 6, 180000, NULL, 0.37, 'CGI 2026, art. 73-I : 37 % pour le surplus',
 'https://www.tax.gov.ma/wps/wcm/connect/08712531-1e81-4e28-a38b-2bd9edf8e09e/CGI+2026+FR.pdf?MOD=AJPERES', 'CONFIRMED');

-- Prime d'ancienneté (Code du travail, art. 350): official text not read, so years and rates are NULL.
INSERT INTO payroll_scale (scale, effective_from, position, lower_bound, upper_bound, rate, source_ref, status, notes) VALUES
('SENIORITY', DATE '2026-01-01', 1, NULL, NULL, NULL, '[À VÉRIFIER] Code du travail, art. 350', 'A_VERIFIER', 'Sites secondaires : 5 % après 2 ans de service.'),
('SENIORITY', DATE '2026-01-01', 2, NULL, NULL, NULL, '[À VÉRIFIER] Code du travail, art. 350', 'A_VERIFIER', 'Sites secondaires : 10 % après 5 ans.'),
('SENIORITY', DATE '2026-01-01', 3, NULL, NULL, NULL, '[À VÉRIFIER] Code du travail, art. 350', 'A_VERIFIER', 'Sites secondaires : 15 % après 12 ans.'),
('SENIORITY', DATE '2026-01-01', 4, NULL, NULL, NULL, '[À VÉRIFIER] Code du travail, art. 350', 'A_VERIFIER', 'Sites secondaires : 20 % après 20 ans.'),
('SENIORITY', DATE '2026-01-01', 5, NULL, NULL, NULL, '[À VÉRIFIER] Code du travail, art. 350', 'A_VERIFIER', 'Sites secondaires : 25 % après 25 ans.');

-- Majorations des heures supplémentaires (Code du travail, art. 201): lower_bound names the kind (25, 50, 100).
INSERT INTO payroll_scale (scale, effective_from, position, lower_bound, upper_bound, rate, source_ref, status, notes) VALUES
('OVERTIME', DATE '2026-01-01', 1, 25, NULL, NULL, '[À VÉRIFIER] Code du travail, art. 201', 'A_VERIFIER', 'Sites secondaires : +25 % (jour, jours ouvrables).'),
('OVERTIME', DATE '2026-01-01', 2, 50, NULL, NULL, '[À VÉRIFIER] Code du travail, art. 201', 'A_VERIFIER', 'Sites secondaires : +50 % (nuit, ou jour de repos le jour).'),
('OVERTIME', DATE '2026-01-01', 3, 100, NULL, NULL, '[À VÉRIFIER] Code du travail, art. 201', 'A_VERIFIER', 'Sites secondaires : +100 % (jour de repos la nuit).');
