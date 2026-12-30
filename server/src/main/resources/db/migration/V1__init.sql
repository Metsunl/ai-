-- AI-Briefing v1 schema (SQLite), aligned with the final design "数据表" section.
-- Timestamps are ISO-8601 strings with a +08:00 offset; dates are YYYY-MM-DD.
-- payload stores the serialized briefing snapshot JSON; tokens is reserved for LLM token
-- accounting (always NULL in 8.2 because no LLM is called).

-- Automatic briefings keyed by business date + slot (morning / evening).
CREATE TABLE briefings (
    id           INTEGER PRIMARY KEY AUTOINCREMENT,
    date         TEXT NOT NULL,
    slot         TEXT NOT NULL CHECK (slot IN ('morning', 'evening')),
    status       TEXT NOT NULL CHECK (status IN ('generating', 'ready', 'failed')),
    generated_at TEXT,
    payload      TEXT,
    tokens       TEXT,
    last_error   TEXT,
    CONSTRAINT uq_briefings_date_slot UNIQUE (date, slot),
    CONSTRAINT chk_briefings_state CHECK (
        (status = 'ready' AND generated_at IS NOT NULL AND payload IS NOT NULL AND last_error IS NULL)
        OR (status = 'generating' AND last_error IS NULL)
        OR (status = 'failed' AND last_error IS NOT NULL AND length(trim(last_error)) > 0)
    )
);

CREATE INDEX idx_briefings_status_generated
    ON briefings (status, generated_at DESC, id DESC);

-- Generation attempts (manual now; schedule / catchup later).
CREATE TABLE generation_jobs (
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    date        TEXT    NOT NULL,
    slot        TEXT    CHECK (slot IS NULL OR slot IN ('morning', 'evening')),
    trigger     TEXT    NOT NULL CHECK (trigger IN ('schedule', 'catchup', 'manual')),
    status      TEXT    NOT NULL CHECK (status IN ('queued', 'running', 'succeeded', 'failed')),
    created_at  TEXT    NOT NULL,
    finished_at TEXT,
    error       TEXT,
    -- Explicit IS NOT NULL keeps the CHECK false (not NULL) when an automatic job omits slot.
    CONSTRAINT chk_generation_jobs_slot CHECK (
        (trigger = 'manual' AND slot IS NULL)
        OR (trigger IN ('schedule', 'catchup') AND slot IS NOT NULL AND slot IN ('morning', 'evening'))
    ),
    CONSTRAINT chk_generation_jobs_state CHECK (
        (status IN ('queued', 'running') AND finished_at IS NULL AND error IS NULL)
        OR (status = 'succeeded' AND finished_at IS NOT NULL AND error IS NULL)
        OR (status = 'failed' AND finished_at IS NOT NULL AND error IS NOT NULL AND length(trim(error)) > 0)
    )
);

CREATE INDEX idx_generation_jobs_status ON generation_jobs (status);
CREATE INDEX idx_generation_jobs_created ON generation_jobs (created_at DESC, id DESC);

-- Generation lock: at most one queued/running job at any time.
-- Non-active rows evaluate to NULL and do not participate in the unique index.
CREATE UNIQUE INDEX ux_generation_jobs_single_active
    ON generation_jobs ((CASE WHEN status IN ('queued', 'running') THEN 1 ELSE NULL END));

-- Manual refresh versions (no date/slot columns: manual snapshots never occupy a slot).
CREATE TABLE briefing_versions (
    id           INTEGER PRIMARY KEY AUTOINCREMENT,
    job_id       INTEGER REFERENCES generation_jobs (id) ON DELETE SET NULL,
    status       TEXT NOT NULL CHECK (status IN ('generating', 'ready', 'failed')),
    generated_at TEXT,
    payload      TEXT,
    tokens       TEXT,
    last_error   TEXT,
    CONSTRAINT chk_briefing_versions_state CHECK (
        (status = 'ready' AND generated_at IS NOT NULL AND payload IS NOT NULL AND last_error IS NULL)
        OR (status = 'generating' AND last_error IS NULL)
        OR (status = 'failed' AND last_error IS NOT NULL AND length(trim(last_error)) > 0)
    )
);

CREATE INDEX idx_briefing_versions_job ON briefing_versions (job_id);
CREATE INDEX idx_briefing_versions_status_generated
    ON briefing_versions (status, generated_at DESC, id DESC);

-- Local-only todo items.
CREATE TABLE todos (
    id         INTEGER PRIMARY KEY AUTOINCREMENT,
    text       TEXT    NOT NULL CHECK (length(trim(text)) > 0),
    done       INTEGER NOT NULL DEFAULT 0 CHECK (done IN (0, 1)),
    due_date   TEXT,
    created_at TEXT    NOT NULL,
    updated_at TEXT    NOT NULL
);

CREATE INDEX idx_todos_due_date ON todos (due_date);
