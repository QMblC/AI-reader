CREATE TABLE library_sync_state (
    user_id uuid PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    last_sequence bigint NOT NULL DEFAULT 0,
    retained_after bigint NOT NULL DEFAULT 0
);
CREATE TABLE library_changes (
    user_id uuid NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    sequence bigint NOT NULL,
    entity_type varchar(24) NOT NULL,
    entity_id uuid NOT NULL, entity_revision bigint NOT NULL,
    operation varchar(8) NOT NULL CHECK (operation IN ('UPSERT', 'DELETE')),
    payload jsonb NOT NULL, created_at timestamptz NOT NULL,
    PRIMARY KEY (user_id, sequence)
);
CREATE INDEX library_changes_expiry ON library_changes(created_at);
CREATE TABLE library_operations (
    user_id uuid NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    operation_id uuid NOT NULL, fingerprint varchar(64) NOT NULL,
    response_status integer NOT NULL, response_body jsonb,
    expires_at timestamptz NOT NULL,
    PRIMARY KEY (user_id, operation_id)
);
CREATE INDEX library_operations_expiry ON library_operations(expires_at);
CREATE TABLE library_sync_snapshots (
    id uuid PRIMARY KEY,
    user_id uuid NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    high_watermark bigint NOT NULL, payload jsonb NOT NULL, expires_at timestamptz NOT NULL
);
CREATE INDEX library_snapshots_expiry ON library_sync_snapshots(expires_at);
CREATE TABLE library_entity_tombstones (
    user_id uuid NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    entity_type varchar(24) NOT NULL, entity_id uuid NOT NULL, entity_revision bigint NOT NULL,
    deleted_at timestamptz NOT NULL,
    PRIMARY KEY (user_id, entity_type, entity_id)
);
