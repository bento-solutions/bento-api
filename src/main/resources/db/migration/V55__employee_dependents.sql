-- Payroll calculation: each dependent lowers the employee's IR (600 dirhams a year in 2026, at most 6).
ALTER TABLE employee ADD COLUMN dependents INT NOT NULL DEFAULT 0 CHECK (dependents BETWEEN 0 AND 6);
