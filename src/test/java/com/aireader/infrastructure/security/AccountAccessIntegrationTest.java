package com.aireader.infrastructure.security;

import com.aireader.application.port.AccountException;
import com.aireader.application.port.IdentityProvider;
import com.aireader.application.service.CacheKeys;
import com.aireader.domain.AnalysisResult;
import com.aireader.infrastructure.storage.PostgresAnalysisCache;
import com.aireader.infrastructure.storage.PostgresIllustrationRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@EnabledIfEnvironmentVariable(named = "AI_READER_POSTGRES_TEST_URL", matches = ".+")
@SpringBootTest(properties = {
        "app.mobile-access.firebase-project-number=1234", "app.mobile-access.firebase-app-ids=1:1234:android:ab,1:1234:ios:cd",
        "app.accounts.enabled=true", "app.accounts.firebase-project-id=demo-project",
        "app.accounts.reply-encryption-key=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
        "app.accounts.requests-per-minute=10000", "app.accounts.analyses-per-day=2",
        "app.mobile-access.guest-analyses-per-day=2", "app.mobile-access.session-creations-per-minute=1000",
        "app.mobile-access.total-analyses-per-day=1000", "app.rate-limit.requests-per-minute=1000",
        "app.accounts.maintenance-interval=1h", "cache.cleanup-interval=1h", "yandex.enabled=false",
        "illustration.enabled=false"
})
@AutoConfigureMockMvc
@Import(MobileAccessIntegrationTest.LocalAppCheck.class)
class AccountAccessIntegrationTest {
    private static final Instant NOW = Instant.parse("2026-11-11T10:00:30Z");
    private static final String APP = "1:1234:android:ab";
    private static final String ISSUER = "https://securetoken.google.com/demo-project";
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired RSAKey signingKey;
    @Autowired AccountSessions sessions;
    @Autowired AccountMaintenance maintenance;
    @Autowired GuestSessions guests;
    @Autowired PostgresAnalysisCache analyses;
    @Autowired PostgresIllustrationRepository illustrations;
    @MockitoBean IdentityProvider identities;
    private String appCheck;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> System.getenv("AI_READER_POSTGRES_TEST_URL"));
        registry.add("spring.datasource.username", () -> System.getenv("AI_READER_POSTGRES_TEST_USERNAME"));
        registry.add("spring.datasource.password", () -> System.getenv("AI_READER_POSTGRES_TEST_PASSWORD"));
    }

    @BeforeEach void reset() throws Exception {
        jdbc.execute("TRUNCATE users, guest_sessions, guest_access_tokens, deleted_identities, api_usage, analysis_cache, illustration_jobs CASCADE");
        when(identities.verify("alice")).thenReturn(identity("alice", false));
        when(identities.verify("bob")).thenReturn(identity("bob", false));
        when(identities.verify("invalid")).thenThrow(new AccountException(401, "IDENTITY_TOKEN_INVALID"));
        appCheck = appToken(APP);
    }

    @Test void linksGuestWithoutEmailVerificationAndKeepsResultsAndQuotaAcrossDevices() throws Exception {
        JsonNode guest = json(send(post("/api/v1/guest-sessions"), null).andExpect(status().isCreated()));
        String oldAccess = guest.path("accessToken").asText();
        String oldRefresh = guest.path("refreshToken").asText();
        analyse(oldAccess, "castle").andExpect(status().isOk());
        String key = key();
        JsonNode linked = json(send(body(post("/api/v1/account/link"), "{\"idToken\":\"alice\",\"deviceLabel\":\"Android\"}")
                .header("Idempotency-Key", key), oldAccess).andExpect(status().isOk()));
        String access = linked.path("accessToken").asText();
        assertThat(linked.path("user").path("emailVerified").asBoolean()).isFalse();
        assertThat(linked.path("sessionExpiresAt").asText()).isEqualTo(guest.path("sessionExpiresAt").asText());
        send(get("/api/v1/me"), oldAccess).andExpect(status().isUnauthorized());
        send(post("/api/v1/guest-sessions/refresh"), oldRefresh).andExpect(status().isUnauthorized());
        send(post("/api/v1/guest-sessions/refresh"), linked.path("refreshToken").asText()).andExpect(status().isUnauthorized());
        analyse(access, "castle").andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM analysis_cache", Integer.class)).isEqualTo(1);
        JsonNode retry = json(send(body(post("/api/v1/account/link"), "{\"idToken\":\"alice\",\"deviceLabel\":\"Android\"}")
                .header("Idempotency-Key", key), oldAccess).andExpect(status().isOk()));
        assertThat(retry).isEqualTo(linked);
        JsonNode phone = login("alice");
        assertThat(phone.path("user").path("id")).isEqualTo(linked.path("user").path("id"));
        assertThat(phone.path("sessionId")).isNotEqualTo(linked.path("sessionId"));
        analyse(phone.path("accessToken").asText(), "bridge").andExpect(status().isOk());
        analyse(access, "river").andExpect(status().isTooManyRequests()).andExpect(jsonPath("$.code").value("USER_QUOTA_EXCEEDED"));
        assertThat(jdbc.queryForObject("SELECT sum(used) FROM api_usage WHERE operation='analysis' AND subject='*'", Integer.class)).isEqualTo(2);
        send(body(post("/api/v1/account/link"), "{\"idToken\":\"bob\"}").header("Idempotency-Key", key()), access)
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("SESSION_ALREADY_LINKED"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM users", Integer.class)).isEqualTo(1);
    }

    @Test void rotatesRefreshRecoversLostReplyAndCommitsRevocationOnReplay() throws Exception {
        JsonNode login = login("alice");
        String oldRefresh = login.path("refreshToken").asText();
        String key = key();
        JsonNode refreshed = json(send(post("/api/v1/sessions/refresh").header("Idempotency-Key", key), oldRefresh)
                .andExpect(status().isOk()));
        assertThat(refreshed.path("refreshToken").asText()).isNotEqualTo(oldRefresh);
        assertThat(json(send(post("/api/v1/sessions/refresh").header("Idempotency-Key", key), oldRefresh)
                .andExpect(status().isOk()))).isEqualTo(refreshed);
        send(post("/api/v1/sessions/refresh").header("Idempotency-Key", key()), oldRefresh)
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("REFRESH_REUSED"));
        send(get("/api/v1/me"), refreshed.path("accessToken").asText()).andExpect(status().isUnauthorized());
        send(post("/api/v1/sessions/refresh").header("Idempotency-Key", key()), refreshed.path("refreshToken").asText())
                .andExpect(status().isUnauthorized());
        assertThat(jdbc.queryForObject("SELECT revoked_at IS NOT NULL FROM guest_sessions", Boolean.class)).isTrue();
        byte[] encrypted = jdbc.queryForObject("SELECT encrypted_reply FROM auth_replies LIMIT 1", byte[].class);
        assertThat(new String(encrypted, java.nio.charset.StandardCharsets.UTF_8)).doesNotContain(oldRefresh, login.path("accessToken").asText());
    }

    @Test void concurrentLoginCreatesOneUserAndIdempotentLoginCreatesOneSession() throws Exception {
        try (var executor = Executors.newFixedThreadPool(6)) {
            List<Callable<AccountSessions.LoginReply>> tasks = java.util.stream.IntStream.range(0, 6)
                    .mapToObj(i -> (Callable<AccountSessions.LoginReply>) () -> sessions.login(APP, "alice", "phone", key())).toList();
            var results = executor.invokeAll(tasks);
            var user = results.getFirst().get().user().id();
            for (var result : results) assertThat(result.get().user().id()).isEqualTo(user);
            String same = key();
            List<Callable<AccountSessions.LoginReply>> repeated = java.util.stream.IntStream.range(0, 6)
                    .mapToObj(i -> (Callable<AccountSessions.LoginReply>) () -> sessions.login(APP, "alice", "phone", same)).toList();
            var replies = executor.invokeAll(repeated);
            var first = replies.getFirst().get();
            for (var result : replies) assertThat(result.get()).isEqualTo(first);
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM users", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM guest_sessions", Integer.class)).isEqualTo(7);
    }

    @Test void simultaneousRefreshRetriesRotateOnlyOnce() throws Exception {
        JsonNode account = login("alice");
        String refresh = "Bearer " + account.path("refreshToken").asText();
        String operationKey = key();
        try (var executor = Executors.newFixedThreadPool(6)) {
            List<Callable<AccountSessions.LoginReply>> tasks = java.util.stream.IntStream.range(0, 6)
                    .mapToObj(i -> (Callable<AccountSessions.LoginReply>) () -> sessions.refresh(APP, refresh, operationKey)).toList();
            var results = executor.invokeAll(tasks);
            var first = results.getFirst().get();
            for (var result : results) assertThat(result.get()).isEqualTo(first);
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM account_refresh_tokens", Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM account_refresh_tokens WHERE used_at IS NOT NULL", Integer.class)).isEqualTo(1);
    }

    @Test void validatesCredentialsSettingsAndIdempotencyParameters() throws Exception {
        JsonNode guest = json(send(post("/api/v1/guest-sessions"), null).andExpect(status().isCreated()));
        send(get("/api/v1/me"), guest.path("accessToken").asText()).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("ACCOUNT_REQUIRED"));
        send(body(post("/api/v1/sessions/login"), "{\"idToken\":\"invalid\"}").header("Idempotency-Key", key()), null)
                .andExpect(status().isUnauthorized());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM users", Integer.class)).isZero();
        String operationKey = key();
        JsonNode account = json(send(body(post("/api/v1/sessions/login"), "{\"idToken\":\"alice\"}")
                .header("Idempotency-Key", operationKey), null).andExpect(status().isOk()));
        send(body(post("/api/v1/sessions/login"), "{\"idToken\":\"alice\",\"deviceLabel\":\"different\"}")
                .header("Idempotency-Key", operationKey), null).andExpect(status().isConflict());
        send(body(post("/api/v1/sessions/login"), "{\"idToken\":\"alice\"}"), null).andExpect(status().isBadRequest());
        String access = account.path("accessToken").asText();
        send(get("/api/v1/me"), account.path("refreshToken").asText()).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + access)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/me").header("X-Firebase-AppCheck", appToken("1:1234:ios:cd"))
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + access)).andExpect(status().isUnauthorized());
        send(body(patch("/api/v1/me"), "{\"displayName\":\"Reader\"}"), access).andExpect(status().isOk()).andExpect(jsonPath("$.displayName").value("Reader"));
        String settings = "{\"theme\":\"DARK\",\"uiLanguage\":\"ru\",\"revision\":0}";
        send(body(patch("/api/v1/me/settings"), settings), access).andExpect(status().isOk()).andExpect(jsonPath("$.revision").value(1));
        send(body(patch("/api/v1/me/settings"), settings), access).andExpect(status().isConflict());
        send(body(patch("/api/v1/me"), "{\"email\":\"attacker@example.com\"}"), access).andExpect(status().isBadRequest());
        jdbc.update("UPDATE users SET status = 'BLOCKED'");
        send(get("/api/v1/me"), access).andExpect(status().isUnauthorized());
        send(body(post("/api/v1/sessions/login"), "{\"idToken\":\"alice\"}").header("Idempotency-Key", key()), null).andExpect(status().isForbidden());
    }

    @Test void logoutAcceptsExpiredAccessAndDoesNotAffectOtherDevice() throws Exception {
        JsonNode first = login("alice");
        JsonNode second = login("alice");
        jdbc.update("UPDATE guest_access_tokens SET expires_at = ? WHERE token_hash = ?", java.sql.Timestamp.from(NOW.minusSeconds(1)),
                CacheKeys.hash(first.path("accessToken").asText()));
        guests.cleanExpired();
        send(delete("/api/v1/sessions/current"), first.path("accessToken").asText()).andExpect(status().isNoContent());
        send(post("/api/v1/sessions/refresh").header("Idempotency-Key", key()), first.path("refreshToken").asText()).andExpect(status().isUnauthorized());
        send(get("/api/v1/me"), second.path("accessToken").asText()).andExpect(status().isOk());
    }

    @Test void providerOutagePreservesSessionButRevocationStopsAllDevices() throws Exception {
        JsonNode first = login("alice");
        JsonNode second = login("alice");
        doThrow(new AccountException(503, "IDENTITY_PROVIDER_UNAVAILABLE")).when(identities).checkSession(anyString(), any());
        send(post("/api/v1/sessions/refresh").header("Idempotency-Key", key()), first.path("refreshToken").asText()).andExpect(status().isServiceUnavailable());
        send(get("/api/v1/me"), first.path("accessToken").asText()).andExpect(status().isOk());
        doThrow(new AccountException(401, "IDENTITY_TOKEN_INVALID")).when(identities).checkSession(anyString(), any());
        send(post("/api/v1/sessions/refresh").header("Idempotency-Key", key()), first.path("refreshToken").asText()).andExpect(status().isUnauthorized());
        send(get("/api/v1/me"), second.path("accessToken").asText()).andExpect(status().isUnauthorized());
    }

    @Test void deletionRetriesAndDoesNotRecreateAccountOrInFlightResults() throws Exception {
        JsonNode account = login("alice");
        String access = account.path("accessToken").asText();
        analyse(access, "castle").andExpect(status().isOk());
        String scope = jdbc.queryForObject("SELECT cache_scope FROM guest_sessions", String.class);
        doThrow(new AccountException(503, "IDENTITY_PROVIDER_UNAVAILABLE")).when(identities).deleteUser("alice");
        send(body(delete("/api/v1/me"), "{\"idToken\":\"alice\"}"), access).andExpect(status().isAccepted());
        send(get("/api/v1/me"), access).andExpect(status().isUnauthorized());
        maintenance.run();
        assertThat(jdbc.queryForObject("SELECT status FROM users", String.class)).isEqualTo("DELETING");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM account_jobs", Integer.class)).isEqualTo(1);
        doNothing().when(identities).deleteUser("alice");
        jdbc.update("UPDATE account_jobs SET next_attempt_at = ?", java.sql.Timestamp.from(NOW));
        maintenance.run();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM users", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM analysis_cache", Integer.class)).isZero();
        analyses.save("late-result", new AnalysisResult("late", "late"), NOW, NOW.plusSeconds(60), scope);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM analysis_cache", Integer.class)).isZero();
        assertThat(illustrations.publishReady(UUID.randomUUID(), "image/png")).isFalse();
        send(body(post("/api/v1/sessions/login"), "{\"idToken\":\"alice\"}").header("Idempotency-Key", key()), null)
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("ACCOUNT_DELETED"));
    }

    @Test void revokeAllRequiresRecentIdentityAndRejectsPreviouslyVerifiedLogin() throws Exception {
        JsonNode first = login("alice");
        JsonNode second = login("alice");
        when(identities.verify("old")).thenReturn(new IdentityProvider.Identity(ISSUER, "alice", "a@example.com", false, NOW.minusSeconds(600)));
        send(body(post("/api/v1/sessions/revoke-all"), "{\"idToken\":\"old\"}"), first.path("accessToken").asText())
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("RECENT_LOGIN_REQUIRED"));
        send(body(post("/api/v1/sessions/revoke-all"), "{\"idToken\":\"alice\"}"), first.path("accessToken").asText()).andExpect(status().isAccepted());
        send(get("/api/v1/me"), second.path("accessToken").asText()).andExpect(status().isUnauthorized());
        maintenance.run();
        verify(identities).revokeSessions("alice");
        send(body(post("/api/v1/sessions/login"), "{\"idToken\":\"alice\"}").header("Idempotency-Key", key()), null)
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("RECENT_LOGIN_REQUIRED"));
    }

    @Test void deletionCannotBeCancelledByAnAlreadyAuthenticatedRevokeRequest() throws Exception {
        JsonNode account = login("alice");
        UUID user = UUID.fromString(account.path("user").path("id").asText());
        UUID session = UUID.fromString(account.path("sessionId").asText());
        var principal = new com.aireader.domain.ReaderPrincipal(user, session, APP, CacheKeys.hash("guest", session.toString()));
        sessions.lifecycle(principal, "alice", true);
        assertThatThrownBy(() -> sessions.lifecycle(principal, "alice", false)).isInstanceOf(AccountException.class);
        assertThat(jdbc.queryForObject("SELECT status FROM users", String.class)).isEqualTo("DELETING");
        assertThat(jdbc.queryForObject("SELECT kind FROM account_jobs", String.class)).isEqualTo("DELETE");
    }

    @Test void openApiDescribesLoginAndRefreshWithCorrectCredentials() throws Exception {
        JsonNode api = mapper.readTree(mvc.perform(get("/v3/api-docs")).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
        JsonNode login = api.path("paths").path("/api/v1/sessions/login").path("post");
        assertThat(login.path("security").get(0).has("appCheck")).isTrue();
        assertThat(login.path("security").get(0).has("guestToken")).isFalse();
        assertThat(login.path("parameters").toString()).contains("Idempotency-Key");
        JsonNode refresh = api.path("paths").path("/api/v1/sessions/refresh").path("post");
        assertThat(refresh.path("security").get(0).has("guestToken")).isTrue();
    }

    private IdentityProvider.Identity identity(String uid, boolean verified) {
        return new IdentityProvider.Identity(ISSUER, uid, uid + "@example.com", verified, NOW.minusSeconds(10));
    }
    private JsonNode login(String uid) throws Exception {
        return json(send(body(post("/api/v1/sessions/login"), "{\"idToken\":\"" + uid + "\"}")
                .header("Idempotency-Key", key()), null).andExpect(status().isOk()));
    }
    private ResultActions analyse(String access, String text) throws Exception {
        return send(body(post("/api/v1/analyses"), "{\"selectedText\":\"" + text + "\",\"context\":\"old castle\"}"), access);
    }
    private MockHttpServletRequestBuilder body(MockHttpServletRequestBuilder request, String value) {
        return request.contentType(MediaType.APPLICATION_JSON).content(value);
    }
    private ResultActions send(MockHttpServletRequestBuilder request, String token) throws Exception {
        request.header("X-Firebase-AppCheck", appCheck);
        if (token != null) request.header(HttpHeaders.AUTHORIZATION, "Bearer " + token);
        return mvc.perform(request);
    }
    private JsonNode json(ResultActions result) throws Exception { return mapper.readTree(result.andReturn().getResponse().getContentAsByteArray()); }
    private static String key() { return UUID.randomUUID().toString(); }
    private String appToken(String app) throws Exception {
        var claims = new JWTClaimsSet.Builder().issuer("https://firebaseappcheck.googleapis.com/1234")
                .audience("projects/1234").subject(app).issueTime(Date.from(NOW.minusSeconds(60)))
                .expirationTime(Date.from(NOW.plusSeconds(3600))).build();
        var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).type(JOSEObjectType.JWT).keyID(signingKey.getKeyID()).build(), claims);
        jwt.sign(new RSASSASigner(signingKey));
        return jwt.serialize();
    }
}
