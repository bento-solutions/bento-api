-- Family deduction for 2027: 700 DH a year per dependant, 4 200 DH at most (600 / 3 600 in 2026, confirmed, untouched).
-- The only source so far is the accountant, citing a press article; the official text has not been read. As for every
-- parameter in that case (V61, V62), the status is A_VERIFIER and the value stays NULL, with the figure in the notes:
-- a 2027 month is then refused until the value is set, instead of silently using 2026's deduction. An organization sets
-- it in Payroll settings; a later migration fills it in for everyone once the official text is read.
-- No other 2027 value is known: the other parameters and the IR scale go on from 2026.

INSERT INTO payroll_parameter (code, value, unit, effective_from, source_ref, source_url, status, notes) VALUES
('FAMILY_DEDUCTION_PER_DEPENDANT', NULL, 'MAD', DATE '2027-01-01',
 '[À VÉRIFIER] Réduction pour charges de famille à compter de 2027 (CGI art. 74-I) : texte officiel non lu', NULL, 'A_VERIFIER',
 'Expert-comptable, citant un article de presse : 700 DH par an et par personne à charge (600 DH en 2026).'),
('FAMILY_DEDUCTION_MAX', NULL, 'MAD', DATE '2027-01-01',
 '[À VÉRIFIER] Plafond annuel de la réduction pour charges de famille à compter de 2027 (CGI art. 74-I) : texte officiel non lu', NULL, 'A_VERIFIER',
 'Expert-comptable, citant un article de presse : plafond de 4 200 DH par an, soit 6 personnes (3 600 DH en 2026).');
