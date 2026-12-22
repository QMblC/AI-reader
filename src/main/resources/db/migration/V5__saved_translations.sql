CREATE TABLE saved_translations (
    id uuid PRIMARY KEY,
    user_id uuid NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    book_id uuid, source_book_id uuid,
    book_snapshot jsonb,
    selected_text varchar(2000), context varchar(12000),
    translation varchar(12000), explanation varchar(24000),
    target_language varchar(8), locator jsonb,
    fingerprint varchar(64), origin varchar(16),
    revision bigint NOT NULL CHECK (revision > 0),
    created_at timestamptz NOT NULL, updated_at timestamptz NOT NULL, deleted_at timestamptz,
    FOREIGN KEY (user_id, book_id) REFERENCES library_books(user_id, id),
    UNIQUE (user_id, id),
    CHECK (deleted_at IS NOT NULL OR (
        length(trim(selected_text)) > 0 AND selected_text IS NOT NULL
        AND context IS NOT NULL AND length(trim(context)) > 0
        AND translation IS NOT NULL AND length(trim(translation)) > 0
        AND explanation IS NOT NULL AND length(trim(explanation)) > 0
        AND target_language = 'ru' AND target_language IS NOT NULL
        AND fingerprint IS NOT NULL AND origin IN ('CLIENT_SNAPSHOT', 'GUEST_IMPORT') AND origin IS NOT NULL))
);
CREATE UNIQUE INDEX saved_translations_dedup ON saved_translations(user_id, fingerprint) WHERE deleted_at IS NULL;
CREATE INDEX saved_translations_recent ON saved_translations(user_id, created_at DESC, id) WHERE deleted_at IS NULL;
CREATE INDEX saved_translations_book ON saved_translations(user_id, book_id, created_at DESC, id) WHERE deleted_at IS NULL;
