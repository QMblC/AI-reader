package com.aireader.infrastructure.security;

import java.security.SecureRandom;
import java.util.Base64;

final class SessionTokens {
    private static final SecureRandom RANDOM = new SecureRandom();
    private SessionTokens() { }

    static String generate() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static String bearer(String authorization) {
        if (authorization == null || !authorization.regionMatches(true, 0, "Bearer ", 0, 7)) return null;
        String token = authorization.substring(7);
        return token.matches("[A-Za-z0-9_-]{43}") ? token : null;
    }
}
