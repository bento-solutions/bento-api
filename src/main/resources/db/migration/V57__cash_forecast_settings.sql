-- Cash forecast: the assumptions an organization tunes for its estimated income and expenses.
CREATE TABLE cash_forecast_settings (
    organization_id        UUID PRIMARY KEY REFERENCES organization(id),
    -- Share of expected expenses set aside each month for the unforeseen (provisions).
    provision_percent      NUMERIC(5, 2) NOT NULL DEFAULT 5,
    -- Chance that an open deal (not yet won) is signed.
    open_deal_probability  NUMERIC(5, 2) NOT NULL DEFAULT 40,
    -- How long a project takes when the deal gives no delivery date.
    project_days           INTEGER NOT NULL DEFAULT 30,
    -- Corporate tax (IS) rate used to estimate it from the year's result.
    is_rate                NUMERIC(5, 2) NOT NULL DEFAULT 20,
    updated_at             TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_by             UUID
);
