-- Data import: one row per imported file, and one row per record it created so an import can be removed again.
-- Additive only: two new tables.

CREATE TABLE data_import (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id UUID NOT NULL REFERENCES organization(id),
    -- What the file held: COMPANIES, CONTACTS, PRODUCTS, TASKS or EVENTS.
    entity          VARCHAR(30) NOT NULL,
    file_name       VARCHAR(255) NOT NULL,
    -- Data lines of the file (the title line and empty lines are not counted).
    total_rows      INT NOT NULL DEFAULT 0,
    created_count   INT NOT NULL DEFAULT 0,
    duplicate_count INT NOT NULL DEFAULT 0,
    error_count     INT NOT NULL DEFAULT 0,
    -- The lines left out, as a CSV with the reason in a last column. NULL when every line went in.
    error_file      BYTEA,
    -- DONE, or UNDONE once its records were removed.
    status          VARCHAR(10) NOT NULL DEFAULT 'DONE' CHECK (status IN ('DONE', 'UNDONE')),
    undone_at       TIMESTAMPTZ,
    undone_by       UUID,
    -- Of the records created: how many the undo removed, and how many it kept because something else uses them.
    removed_count   INT NOT NULL DEFAULT 0,
    kept_count      INT NOT NULL DEFAULT 0,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_by      UUID
);

CREATE INDEX idx_data_import_org ON data_import (organization_id, created_at DESC);

CREATE TABLE data_import_record (
    import_id  UUID NOT NULL REFERENCES data_import(id) ON DELETE CASCADE,
    entity_id  UUID NOT NULL,
    -- Line of the file the record came from (the title line is line 1).
    row_number INT NOT NULL,
    removed    BOOLEAN NOT NULL DEFAULT FALSE,
    PRIMARY KEY (import_id, entity_id)
);
