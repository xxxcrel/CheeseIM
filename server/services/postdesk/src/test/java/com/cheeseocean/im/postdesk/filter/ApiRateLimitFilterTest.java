package com.cheeseocean.im.postdesk.filter;

import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.core.auth.ImTokenService;
import com.cheeseocean.im.common.core.constants.RedisKeys;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * @author xxxcrel
 */
class ApiRateLimitFilterTest {

    @SuppressWarnings("unchecked")
    @Test
    void appliesHigherLimitForBearerRequestsAndRejectsWith429() throws Exception {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        Clock clock = Clock.fixed(Instant.ofEpochMilli(120_000L), ZoneOffset.UTC);
        ApiRateLimitFilter filter = new ApiRateLimitFilter(
                redisTemplate, clock, null, properties(true, 1L, 3L, 60L, 0, 1_000L));

        when(redisTemplate.execute(any(RedisScript.class), anyList(), any())).thenReturn(2L, 2L);

        MockHttpServletRequest bearerReq = new MockHttpServletRequest("GET", "/api/conversations");
        bearerReq.addHeader("Authorization", "Bearer tok");
        MockHttpServletResponse bearerResp = new MockHttpServletResponse();
        filter.doFilter(bearerReq, bearerResp, new MockFilterChain());
        assertEquals(200, bearerResp.getStatus());

        MockHttpServletRequest anonReq = new MockHttpServletRequest("POST", "/api/auth/login");
        anonReq.addHeader("X-Request-Id", "req-rl-ip");
        MockHttpServletResponse anonResp = new MockHttpServletResponse();
        filter.doFilter(anonReq, anonResp, new MockFilterChain());
        assertEquals(429, anonResp.getStatus());
        assertEquals("60", anonResp.getHeader("Retry-After"));
        JsonNode json = new ObjectMapper().readTree(anonResp.getContentAsString());
        assertEquals(ErrorCode.RATE_LIMITED.getCode(), json.get("code").asInt());
        assertEquals("Too many requests. Please try again later.", json.get("message").asText());
        assertEquals("req-rl-ip", json.get("requestId").asText());
    }

    @SuppressWarnings("unchecked")
    @Test
    void failsOpenAndShortCircuitsDuringRedisOutage() throws Exception {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        Clock clock = Clock.fixed(Instant.ofEpochMilli(120_000L), ZoneOffset.UTC);
        ApiRateLimitFilter filter = new ApiRateLimitFilter(
                redisTemplate, clock, null, properties(true, 1L, 1L, 60L, 0, 1_000L));

        when(redisTemplate.execute(any(RedisScript.class), anyList(), any()))
                .thenThrow(new IllegalStateException("redis down"));

        for (int i = 0; i < 3; i++) {
            MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/conversations");
            MockHttpServletResponse resp = new MockHttpServletResponse();
            filter.doFilter(req, resp, new MockFilterChain());
            assertEquals(200, resp.getStatus());
        }

        verify(redisTemplate, times(1)).execute(any(RedisScript.class), anyList(), any());
    }

    @Test
    void bypassesS2SServerManagementPaths() throws Exception {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        Clock clock = Clock.fixed(Instant.ofEpochMilli(120_000L), ZoneOffset.UTC);
        ApiRateLimitFilter filter = new ApiRateLimitFilter(
                redisTemplate, clock, null, properties(true, 1L, 3L, 60L, 0, 1_000L));

        MockHttpServletRequest s2sReq = new MockHttpServletRequest("POST", "/api/server/messages/send");
        MockHttpServletResponse s2sResp = new MockHttpServletResponse();
        filter.doFilter(s2sReq, s2sResp, new MockFilterChain());

        assertEquals(200, s2sResp.getStatus());
        verify(redisTemplate, times(0)).execute(any(RedisScript.class), anyList(), any());
    }

    @SuppressWarnings("unchecked")
    @Test
    void resolvesClientIpAcrossMultipleXForwardedForHeaders() throws Exception {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        Clock clock = Clock.fixed(Instant.ofEpochMilli(120_000L), ZoneOffset.UTC);
        ApiRateLimitFilter filter = new ApiRateLimitFilter(
                redisTemplate, clock, null, properties(true, 10L, 10L, 60L, 1, 1_000L));
        when(redisTemplate.execute(any(RedisScript.class), anyList(), any())).thenReturn(1L);

        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/conversations");
        req.setRemoteAddr("10.0.0.1");
        req.addHeader("X-Forwarded-For", "1.1.1.1");
        req.addHeader("X-Forwarded-For", "203.0.113.9");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        filter.doFilter(req, resp, new MockFilterChain());

        assertEquals(200, resp.getStatus());
        ArgumentCaptor<List<String>> keysCaptor = ArgumentCaptor.forClass(List.class);
        verify(redisTemplate).execute(any(RedisScript.class), keysCaptor.capture(), any());
        String expectedKey = RedisKeys.apiRateLimit(
                RedisFixedWindowRateLimiter.sha256Hex("203.0.113.9"), 2L);
        assertEquals(expectedKey, keysCaptor.getValue().get(0));
    }

    @SuppressWarnings("unchecked")
    @Test
    void forgedBearerTokenFallsBackToAnonymousIpLimit() throws Exception {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ImTokenService tokenService =
                mock(ImTokenService.class);
        when(tokenService.parseAndVerify("forged")).thenThrow(new IllegalArgumentException("bad sig"));
        Clock clock = Clock.fixed(Instant.ofEpochMilli(120_000L), ZoneOffset.UTC);
        ApiRateLimitFilter filter = new ApiRateLimitFilter(
                redisTemplate, clock, tokenService, properties(true, 1L, 100L, 60L, 0, 1_000L));
        when(redisTemplate.execute(any(RedisScript.class), anyList(), any())).thenReturn(2L);

        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/conversations");
        req.addHeader("Authorization", "Bearer forged");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        filter.doFilter(req, resp, new MockFilterChain());

        assertEquals(429, resp.getStatus());
    }

    private static ApiRateLimitProperties properties(
            boolean enabled,
            long requestsPerWindow,
            long authenticatedIpRequestsPerWindow,
            long windowSeconds,
            int trustedProxyHops,
            long failOpenRetryMillis) {
        ApiRateLimitProperties props = new ApiRateLimitProperties();
        props.setEnabled(enabled);
        props.setRequestsPerWindow(requestsPerWindow);
        props.setAuthenticatedIpRequestsPerWindow(authenticatedIpRequestsPerWindow);
        props.setWindowSeconds(windowSeconds);
        props.setTrustedProxyHops(trustedProxyHops);
        props.setFailOpenRetryMillis(failOpenRetryMillis);
        return props;
    }
}
