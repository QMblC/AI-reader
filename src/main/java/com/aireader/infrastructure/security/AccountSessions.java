package com.aireader.infrastructure.security;

import com.aireader.application.port.AccountException;
import com.aireader.application.port.IdentityProvider;
import com.aireader.application.service.CacheKeys;
import com.aireader.domain.ReaderPrincipal;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

@Service
public class AccountSessions {
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final AccountProperties properties;
    private final IdentityProvider identities;
    private final RequestQuotas quotas;
    private final AuthReplies replies;
    private final TransactionTemplate tx;

    AccountSessions(JdbcTemplate jdbc, Clock clock, AccountProperties properties, IdentityProvider identities,
            RequestQuotas quotas, AuthReplies replies, PlatformTransactionManager transactions) {
        this.jdbc = jdbc; this.clock = clock; this.properties = properties; this.identities = identities;
        this.quotas = quotas; this.replies = replies; this.tx = new TransactionTemplate(transactions);
    }

    public LoginReply login(String appId, String idToken, String deviceLabel, String idempotencyKey) {
        limit();
        var identity = identities.verify(idToken);
        String subject = CacheKeys.hash(appId, identity.issuer(), identity.subject());
        String key = replies.key("login", subject, idempotencyKey);
        String fingerprint = CacheKeys.hash(deviceLabel == null ? "" : deviceLabel);
        return tx.execute(status -> {
            lockIdentity(identity);
            var existing = replies.find(key, fingerprint);
            if (existing.isPresent()) return existing.get();
            UUID userId = user(identity);
            UUID sessionId = UUID.randomUUID();
            Instant expires = clock.instant().plus(properties.sessionTtl());
            jdbc.update("""
                    INSERT INTO guest_sessions(id, app_id, refresh_token_hash, expires_at, user_id,
                        device_label, provider_auth_time, cache_scope) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """, sessionId, appId, CacheKeys.hash(SessionTokens.generate()), Timestamp.from(expires), userId,
                    deviceLabel, Timestamp.from(identity.authenticatedAt()), CacheKeys.hash("guest", sessionId.toString()));
            var reply = issue(sessionId, userId, expires);
            replies.save(key, fingerprint, reply);
            return reply;
        });
    }

    public LoginReply link(String appId, String authorization, String idToken, String deviceLabel, String idempotencyKey) {
        limit();
        String token = requiredToken(authorization);
        var identity = identities.verify(idToken);
        String key = replies.key("link", CacheKeys.hash(appId, identity.issuer(), identity.subject()), idempotencyKey);
        String fingerprint = CacheKeys.hash(token, deviceLabel == null ? "" : deviceLabel);
        return tx.execute(status -> {
            lockIdentity(identity);
            var existing = replies.find(key, fingerprint);
            if (existing.isPresent()) return existing.get();
            // Lock the user first in the same order as account lifecycle operations.
            UUID userId = user(identity);
            var sessions = jdbc.query("""
                    SELECT s.id, s.user_id, s.expires_at, s.cache_scope FROM guest_sessions s
                    JOIN guest_access_tokens a ON a.session_id = s.id
                    WHERE a.token_hash = ? AND s.app_id = ? AND a.expires_at > ?
                        AND s.expires_at > ? AND s.revoked_at IS NULL FOR UPDATE OF s
                    """, (rs, row) -> new LinkedSession(rs.getObject("id", UUID.class), rs.getObject("user_id", UUID.class),
                    rs.getTimestamp("expires_at").toInstant(), rs.getString("cache_scope")),
                    CacheKeys.hash(token), appId, now(), now());
            if (sessions.isEmpty()) throw new AccountException(401, "ACCESS_INVALID");
            var session = sessions.getFirst();
            if (session.userId() != null) throw new AccountException(409, "SESSION_ALREADY_LINKED");
            transferUsage(session.scope(), userId);
            jdbc.update("UPDATE guest_sessions SET user_id = ?, device_label = ?, provider_auth_time = ? WHERE id = ?",
                    userId, deviceLabel, Timestamp.from(identity.authenticatedAt()), session.id());
            jdbc.update("DELETE FROM guest_access_tokens WHERE session_id = ?", session.id());
            var reply = issue(session.id(), userId, session.expiresAt());
            replies.save(key, fingerprint, reply);
            return reply;
        });
    }

