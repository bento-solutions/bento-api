-- A devis now keeps what the sales form has always sent: its lines (they were dropped because the
-- table had nowhere to put them), a business number (DEV-2026-0001) and an introduction printed
-- under the title on the PDF.
ALTER TABLE proposal ADD COLUMN IF NOT EXISTS lines JSONB;
ALTER TABLE proposal ADD COLUMN IF NOT EXISTS proposal_number VARCHAR(40);
ALTER TABLE proposal ADD COLUMN IF NOT EXISTS introduction TEXT;
