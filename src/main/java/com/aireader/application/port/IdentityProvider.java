package com.aireader.application.port;

import java.time.Instant;

public interface IdentityProvider {
    Identity verify(String idToken);
    void checkSession(String subject, Instant authenticatedAt);
    void revokeSessions(String subject);
    void deleteUser(String subject);

    record Identity(String issuer, String subject, String email, boolean emailVerified, Instant authenticatedAt) { }
}