    public LoginReply refresh(String appId, String authorization, String idempotencyKey) {
        limit();
        String token = requiredToken(authorization);
        String hash = CacheKeys.hash(token);
        String key = replies.key("refresh", appId, idempotencyKey);
        // Network check before acquiring a database row lock. Revalidate session state in the transaction.
        var credentials = jdbc.query("""
                SELECT i.subject, s.provider_auth_time FROM account_refresh_tokens r
                JOIN guest_sessions s ON s.id = r.session_id JOIN auth_identities i ON i.user_id = s.user_id
                WHERE r.token_hash = ? AND s.app_id = ? AND s.revoked_at IS NULL AND s.expires_at > ?
                """, (rs, row) -> new ProviderSession(rs.getString(1), rs.getTimestamp(2).toInstant()), hash, appId, now());
        if (credentials.isEmpty()) throw new AccountException(401, "REFRESH_INVALID");
        try { identities.checkSession(credentials.getFirst().subject(), credentials.getFirst().authenticatedAt()); }
        catch (AccountException ex) {
            if (ex.status() == 401) jdbc.update("""
                    UPDATE guest_sessions SET revoked_at = ? WHERE user_id = (
                        SELECT user_id FROM guest_sessions WHERE id = (SELECT session_id FROM account_refresh_tokens WHERE token_hash = ?))
                    """, now(), hash);
            throw ex;
        }
        LoginReply reply = tx.execute(status -> {
            var sessions = jdbc.query("""
                    SELECT s.id, s.user_id, s.expires_at, r.used_at, s.revoked_at, u.status, u.auth_revocation_pending
                    FROM account_refresh_tokens r JOIN guest_sessions s ON s.id = r.session_id
                    JOIN users u ON u.id = s.user_id WHERE r.token_hash = ? AND s.app_id = ? FOR UPDATE OF s
                    """, (rs, row) -> new RefreshSession(rs.getObject("id", UUID.class), rs.getObject("user_id", UUID.class),
                    rs.getTimestamp("expires_at").toInstant(), rs.getTimestamp("used_at") != null,
                    rs.getTimestamp("revoked_at") != null, rs.getString("status"), rs.getBoolean("auth_revocation_pending")), hash, appId);
            if (sessions.isEmpty()) throw new AccountException(401, "REFRESH_INVALID");
            var session = sessions.getFirst();
            if (session.revoked() || !session.expiresAt().isAfter(clock.instant())) throw new AccountException(401, "SESSION_REVOKED");
            active(session.status(), session.pending());
            var existing = replies.find(key, hash);
            if (existing.isPresent()) return existing.get();
            if (session.used()) {
                jdbc.update("UPDATE guest_sessions SET revoked_at = ? WHERE id = ?", now(), session.id());
                // Return rather than throw so the revocation is committed.
                return null;
            }
            quotas.reserve("account-refresh", session.id().toString(), clock.instant(), ChronoUnit.MINUTES,
                    properties.requestsPerMinute(), "AUTH_RATE_LIMIT");
            jdbc.update("UPDATE account_refresh_tokens SET used_at = ? WHERE token_hash = ?", now(), hash);
            var result = issue(session.id(), session.userId(), session.expiresAt());
            replies.save(key, hash, result);
            return result;
        });
        if (reply == null) throw new AccountException(401, "REFRESH_REUSED");
        return reply;
    }

    public void logout(String appId, String authorization) {
        limit();
        String token = SessionTokens.bearer(authorization);
        if (token == null) return;
        String hash = CacheKeys.hash(token);
        jdbc.update("""
                UPDATE guest_sessions SET revoked_at = ? WHERE app_id = ? AND id IN (
                    SELECT session_id FROM guest_access_tokens WHERE token_hash = ?
                    UNION SELECT session_id FROM account_refresh_tokens WHERE token_hash = ?
                    UNION SELECT id FROM guest_sessions WHERE refresh_token_hash = ?)
                """, now(), appId, hash, hash, hash);
    }

    public Profile me(ReaderPrincipal principal) { return profile(requireAccount(principal)); }

    public Profile updateName(ReaderPrincipal principal, String name) {
        UUID userId = requireAccount(principal);
        jdbc.update("UPDATE users SET display_name = ?, updated_at = ? WHERE id = ? AND status = 'ACTIVE'",
                name == null ? null : name.strip(), now(), userId);
        return profile(userId);
    }

