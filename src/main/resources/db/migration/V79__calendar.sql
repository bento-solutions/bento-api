-- Calendar: the organization's own events, and the Google account they are kept in step with.
-- Additive only: two new tables.

-- ── Events ──
-- A timed event runs from starts_at to ends_at. An all-day event also carries its first and last day (both included);
-- its starts_at and ends_at are midnight of the first day and midnight after the last, in time_zone.
CREATE TABLE calendar_event (
    id                  UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id     UUID NOT NULL REFERENCES organization(id),
    title               VARCHAR(300) NOT NULL,
    description         TEXT,
    location            VARCHAR(500),
    all_day             BOOLEAN NOT NULL DEFAULT FALSE,
    starts_at           TIMESTAMPTZ NOT NULL,
    ends_at             TIMESTAMPTZ NOT NULL,
    start_date          DATE,
    end_date            DATE,
    time_zone           VARCHAR(60) NOT NULL DEFAULT 'Africa/Casablanca',
    -- [{"email": "...", "name": "...", "response": "accepted"}]; response is what Google reports.
    guests              JSONB NOT NULL DEFAULT '[]'::jsonb,
    -- The partner or deal the event is about, as on tasks.
    related_entity_type VARCHAR(50),
    related_entity_id   UUID,
    -- Where the event was first written.
    origin              VARCHAR(10) NOT NULL DEFAULT 'BENTO' CHECK (origin IN ('BENTO', 'GOOGLE')),
    -- The same event in the connected Google calendar.
    google_event_id     VARCHAR(1024),
    google_etag         VARCHAR(120),
    google_updated      TIMESTAMPTZ,
    google_link         VARCHAR(1000),
    -- What still has to be sent to Google: UPSERT (create or change) or DELETE. NULL: nothing.
    google_pending      VARCHAR(10) CHECK (google_pending IN ('UPSERT', 'DELETE')),
    google_attempts     INT NOT NULL DEFAULT 0,
    google_error        VARCHAR(500),
    created_at          TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_by          UUID,
    updated_by          UUID,
    version             BIGINT NOT NULL DEFAULT 0,
    deleted_at          TIMESTAMPTZ,
    CONSTRAINT ck_calendar_event_range CHECK (ends_at >= starts_at),
    CONSTRAINT ck_calendar_event_all_day CHECK (NOT all_day OR (start_date IS NOT NULL AND end_date IS NOT NULL AND end_date >= start_date))
);
CREATE INDEX idx_calendar_event_range ON calendar_event (organization_id, starts_at, ends_at) WHERE deleted_at IS NULL;
CREATE UNIQUE INDEX uq_calendar_event_google ON calendar_event (organization_id, google_event_id) WHERE google_event_id IS NOT NULL;
CREATE INDEX idx_calendar_event_pending ON calendar_event (organization_id) WHERE google_pending IS NOT NULL;

-- ── The connected Google account: one per organization ──
-- refresh_token_enc is the refresh token encrypted by the application (AES-GCM); it is never stored or returned in clear.
-- A disconnected account keeps its row (and its e-mail) without a token, so connecting the same mailbox again does not
-- duplicate the events already in step.
CREATE TABLE calendar_google_account (
    id                  UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id     UUID NOT NULL REFERENCES organization(id),
    email               VARCHAR(255) NOT NULL,
    calendar_id         VARCHAR(255) NOT NULL DEFAULT 'primary',
    status              VARCHAR(20) NOT NULL CHECK (status IN ('CONNECTED', 'NEEDS_RECONNECT', 'DISCONNECTED')),
    refresh_token_enc   TEXT,
    sync_token          TEXT,
    last_sync_at        TIMESTAMPTZ,
    last_sync_ok        BOOLEAN,
    last_sync_error     VARCHAR(500),
    connected_by        UUID,
    connected_at        TIMESTAMPTZ,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE UNIQUE INDEX uq_calendar_google_account_org ON calendar_google_account (organization_id);
