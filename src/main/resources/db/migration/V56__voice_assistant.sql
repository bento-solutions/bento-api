-- Voice assistant: which users of an organization may use it, its monthly budget, and the cost of
-- every model call (tokens and US dollars), counted against that budget.

CREATE TABLE voice_assistant_settings (
    organization_id     UUID PRIMARY KEY REFERENCES organization(id),
    enabled             BOOLEAN NOT NULL DEFAULT FALSE,
    monthly_budget_usd  NUMERIC(10, 2) NOT NULL,
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_by          UUID
);

CREATE TABLE voice_assistant_user (
    organization_id     UUID NOT NULL REFERENCES organization(id),
    user_id             UUID NOT NULL,
    PRIMARY KEY (organization_id, user_id)
);

CREATE TABLE voice_assistant_usage (
    id                  BIGSERIAL PRIMARY KEY,
    organization_id     UUID NOT NULL REFERENCES organization(id),
    user_id             UUID NOT NULL,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    -- ask (a request) or confirm (a confirmed change)
    kind                VARCHAR(10) NOT NULL,
    model               VARCHAR(80) NOT NULL,
    input_tokens        INTEGER NOT NULL DEFAULT 0,
    cached_input_tokens INTEGER NOT NULL DEFAULT 0,
    output_tokens       INTEGER NOT NULL DEFAULT 0,
    cost_usd            NUMERIC(12, 6) NOT NULL DEFAULT 0
);
CREATE INDEX idx_voice_assistant_usage_org_time ON voice_assistant_usage (organization_id, created_at);
