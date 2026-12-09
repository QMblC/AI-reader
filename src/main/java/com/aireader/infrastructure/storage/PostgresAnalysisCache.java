package com.aireader.infrastructure.storage;

import com.aireader.application.port.AnalysisCache;
import com.aireader.domain.AnalysisResult;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;

@Repository
public class PostgresAnalysisCache implements AnalysisCache {
    private final JdbcTemplate jdbc;
    public PostgresAnalysisCache(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public Optional<AnalysisResult> find(String key, Instant now) {
        return jdbc.query("SELECT translation, explanation FROM analysis_cache WHERE cache_key = ? AND expires_at > ?",
                (rs, row) -> new AnalysisResult(rs.getString(1), rs.getString(2)), key, Timestamp.from(now))
                .stream().findFirst();
    }

    public void save(String key, AnalysisResult result, Instant createdAt, Instant expiresAt) {
        jdbc.update("""
                INSERT INTO analysis_cache(cache_key, translation, explanation, created_at, expires_at) VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (cache_key) DO UPDATE SET translation = EXCLUDED.translation,
                explanation = EXCLUDED.explanation, created_at = EXCLUDED.created_at, expires_at = EXCLUDED.expires_at
                """, key, result.translation(), result.explanation(), Timestamp.from(createdAt), Timestamp.from(expiresAt));
    }

    @org.springframework.transaction.annotation.Transactional
    public void save(String key, AnalysisResult result, Instant createdAt, Instant expiresAt, String scope) {
        // Synchronizes with link/revoke/delete and does not recreate data after account deletion.
        var active = jdbc.query("""
                SELECT s.cache_scope FROM guest_sessions s LEFT JOIN users u ON u.id = s.user_id
                WHERE s.cache_scope = ? AND s.revoked_at IS NULL
                    AND (s.user_id IS NULL OR (u.status = 'ACTIVE' AND NOT u.auth_revocation_pending)) FOR UPDATE OF s
                """, (rs, row) -> rs.getString(1), scope);
        if (active.isEmpty()) return;
        jdbc.update("""
                INSERT INTO analysis_cache(cache_key, translation, explanation, created_at, expires_at, owner_scope)
                VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT(cache_key) DO UPDATE
                SET translation = EXCLUDED.translation, explanation = EXCLUDED.explanation,
                    created_at = EXCLUDED.created_at, expires_at = EXCLUDED.expires_at, owner_scope = EXCLUDED.owner_scope
                """, key, result.translation(), result.explanation(), Timestamp.from(createdAt), Timestamp.from(expiresAt), scope);
    }

    public void deleteExpired(Instant now) {
        jdbc.update("DELETE FROM analysis_cache WHERE expires_at <= ?", Timestamp.from(now));
    }
}
