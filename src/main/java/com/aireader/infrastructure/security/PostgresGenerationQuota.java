package com.aireader.infrastructure.security;

import com.aireader.application.port.GenerationQuota;
import com.aireader.application.port.IllustrationRepository;
import com.aireader.domain.Illustration;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.jdbc.core.JdbcTemplate;
import com.aireader.application.port.AccountException;
import com.aireader.application.service.CacheKeys;
import java.util.UUID;

import java.time.Clock;
import java.time.temporal.ChronoUnit;

@Component
public class PostgresGenerationQuota implements GenerationQuota {
    private final RequestQuotas quotas;
    private final MobileAccessProperties properties;
    private final IllustrationRepository illustrations;
    private final Clock clock;
    private final JdbcTemplate jdbc;
    private final AccountProperties accounts;

    PostgresGenerationQuota(RequestQuotas quotas, MobileAccessProperties properties,
            IllustrationRepository illustrations, Clock clock, JdbcTemplate jdbc, AccountProperties accounts) {
        this.quotas = quotas;
        this.properties = properties;
        this.illustrations = illustrations;
        this.clock = clock;
        this.jdbc = jdbc;
        this.accounts = accounts;
    }

    @Override
    @Transactional
    public void reserveAnalysis(String scope) {
        reserve("analysis", scope, properties.guestAnalysesPerDay(), properties.totalAnalysesPerDay());
    }

    @Override
    @Transactional
    public boolean claimIllustration(Illustration job) {
        // Serialize ownership with account/link before claiming the job or reserving quotas.
        var owner = owner(job.scope());
        if (!illustrations.claim(job)) {
            return false;
        }
        reserveFor("illustration", owner, properties.guestIllustrationsPerDay(), accounts.illustrationsPerDay(), properties.totalIllustrationsPerDay());
        return true;
    }

    private void reserve(String operation, String scope, int guestLimit, int totalLimit) {
        reserveFor(operation, owner(scope), guestLimit, accounts.analysesPerDay(), totalLimit);
    }

    private Owner owner(String scope) {
        var owners = jdbc.query("""
                SELECT user_id, revoked_at, expires_at FROM guest_sessions WHERE cache_scope = ? FOR UPDATE
                """, (rs, row) -> {
            if (rs.getTimestamp("revoked_at") != null || !rs.getTimestamp("expires_at").toInstant().isAfter(clock.instant())) {
                throw new AccountException(401, "SESSION_REVOKED");
            }
            UUID user = rs.getObject("user_id", UUID.class);
            return new Owner(user == null ? scope : CacheKeys.hash("user", user.toString()), user != null);
        }, scope);
        if (owners.isEmpty()) throw new AccountException(401, "SESSION_REVOKED");
        // A link may have committed while this statement was waiting on its session row.
        // Read user status in a new statement/snapshot so a newly created owner is visible.
        if (owners.getFirst().account()) jdbc.query("""
                SELECT u.status, u.auth_revocation_pending FROM users u
                JOIN guest_sessions s ON s.user_id = u.id WHERE s.cache_scope = ?
                """, rs -> { AccountSessions.active(rs.getString(1), rs.getBoolean(2)); }, scope);
        return owners.getFirst();
    }

    private void reserveFor(String operation, Owner owner, int guestLimit, int userLimit, int totalLimit) {
        var now = clock.instant();
        quotas.reserve(operation, owner.subject(), now, ChronoUnit.DAYS, owner.account() ? userLimit : guestLimit,
                owner.account() ? "USER_QUOTA_EXCEEDED" : "GUEST_QUOTA_EXCEEDED");
        quotas.reserve(operation, RequestQuotas.GLOBAL, now, ChronoUnit.DAYS, totalLimit, "GENERATION_BUDGET_EXHAUSTED");
    }

    private record Owner(String subject, boolean account) { }
}
