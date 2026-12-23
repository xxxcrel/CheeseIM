package com.cheeseocean.im.postdesk.interceptor;

import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.postdesk.auth.AccessTokenSessionResolver;
import com.cheeseocean.im.postdesk.filter.ApiRateLimitProperties;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * @author xxxcrel
 */
class ApiUserRateLimitInterceptorTest {

    @SuppressWarnings("unchecked")
    @Test
    void enforcesPerUserQuotaIndependentlyOfIp() throws Exception {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        Clock fixedClock = Clock.fixed(Instant.ofEpochMilli(120_000L), ZoneOffset.UTC);
        ApiUserRateLimitInterceptor interceptor = new ApiUserRateLimitInterceptor(
                redisTemplate, fixedClock, properties(true, 2L, 60L, 1_000L));

        when(redisTemplate.execute(any(RedisScript.class), anyList(), any()))
                .thenReturn(1L, 2L, 3L);

        SessionPrincipal principal = new SessionPrincipal();
        principal.setUserId("u-42");

        for (int i = 1; i <= 2; i++) {
            MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/conversations");
            req.setAttribute(AccessTokenSessionResolver.REQUEST_PRINCIPAL_ATTRIBUTE, principal);
            MockHttpServletResponse resp = new MockHttpServletResponse();
            assertTrue(interceptor.preHandle(req, resp, new Object()));
            assertEquals(200, resp.getStatus());
        }

        MockHttpServletRequest overReq = new MockHttpServletRequest("GET", "/api/conversations");
        overReq.addHeader("X-Request-Id", "req-rl-user");
        overReq.setAttribute(AccessTokenSessionResolver.REQUEST_PRINCIPAL_ATTRIBUTE, principal);
        MockHttpServletResponse overResp = new MockHttpServletResponse();
        assertFalse(interceptor.preHandle(overReq, overResp, new Object()));
        assertEquals(429, overResp.getStatus());
        assertEquals("60", overResp.getHeader("Retry-After"));
        JsonNode json = new ObjectMapper().readTree(overResp.getContentAsString());
        assertEquals(ErrorCode.RATE_LIMITED.getCode(), json.get("code").asInt());
        assertEquals("Too many requests. Please try again later.", json.get("message").asText());
        assertEquals("req-rl-user", json.get("requestId").asText());
    }

    @Test
    void skipsPublicRequestWithoutPrincipal() throws Exception {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ApiUserRateLimitInterceptor interceptor = new ApiUserRateLimitInterceptor(
                redisTemplate, Clock.systemUTC(), properties(true, 1L, 60L, 1_000L));

        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/auth/login");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        assertTrue(interceptor.preHandle(req, resp, new Object()));
    }

    private static ApiRateLimitProperties properties(
            boolean enabled,
            long userRequestsPerWindow,
            long windowSeconds,
            long failOpenRetryMillis) {
        ApiRateLimitProperties props = new ApiRateLimitProperties();
        props.setEnabled(enabled);
        props.setUserRequestsPerWindow(userRequestsPerWindow);
        props.setWindowSeconds(windowSeconds);
        props.setFailOpenRetryMillis(failOpenRetryMillis);
        return props;
    }
}