    public Settings updateSettings(ReaderPrincipal principal, String theme, String language, long revision) {
        UUID userId = requireAccount(principal);
        int changed = jdbc.update("""
                UPDATE user_settings SET theme = ?, ui_language = ?, revision = revision + 1, updated_at = ?
                WHERE user_id = ? AND revision = ?
                """, theme, language, now(), userId, revision);
        if (changed == 0) throw new AccountException(409, "SETTINGS_CONFLICT");
        return profile(userId).settings();
    }

    public void lifecycle(ReaderPrincipal principal, String idToken, boolean delete) {
        limit();
        UUID userId = requireAccount(principal);
        var identity = identities.verify(idToken);
        if (identity.authenticatedAt().isBefore(clock.instant().minusSeconds(300))) {
            throw new AccountException(401, "RECENT_LOGIN_REQUIRED");
        }
        tx.executeWithoutResult(status -> {
            lockIdentity(identity);
            var owners = jdbc.query("SELECT user_id FROM auth_identities WHERE issuer = ? AND subject = ?",
                    (rs, row) -> rs.getObject(1, UUID.class), identity.issuer(), identity.subject());
            if (owners.isEmpty() || !userId.equals(owners.getFirst())) throw new AccountException(403, "IDENTITY_MISMATCH");
            jdbc.query("SELECT status, auth_revocation_pending FROM users WHERE id = ? FOR UPDATE", rs -> {
                active(rs.getString(1), rs.getBoolean(2));
            }, userId);
            jdbc.update("""
                    UPDATE users SET status = ?, auth_revocation_pending = true, auth_valid_after = ?, updated_at = ? WHERE id = ?
                    """, delete ? "DELETING" : "ACTIVE", now(), now(), userId);
            jdbc.update("UPDATE guest_sessions SET revoked_at = ? WHERE user_id = ?", now(), userId);
            if (delete) jdbc.update("INSERT INTO deleted_identities VALUES (?) ON CONFLICT DO NOTHING",
                    CacheKeys.hash(identity.issuer(), identity.subject()));
            jdbc.update("""
                    INSERT INTO account_jobs(user_id, kind, next_attempt_at) VALUES (?, ?, ?)
                    ON CONFLICT(user_id) DO UPDATE SET kind = EXCLUDED.kind, next_attempt_at = EXCLUDED.next_attempt_at
                    """, userId, delete ? "DELETE" : "REVOKE", now());
        });
    }

