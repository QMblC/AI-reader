CREATE TABLE users (
    id uuid PRIMARY KEY,
    display_name varchar(80),
    status varchar(16) NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'BLOCKED', 'DELETING')),
    auth_valid_after timestamptz,
    auth_revocation_pending boolean NOT NULL DEFAULT false,
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL
);
CREATE TABLE auth_identities (
    user_id uuid NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    issuer text NOT NULL,
    subject varchar(128) NOT NULL,
    email text,
    email_verified boolean NOT NULL,
    last_login_at timestamptz NOT NULL,
    PRIMARY KEY (issuer, subject)
);
CREATE INDEX auth_identities_user ON auth_identities(user_id);
CREATE TABLE user_settings (
    user_id uuid PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    theme varchar(8) NOT NULL DEFAULT 'SYSTEM' CHECK (theme IN ('SYSTEM', 'LIGHT', 'DARK')),
    ui_language varchar(8) NOT NULL DEFAULT 'ru' CHECK (ui_language IN ('ru', 'en')),
    revision bigint NOT NULL DEFAULT 0,
    updated_at timestamptz NOT NULL
);
ALTER TABLE guest_sessions ADD COLUMN user_id uuid REFERENCES users(id) ON DELETE CASCADE;
ALTER TABLE guest_sessions ADD COLUMN device_label varchar(80);
ALTER TABLE guest_sessions ADD COLUMN revoked_at timestamptz;
ALTER TABLE guest_sessions ADD COLUMN provider_auth_time timestamptz;
ALTER TABLE guest_sessions ADD COLUMN cache_scope varchar(64);
-- Exactly CacheKeys.hash("guest", id.toString()): SHA-256 with 4-byte length prefixes.
UPDATE guest_sessions SET cache_scope = encode(sha256(
    int4send(5) || convert_to('guest', 'UTF8') || int4send(36) || convert_to(id::text, 'UTF8')), 'hex');
ALTER TABLE guest_sessions ALTER COLUMN cache_scope SET NOT NULL;
CREATE UNIQUE INDEX guest_sessions_scope ON guest_sessions(cache_scope);
CREATE INDEX guest_sessions_user ON guest_sessions(user_id);
CREATE TABLE account_refresh_tokens (
    token_hash varchar(64) PRIMARY KEY,
    session_id uuid NOT NULL REFERENCES guest_sessions(id) ON DELETE CASCADE,
    used_at timestamptz
);
CREATE INDEX account_refresh_session ON account_refresh_tokens(session_id);
CREATE TABLE auth_replies (
    operation_key varchar(64) PRIMARY KEY,
    fingerprint varchar(64) NOT NULL,
    session_id uuid NOT NULL REFERENCES guest_sessions(id) ON DELETE CASCADE,
    encrypted_reply bytea NOT NULL,
    expires_at timestamptz NOT NULL
);
CREATE INDEX auth_replies_expiry ON auth_replies(expires_at);
CREATE TABLE account_jobs (
    user_id uuid PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    kind varchar(8) NOT NULL CHECK (kind IN ('REVOKE', 'DELETE')),
    next_attempt_at timestamptz NOT NULL,
    attempts integer NOT NULL DEFAULT 0
);
-- Retain only a hash to reject an in-flight login verified before account deletion.
CREATE TABLE deleted_identities (identity_hash varchar(64) PRIMARY KEY);
ALTER TABLE analysis_cache ADD COLUMN owner_scope varchar(64);
CREATE INDEX analysis_cache_owner ON analysis_cache(owner_scope);
