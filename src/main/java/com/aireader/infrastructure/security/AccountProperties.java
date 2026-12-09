package com.aireader.infrastructure.security;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.Base64;

@ConfigurationProperties("app.accounts")
public record AccountProperties(boolean enabled, String firebaseProjectId, String credentialsFile, String replyEncryptionKey,
        Duration accessTtl, Duration sessionTtl, int requestsPerMinute, int analysesPerDay, int illustrationsPerDay) {
    public AccountProperties {
        if (accessTtl == null || accessTtl.toSeconds() < 1
                || accessTtl.compareTo(Duration.ofMinutes(15)) > 0
                || sessionTtl == null || sessionTtl.compareTo(accessTtl) <= 0
                || requestsPerMinute < 1 || analysesPerDay < 1 || illustrationsPerDay < 1) {
            throw new IllegalArgumentException("Invalid account TTL or limits");
        }
        if (enabled) {
            if (firebaseProjectId == null || !firebaseProjectId.matches("[a-z][a-z0-9-]{4,28}[a-z0-9]")) {
                throw new IllegalArgumentException("AUTH_FIREBASE_PROJECT_ID is required when accounts are enabled");
            }
            if (replyEncryptionKey == null || Base64.getDecoder().decode(replyEncryptionKey).length != 32) {
                throw new IllegalArgumentException("AUTH_REPLY_ENCRYPTION_KEY must be a base64 encoded 32-byte key");
            }
        }
    }
}
