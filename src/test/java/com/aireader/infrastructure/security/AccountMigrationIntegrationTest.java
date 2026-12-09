package com.aireader.infrastructure.security;

import com.aireader.application.service.CacheKeys;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfEnvironmentVariable(named = "AI_READER_POSTGRES_TEST_URL", matches = ".+")
class AccountMigrationIntegrationTest {
    @Test void upgradesExistingGuestWithoutChangingItsTokensScopeOrExpiry() {
        String schema = "auth_upgrade_" + UUID.randomUUID().toString().replace("-", "");
        String url = System.getenv("AI_READER_POSTGRES_TEST_URL");
        String user = System.getenv("AI_READER_POSTGRES_TEST_USERNAME");
        String password = System.getenv("AI_READER_POSTGRES_TEST_PASSWORD");
        var root = new JdbcTemplate(new DriverManagerDataSource(url, user, password));
        root.execute("CREATE SCHEMA " + schema);
        try {
            String scopedUrl = url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema;
            var jdbc = new JdbcTemplate(new DriverManagerDataSource(scopedUrl, user, password));
            Flyway.configure().dataSource(scopedUrl, user, password).defaultSchema(schema).schemas(schema).target("2").load().migrate();
            UUID session = UUID.randomUUID();
            Instant expiry = Instant.now().plusSeconds(3600);
            String refreshHash = CacheKeys.hash("existing-refresh");
            String accessHash = CacheKeys.hash("existing-access");
            jdbc.update("INSERT INTO guest_sessions VALUES (?, ?, ?, ?)", session, "1:1234:android:ab", refreshHash, Timestamp.from(expiry));
            jdbc.update("INSERT INTO guest_access_tokens VALUES (?, ?, ?)", accessHash, session, Timestamp.from(expiry));
            Flyway.configure().dataSource(scopedUrl, user, password).defaultSchema(schema).schemas(schema).load().migrate();
            assertThat(jdbc.queryForObject("SELECT cache_scope FROM guest_sessions", String.class)).isEqualTo(CacheKeys.hash("guest", session.toString()));
            assertThat(jdbc.queryForObject("SELECT refresh_token_hash FROM guest_sessions", String.class)).isEqualTo(refreshHash);
            assertThat(jdbc.queryForObject("SELECT token_hash FROM guest_access_tokens", String.class)).isEqualTo(accessHash);
            assertThat(jdbc.queryForObject("SELECT user_id IS NULL AND revoked_at IS NULL FROM guest_sessions", Boolean.class)).isTrue();
            assertThat(jdbc.queryForObject("SELECT expires_at FROM guest_sessions", Timestamp.class).toInstant().getEpochSecond()).isEqualTo(expiry.getEpochSecond());
        } finally {
            // Only the randomly generated schema created by this test, never the configured/public schema.
            root.execute("DROP SCHEMA " + schema + " CASCADE");
        }
    }
}
