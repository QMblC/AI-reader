CREATE TABLE library_books (
    id uuid PRIMARY KEY,
    user_id uuid NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    content_sha256 varchar(64) NOT NULL CHECK (content_sha256 ~ '^[0-9a-f]{64}$'),
    format varchar(8) NOT NULL CHECK (format = 'EPUB'),
    title varchar(500), author varchar(300), edition varchar(300),
    is_favorite boolean NOT NULL DEFAULT false,
    revision bigint NOT NULL CHECK (revision > 0),
    created_at timestamptz NOT NULL, updated_at timestamptz NOT NULL,
    last_opened_at timestamptz, deleted_at timestamptz,
    UNIQUE (user_id, id), UNIQUE (user_id, content_sha256),
    CHECK (deleted_at IS NOT NULL OR (title IS NOT NULL AND length(trim(title)) > 0))
);
CREATE INDEX library_books_recent ON library_books(user_id, last_opened_at DESC, id) WHERE deleted_at IS NULL;
CREATE TABLE reading_runs (
    id uuid PRIMARY KEY,
    user_id uuid NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    book_id uuid NOT NULL,
    ordinal integer NOT NULL CHECK (ordinal > 0),
    status varchar(16) NOT NULL CHECK (status IN ('READING', 'FINISHED', 'ABANDONED')),
    origin varchar(16) NOT NULL CHECK (origin IN ('SERVER', 'GUEST_IMPORT')),
    started_at timestamptz NOT NULL, ended_at timestamptz, finished_at timestamptz,
    revision bigint NOT NULL CHECK (revision > 0),
    created_at timestamptz NOT NULL, updated_at timestamptz NOT NULL,
    FOREIGN KEY (user_id, book_id) REFERENCES library_books(user_id, id) ON DELETE CASCADE,
    UNIQUE (user_id, book_id, id), UNIQUE (user_id, book_id, ordinal),
    CHECK ((status = 'READING' AND ended_at IS NULL AND finished_at IS NULL)
        OR (status = 'FINISHED' AND ended_at IS NOT NULL AND finished_at IS NOT NULL AND ended_at = finished_at)
        OR (status = 'ABANDONED' AND ended_at IS NOT NULL AND finished_at IS NULL)),
    CHECK (ended_at IS NULL OR ended_at >= started_at)
);
CREATE UNIQUE INDEX reading_runs_open ON reading_runs(user_id, book_id) WHERE status = 'READING';
CREATE INDEX reading_runs_history ON reading_runs(user_id, finished_at DESC, id) WHERE status = 'FINISHED';
CREATE INDEX reading_runs_book ON reading_runs(user_id, book_id, started_at DESC, id);
CREATE TABLE reading_progress (
    run_id uuid PRIMARY KEY,
    user_id uuid NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    book_id uuid NOT NULL,
    locator jsonb,
    percent numeric(5,2) NOT NULL CHECK (percent BETWEEN 0 AND 100),
    revision bigint NOT NULL CHECK (revision > 0),
    updated_at timestamptz NOT NULL, client_recorded_at timestamptz,
    FOREIGN KEY (user_id, book_id, run_id) REFERENCES reading_runs(user_id, book_id, id) ON DELETE CASCADE
);
