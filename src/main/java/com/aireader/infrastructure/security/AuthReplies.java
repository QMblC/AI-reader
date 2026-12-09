package com.aireader.infrastructure.security;

import com.aireader.application.port.AccountException;
import com.aireader.application.service.CacheKeys;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.Base64;
import java.util.Optional;

/** Called under the identity/session transaction lock; raw tokens never enter durable storage. */
@Component
final class AuthReplies {
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final AccountProperties properties;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    AuthReplies(JdbcTemplate jdbc, ObjectMapper mapper, AccountProperties properties, Clock clock) {
        this.jdbc = jdbc; this.mapper = mapper; this.properties = properties; this.clock = clock;
    }

    String key(String operation, String subject, String clientKey) {
        try { java.util.UUID.fromString(clientKey); }
        catch (IllegalArgumentException | NullPointerException ex) { throw new AccountException(400, "IDEMPOTENCY_KEY_REQUIRED"); }
        return CacheKeys.hash(operation, subject, clientKey);
    }

    Optional<AccountSessions.LoginReply> find(String key, String fingerprint) {
        return jdbc.query("""
                SELECT r.fingerprint, r.encrypted_reply, s.revoked_at, s.expires_at, u.status, u.auth_revocation_pending
                FROM auth_replies r JOIN guest_sessions s ON s.id = r.session_id
                JOIN users u ON u.id = s.user_id WHERE r.operation_key = ? AND r.expires_at > ?
                """, (rs, row) -> {
            if (!fingerprint.equals(rs.getString("fingerprint"))) throw new AccountException(409, "IDEMPOTENCY_CONFLICT");
            if (rs.getTimestamp("revoked_at") != null || !rs.getTimestamp("expires_at").toInstant().isAfter(clock.instant())
                    || !"ACTIVE".equals(rs.getString("status")) || rs.getBoolean("auth_revocation_pending")) {
                throw new AccountException(401, "SESSION_REVOKED");
            }
            try { return mapper.readValue(crypt(Cipher.DECRYPT_MODE, key, rs.getBytes("encrypted_reply")), AccountSessions.LoginReply.class); }
            catch (java.io.IOException ex) { throw new IllegalStateException("Cannot read authentication reply"); }
        }, key, Timestamp.from(clock.instant())).stream().findFirst();
    }

    void save(String key, String fingerprint, AccountSessions.LoginReply reply) {
        try {
            jdbc.update("""
                    INSERT INTO auth_replies(operation_key, fingerprint, session_id, encrypted_reply, expires_at)
                    VALUES (?, ?, ?, ?, ?) ON CONFLICT(operation_key) DO UPDATE
                    SET fingerprint = EXCLUDED.fingerprint, session_id = EXCLUDED.session_id,
                        encrypted_reply = EXCLUDED.encrypted_reply, expires_at = EXCLUDED.expires_at
                    """, key, fingerprint, reply.sessionId(), crypt(Cipher.ENCRYPT_MODE, key, mapper.writeValueAsBytes(reply)),
                    Timestamp.from(clock.instant().plusSeconds(120)));
        } catch (java.io.IOException ex) { throw new IllegalStateException("Cannot save authentication reply"); }
    }

    private byte[] crypt(int mode, String aad, byte[] input) {
        try {
            byte[] nonce = new byte[12];
            byte[] body = input;
            if (mode == Cipher.ENCRYPT_MODE) random.nextBytes(nonce);
            else {
                if (input.length < 28) throw new IllegalStateException("Invalid authentication reply");
                var buffer = ByteBuffer.wrap(input); buffer.get(nonce);
                body = new byte[buffer.remaining()]; buffer.get(body);
            }
            var cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(mode, new SecretKeySpec(Base64.getDecoder().decode(properties.replyEncryptionKey()), "AES"),
                    new GCMParameterSpec(128, nonce));
            cipher.updateAAD(aad.getBytes(StandardCharsets.UTF_8));
            byte[] result = cipher.doFinal(body);
            return mode == Cipher.ENCRYPT_MODE ? ByteBuffer.allocate(12 + result.length).put(nonce).put(result).array() : result;
        } catch (GeneralSecurityException ex) { throw new IllegalStateException("Authentication reply encryption failed"); }
    }
}
