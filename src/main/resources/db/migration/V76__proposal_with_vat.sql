-- A devis is sent with or without VAT, chosen per devis. Additive: every devis already there, and
-- any request that does not say, stays "with VAT".
ALTER TABLE proposal ADD COLUMN IF NOT EXISTS with_vat BOOLEAN NOT NULL DEFAULT TRUE;
