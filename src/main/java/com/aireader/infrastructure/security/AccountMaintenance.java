package com.aireader.infrastructure.security;

import com.aireader.application.port.IdentityProvider;
import com.aireader.application.port.ImageStorage;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.util.UUID;

/** Durable, leased retries keep Firebase/network failures out of the account request transaction. */
@Component
public class AccountMaintenance {
    private final JdbcTemplate jdbc;
    private final IdentityProvider identities;
    private final ImageStorage images;
    private final AccountProperties properties;
    private final Clock clock;
    private final TransactionTemplate tx;

    AccountMaintenance(JdbcTemplate jdbc, IdentityProvider identities, ImageStorage images,
            AccountProperties properties, Clock clock, PlatformTransactionManager transactions) {
        this.jdbc = jdbc; this.identities = identities; this.images = images; this.properties = properties;
        this.clock = clock; this.tx = new TransactionTemplate(transactions);
    }

    @Scheduled(fixedDelayString = "${app.accounts.maintenance-interval:30s}", initialDelayString = "${app.accounts.maintenance-interval:30s}")
    public void run() {
        if (!properties.enabled()) return;
        var jobs = tx.execute(status -> {
            var batch = jdbc.query("""
                    SELECT user_id, kind FROM account_jobs WHERE next_attempt_at <= ?
                    ORDER BY next_attempt_at LIMIT 10 FOR UPDATE SKIP LOCKED
                    """, (rs, row) -> new Job(rs.getObject(1, UUID.class), rs.getString(2)), Timestamp.from(clock.instant()));
            for (var job : batch) jdbc.update("UPDATE account_jobs SET next_attempt_at = ?, attempts = attempts + 1 WHERE user_id = ?",
                    Timestamp.from(clock.instant().plusSeconds(120)), job.userId());
            return batch;
        });
        for (var job : jobs) {
            try {
                var subjects = jdbc.query("SELECT subject FROM auth_identities WHERE user_id = ?", (rs, row) -> rs.getString(1), job.userId());
                for (String subject : subjects) {
                    if ("DELETE".equals(job.kind())) identities.deleteUser(subject);
                    else identities.revokeSessions(subject);
                }
                if ("DELETE".equals(job.kind())) deleteData(job.userId());
                else tx.executeWithoutResult(status -> {
                    jdbc.update("UPDATE users SET auth_revocation_pending = false WHERE id = ? AND status = 'ACTIVE'", job.userId());
                    jdbc.update("DELETE FROM account_jobs WHERE user_id = ? AND kind = 'REVOKE'", job.userId());
                });
            } catch (Exception ex) {
                LoggerFactory.getLogger(getClass()).warn("Account maintenance will retry operation={}", job.kind());
            }
        }
    }

    private void deleteData(UUID userId) throws java.io.IOException {
        var files = jdbc.query("""
                SELECT j.id FROM illustration_jobs j JOIN guest_sessions s ON s.cache_scope = j.scope WHERE s.user_id = ?
                """, (rs, row) -> rs.getObject(1, UUID.class), userId);
        for (UUID id : files) images.delete(id);
        tx.executeWithoutResult(status -> {
            jdbc.update("DELETE FROM analysis_cache WHERE owner_scope IN (SELECT cache_scope FROM guest_sessions WHERE user_id = ?)", userId);
            jdbc.update("DELETE FROM illustration_jobs WHERE scope IN (SELECT cache_scope FROM guest_sessions WHERE user_id = ?)", userId);
            jdbc.update("DELETE FROM api_usage WHERE subject IN (SELECT cache_scope FROM guest_sessions WHERE user_id = ?) OR subject = ?",
                    userId, com.aireader.application.service.CacheKeys.hash("user", userId.toString()));
            jdbc.update("DELETE FROM users WHERE id = ? AND status = 'DELETING'", userId);
        });
    }

    private record Job(UUID userId, String kind) { }
}
