package com.cheeseocean.im.apiserver.auth;

import com.cheeseocean.im.apiserver.exception.ApiAuthenticationException;
import com.cheeseocean.im.common.api.enums.SessionStatus;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import com.cheeseocean.im.common.api.session.SessionQueryService;
import com.cheeseocean.im.common.core.constants.RedisKeys;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.util.Date;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LocalAccessTokenVerifierTest {

    private static final String SECRET = "test-jwt-secret-key-at-least-32-bytes-long";

    private StringRedisTemplate redisTemplate;
    private ValueOperations<String, String> valueOps;
    private SessionQueryService sessionQueryService;
    private ObjectMapper objectMapper;
    private AccessTokenSessionResolver resolver;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        redisTemplate = mock(StringRedisTemplate.class);
        valueOps = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        sessionQueryService = mock(SessionQueryService.class);
        objectMapper = new ObjectMapper();

        ApiLocalAuthProperties properties = new ApiLocalAuthProperties();
        properties.setEnabled(true);
        properties.setJwtSecret(SECRET);

        ObjectProvider<StringRedisTemplate> redisProvider = mock(ObjectProvider.class);
        when(redisProvider.getIfAvailable()).thenReturn(redisTemplate);
        LocalAccessTokenVerifier verifier = new LocalAccessTokenVerifier(properties, redisProvider, objectMapper);

        ObjectProvider<LocalAccessTokenVerifier> verifierProvider = mock(ObjectProvider.class);
        when(verifierProvider.getIfAvailable()).thenReturn(verifier);
        resolver = new AccessTokenSessionResolver(sessionQueryService, verifierProvider);
    }

    @Test
    void validJwtAndRedisSecuritySessionBypassDubbo() throws Exception {
        String token = signToken("u1", "sid-1", 2L, 60_000L);
        SessionPrincipal stored = activeSession("u1", "sid-1", 2L);

        when(valueOps.get(RedisKeys.userSecurity("u1"))).thenReturn("{\"tokenVersion\":2,\"banned\":false}");
        when(valueOps.get(RedisKeys.userSession("sid-1"))).thenReturn(objectMapper.writeValueAsString(stored));

        SessionPrincipal resolved = resolver.resolve("Bearer " + token);

        assertEquals("u1", resolved.getUserId());
        assertEquals("sid-1", resolved.getSessionId());
        verify(sessionQueryService, never()).getByAccessToken(any());
    }

    @Test
    void bannedOrVersionMismatchRejectedLocallyWithoutDubbo() {
        String token = signToken("u1", "sid-1", 1L, 60_000L);
        when(valueOps.get(RedisKeys.userSecurity("u1"))).thenReturn("{\"tokenVersion\":2,\"banned\":false}");

        assertThrows(ApiAuthenticationException.class, () -> resolver.resolve("Bearer " + token));
        verify(sessionQueryService, never()).getByAccessToken(any());

        when(valueOps.get(RedisKeys.userSecurity("u1"))).thenReturn("{\"tokenVersion\":1,\"banned\":true}");
        assertThrows(ApiAuthenticationException.class, () -> resolver.resolve("Bearer " + token));
        verify(sessionQueryService, never()).getByAccessToken(any());
    }

    @Test
    void revokedSessionRejectedLocallyWithoutDubbo() throws Exception {
        String token = signToken("u1", "sid-1", 1L, 60_000L);
        SessionPrincipal revoked = activeSession("u1", "sid-1", 1L);
        revoked.setStatus(SessionStatus.REVOKED);

        when(valueOps.get(RedisKeys.userSecurity("u1"))).thenReturn("{\"tokenVersion\":1,\"banned\":false}");
        when(valueOps.get(RedisKeys.userSession("sid-1"))).thenReturn(objectMapper.writeValueAsString(revoked));

        assertThrows(ApiAuthenticationException.class, () -> resolver.resolve("Bearer " + token));
        verify(sessionQueryService, never()).getByAccessToken(any());
    }

    @Test
    void coldSecurityCacheFallsBackToDubboFailClosed() {
        String token = signToken("u1", "sid-1", 1L, 60_000L);
        SessionPrincipal remote = activeSession("u1", "sid-1", 1L);
        when(valueOps.get(RedisKeys.userSecurity("u1"))).thenReturn(null);
        when(sessionQueryService.getByAccessToken(token)).thenReturn(remote);

        SessionPrincipal resolved = resolver.resolve("Bearer " + token);

        assertEquals("u1", resolved.getUserId());
        verify(sessionQueryService).getByAccessToken(token);
    }

    @Test
    void staleDeviceGenerationRejectedLocallyWithoutDubbo() throws Exception {
        String token = signToken("u1", "sid-1", 1L, 60_000L);
        SessionPrincipal oldGenSession = activeSession("u1", "sid-1", 1L);
        oldGenSession.setDeviceGeneration(0L);

        when(valueOps.get(RedisKeys.userSecurity("u1"))).thenReturn("{\"tokenVersion\":1,\"banned\":false}");
        when(valueOps.get(RedisKeys.userSession("sid-1"))).thenReturn(objectMapper.writeValueAsString(oldGenSession));
        when(valueOps.get(RedisKeys.deviceRevokeGeneration("u1", "dev-1"))).thenReturn("1");

        assertThrows(ApiAuthenticationException.class, () -> resolver.resolve("Bearer " + token));
        verify(sessionQueryService, never()).getByAccessToken(any());

        SessionPrincipal freshGenSession = activeSession("u1", "sid-1", 1L);
        freshGenSession.setDeviceGeneration(1L);
        when(valueOps.get(RedisKeys.userSession("sid-1"))).thenReturn(objectMapper.writeValueAsString(freshGenSession));

        SessionPrincipal resolved = resolver.resolve("Bearer " + token);
        assertEquals("sid-1", resolved.getSessionId());
        verify(sessionQueryService, never()).getByAccessToken(any());
    }

    private static String signToken(String userId, String sid, long tokenVersion, long ttlMs) {
        SecretKey key = Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8));
        long now = System.currentTimeMillis();
        return Jwts.builder()
                .subject(userId)
                .claim("platformID", 1)
                .claim("sid", sid)
                .claim("did", "dev-1")
                .claim("tokenVersion", tokenVersion)
                .issuedAt(new Date(now))
                .expiration(new Date(now + ttlMs))
                .signWith(key)
                .compact();
    }

    private static SessionPrincipal activeSession(String userId, String sid, long tokenVersion) {
        SessionPrincipal principal = new SessionPrincipal();
        principal.setUserId(userId);
        principal.setSessionId(sid);
        principal.setDeviceId("dev-1");
        principal.setTokenVersion(tokenVersion);
        principal.setStatus(SessionStatus.ACTIVE);
        return principal;
    }
}
