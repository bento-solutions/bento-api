-- The assistant's conversations are kept so a restart or a quiet hour does not lose them, and what
-- a model read from a picture or a scanned PDF is kept so each file is transcribed (and paid for) once.

CREATE TABLE voice_assistant_conversation (
    id              UUID PRIMARY KEY,
    organization_id UUID NOT NULL REFERENCES organization(id),
    user_id         UUID NOT NULL,
    -- The messages as sent to the model (a JSON array), kept as text so their bytes never change.
    messages        TEXT NOT NULL,
    -- What the server remembers besides the messages: the pending proposal, what was already sent.
    state           TEXT NOT NULL,
    last_used       TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_voice_assistant_conversation_last_used ON voice_assistant_conversation (last_used);

CREATE TABLE file_text (
    file_id         UUID PRIMARY KEY REFERENCES stored_file(id) ON DELETE CASCADE,
    organization_id UUID NOT NULL REFERENCES organization(id),
    text            TEXT NOT NULL,
    pages           INTEGER NOT NULL DEFAULT 0,
    cut             BOOLEAN NOT NULL DEFAULT FALSE,
    model           VARCHAR(80) NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);