    private UUID user(IdentityProvider.Identity identity) {
        if (Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM deleted_identities WHERE identity_hash = ?)",
                Boolean.class, CacheKeys.hash(identity.issuer(), identity.subject())))) throw new AccountException(403, "ACCOUNT_DELETED");
        var ids = jdbc.query("SELECT user_id FROM auth_identities WHERE issuer = ? AND subject = ?",
                (rs, row) -> rs.getObject(1, UUID.class), identity.issuer(), identity.subject());
        UUID id;
        if (ids.isEmpty()) {
            id = UUID.randomUUID();
            jdbc.update("INSERT INTO users(id, created_at, updated_at) VALUES (?, ?, ?)", id, now(), now());
            jdbc.update("INSERT INTO auth_identities VALUES (?, ?, ?, ?, ?, ?)", id, identity.issuer(), identity.subject(),
                    identity.email(), identity.emailVerified(), now());
            jdbc.update("INSERT INTO user_settings(user_id, updated_at) VALUES (?, ?)", id, now());
        } else {
            id = ids.getFirst();
            jdbc.query("SELECT status, auth_revocation_pending, auth_valid_after FROM users WHERE id = ? FOR UPDATE", rs -> {
                active(rs.getString(1), rs.getBoolean(2));
                var validAfter = rs.getTimestamp(3);
                if (validAfter != null && !identity.authenticatedAt().isAfter(validAfter.toInstant())) {
                    throw new AccountException(401, "RECENT_LOGIN_REQUIRED");
                }
            }, id);
            jdbc.update("UPDATE auth_identities SET email = ?, email_verified = ?, last_login_at = ? WHERE issuer = ? AND subject = ?",
                    identity.email(), identity.emailVerified(), now(), identity.issuer(), identity.subject());
        }
        return id;
    }

    private void transferUsage(String scope, UUID userId) {
        // The guest session is locked; quota reservation takes the same lock before deciding its owner.
        jdbc.update("""
                INSERT INTO api_usage(operation, subject, window_end, used)
                SELECT operation, ?, window_end, used FROM api_usage
                WHERE subject = ? AND operation IN ('analysis', 'illustration') AND window_end > ?
                ON CONFLICT(operation, subject, window_end) DO UPDATE SET used = api_usage.used + EXCLUDED.used
                """, CacheKeys.hash("user", userId.toString()), scope, now());
    }

    private LoginReply issue(UUID sessionId, UUID userId, Instant expires) {
        String refresh = SessionTokens.generate();
        String access = SessionTokens.generate();
        Instant accessExpires = clock.instant().plus(properties.accessTtl());
        if (accessExpires.isAfter(expires)) accessExpires = expires;
        String hash = CacheKeys.hash(refresh);
        jdbc.update("UPDATE guest_sessions SET refresh_token_hash = ? WHERE id = ?", hash, sessionId);
        jdbc.update("INSERT INTO account_refresh_tokens(token_hash, session_id) VALUES (?, ?)", hash, sessionId);
        jdbc.update("INSERT INTO guest_access_tokens(token_hash, session_id, expires_at) VALUES (?, ?, ?)",
                CacheKeys.hash(access), sessionId, Timestamp.from(accessExpires));
        return new LoginReply("Bearer", access, accessExpires, refresh, expires, sessionId, profile(userId));
    }

    private Profile profile(UUID userId) {
        return jdbc.query("""
                SELECT u.id, u.display_name, u.status, u.auth_revocation_pending, i.email, i.email_verified,
                    s.theme, s.ui_language, s.revision FROM users u
                JOIN auth_identities i ON i.user_id = u.id JOIN user_settings s ON s.user_id = u.id WHERE u.id = ?
                """, (rs, row) -> {
            active(rs.getString("status"), rs.getBoolean("auth_revocation_pending"));
            return new Profile(rs.getObject("id", UUID.class), rs.getString("display_name"), rs.getString("email"),
                    rs.getBoolean("email_verified"), new Settings(rs.getString("theme"), rs.getString("ui_language"), rs.getLong("revision")));
        }, userId).stream().findFirst().orElseThrow(() -> new AccountException(401, "SESSION_REVOKED"));
    }

    private UUID requireAccount(ReaderPrincipal principal) {
        if (principal == null || principal.userId() == null) throw new AccountException(403, "ACCOUNT_REQUIRED");
        return principal.userId();
    }

    private void lockIdentity(IdentityProvider.Identity identity) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", rs -> { },
                CacheKeys.hash(identity.issuer(), identity.subject()));
    }

    private void limit() {
        if (!properties.enabled()) throw new AccountException(503, "ACCOUNTS_DISABLED");
        quotas.reserve("account-auth", RequestQuotas.GLOBAL, clock.instant(), ChronoUnit.MINUTES,
                properties.requestsPerMinute(), "AUTH_RATE_LIMIT");
    }

    private static String requiredToken(String authorization) {
        String token = SessionTokens.bearer(authorization);
        if (token == null) throw new AccountException(401, "REFRESH_OR_ACCESS_REQUIRED");
        return token;
    }

    static void active(String status, boolean pending) {
        if (!"ACTIVE".equals(status)) throw new AccountException(403, "ACCOUNT_BLOCKED");
        if (pending) throw new AccountException(503, "ACCOUNT_ACTION_PENDING");
    }

    private Timestamp now() { return Timestamp.from(clock.instant()); }
    private record LinkedSession(UUID id, UUID userId, Instant expiresAt, String scope) { }
    private record ProviderSession(String subject, Instant authenticatedAt) { }
    private record RefreshSession(UUID id, UUID userId, Instant expiresAt, boolean used, boolean revoked, String status, boolean pending) { }
    public record Settings(String theme, String uiLanguage, long revision) { }
    public record Profile(UUID id, String displayName, String email, boolean emailVerified, Settings settings) { }
    public record LoginReply(String tokenType, String accessToken, Instant accessExpiresAt, String refreshToken,
            Instant sessionExpiresAt, UUID sessionId, Profile user) { }
}
