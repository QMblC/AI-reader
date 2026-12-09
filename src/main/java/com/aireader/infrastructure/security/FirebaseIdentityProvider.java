package com.aireader.infrastructure.security;

import com.aireader.application.port.AccountException;
import com.aireader.application.port.IdentityProvider;
import com.google.auth.oauth2.GoogleCredentials;
import com.google.firebase.FirebaseApp;
import com.google.firebase.FirebaseOptions;
import com.google.firebase.auth.AuthErrorCode;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseAuthException;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/** Lazily initializes ADC; a disabled guest-only deployment does not need Admin credentials. */
final class FirebaseIdentityProvider implements IdentityProvider, AutoCloseable {
    private final AccountProperties properties;
    private final Clock clock;
    private FirebaseApp app;

    FirebaseIdentityProvider(AccountProperties properties, Clock clock) {
        this.properties = properties;
        this.clock = clock;
    }

    private synchronized FirebaseAuth auth() {
        if (!properties.enabled()) throw new AccountException(503, "ACCOUNTS_DISABLED");
        if (app == null) {
            try {
                app = FirebaseApp.initializeApp(FirebaseOptions.builder()
                        .setCredentials(credentials())
                        .setProjectId(properties.firebaseProjectId())
                        .setConnectTimeout(2000).setReadTimeout(3000).build(), "ai-reader-auth");
            } catch (IOException | IllegalArgumentException ex) {
                throw new AccountException(503, "IDENTITY_PROVIDER_UNAVAILABLE");
            }
        }
        return FirebaseAuth.getInstance(app);
    }

    private GoogleCredentials credentials() throws IOException {
        if (properties.credentialsFile() == null || properties.credentialsFile().isBlank()) {
            return GoogleCredentials.getApplicationDefault();
        }
        try (var stream = Files.newInputStream(Path.of(properties.credentialsFile()))) {
            return GoogleCredentials.fromStream(stream);
        }
    }

    @Override public Identity verify(String token) {
        try {
            var decoded = auth().verifyIdToken(token, true);
            Object firebase = decoded.getClaims().get("firebase");
            if (!(firebase instanceof Map<?, ?> claims) || !"password".equals(claims.get("sign_in_provider"))) {
                throw new AccountException(401, "IDENTITY_PROVIDER_NOT_ALLOWED");
            }
            Object value = decoded.getClaims().get("auth_time");
            if (!(value instanceof Number seconds)) throw new AccountException(401, "IDENTITY_TOKEN_INVALID");
            Instant authenticated = Instant.ofEpochSecond(seconds.longValue());
            if (authenticated.isAfter(clock.instant())) throw new AccountException(401, "IDENTITY_TOKEN_INVALID");
            return new Identity("https://securetoken.google.com/" + properties.firebaseProjectId(),
                    decoded.getUid(), decoded.getEmail(), decoded.isEmailVerified(), authenticated);
        } catch (FirebaseAuthException ex) {
            throw failure(ex);
        }
    }

    @Override public void checkSession(String subject, Instant authenticatedAt) {
        try {
            var user = auth().getUser(subject);
            if (user.isDisabled() || authenticatedAt.toEpochMilli() < user.getTokensValidAfterTimestamp()) {
                throw new AccountException(401, "IDENTITY_TOKEN_INVALID");
            }
        } catch (FirebaseAuthException ex) { throw failure(ex); }
    }

    @Override public void revokeSessions(String subject) {
        try { auth().revokeRefreshTokens(subject); }
        catch (FirebaseAuthException ex) {
            if (ex.getAuthErrorCode() != AuthErrorCode.USER_NOT_FOUND) throw failure(ex);
        }
    }

    @Override public void deleteUser(String subject) {
        try { auth().deleteUser(subject); }
        catch (FirebaseAuthException ex) {
            if (ex.getAuthErrorCode() != AuthErrorCode.USER_NOT_FOUND) throw failure(ex);
        }
    }

    private static AccountException failure(FirebaseAuthException ex) {
        AuthErrorCode code = ex.getAuthErrorCode();
        if (code == AuthErrorCode.INVALID_ID_TOKEN || code == AuthErrorCode.EXPIRED_ID_TOKEN
                || code == AuthErrorCode.REVOKED_ID_TOKEN || code == AuthErrorCode.USER_DISABLED
                || code == AuthErrorCode.USER_NOT_FOUND) {
            return new AccountException(401, "IDENTITY_TOKEN_INVALID");
        }
        return new AccountException(503, "IDENTITY_PROVIDER_UNAVAILABLE");
    }

    @Override public synchronized void close() { if (app != null) app.delete(); }
}
