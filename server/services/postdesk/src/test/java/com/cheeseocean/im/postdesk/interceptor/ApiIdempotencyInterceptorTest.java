package com.cheeseocean.im.postdesk.interceptor;

import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.postdesk.auth.AccessTokenSessionResolver;
import com.cheeseocean.im.postdesk.filter.ApiIdempotencyProperties;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import com.cheeseocean.im.common.core.store.idempotency.IdempotencyStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.method.HandlerMethod;

import java.lang.reflect.Method;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * @author xxxcrel
 */
class ApiIdempotencyInterceptorTest {

    @Test
    void releasesKeyWhenServerReturns5xxOrThrowsException() throws Exception {
        AccessTokenSessionResolver resolver = mock(AccessTokenSessionResolver.class);
        IdempotencyStore store = mock(IdempotencyStore.class);
        SessionPrincipal principal = new SessionPrincipal();
        principal.setUserId("u1");
        when(resolver.resolve(any(MockHttpServletRequest.class))).thenReturn(principal);
        when(store.putIfAbsent(anyString(), any(Duration.class))).thenReturn(true);

        ApiIdempotencyInterceptor interceptor = new ApiIdempotencyInterceptor(resolver, store, properties(true, 300L));
        HandlerMethod handler = dummyWriteHandler();

        MockHttpServletRequest req500 = new MockHttpServletRequest("POST", "/api/im/conversations");
        req500.addHeader("Idempotency-Key", "req-500");
        MockHttpServletResponse resp500 = new MockHttpServletResponse();
        assertTrue(interceptor.preHandle(req500, resp500, handler));
        resp500.setStatus(500);
        interceptor.afterCompletion(req500, resp500, handler, null);

        verify(store).release(anyString());

        IdempotencyStore storeEx = mock(IdempotencyStore.class);
        when(storeEx.putIfAbsent(anyString(), any(Duration.class))).thenReturn(true);
        ApiIdempotencyInterceptor interceptorEx = new ApiIdempotencyInterceptor(resolver, storeEx, properties(true, 300L));
        MockHttpServletRequest reqEx = new MockHttpServletRequest("POST", "/api/im/conversations");
        reqEx.addHeader("Idempotency-Key", "req-ex");
        MockHttpServletResponse respEx = new MockHttpServletResponse();
        assertTrue(interceptorEx.preHandle(reqEx, respEx, handler));
        interceptorEx.afterCompletion(reqEx, respEx, handler, new IllegalStateException("boom"));

        verify(storeEx).release(anyString());
    }

    @Test
    void retainsKeyOn2xxAndRejectsDuplicateRequestWith409() throws Exception {
        AccessTokenSessionResolver resolver = mock(AccessTokenSessionResolver.class);
        IdempotencyStore store = mock(IdempotencyStore.class);
        SessionPrincipal principal = new SessionPrincipal();
        principal.setUserId("u1");
        when(resolver.resolve(any(MockHttpServletRequest.class))).thenReturn(principal);
        when(store.putIfAbsent(anyString(), any(Duration.class))).thenReturn(true, false);

        ApiIdempotencyInterceptor interceptor = new ApiIdempotencyInterceptor(resolver, store, properties(true, 300L));
        HandlerMethod handler = dummyWriteHandler();

        MockHttpServletRequest firstReq = new MockHttpServletRequest("POST", "/api/im/conversations");
        firstReq.addHeader("Idempotency-Key", "req-ok");
        MockHttpServletResponse firstResp = new MockHttpServletResponse();
        assertTrue(interceptor.preHandle(firstReq, firstResp, handler));
        firstResp.setStatus(200);
        interceptor.afterCompletion(firstReq, firstResp, handler, null);
        verify(store, never()).release(anyString());

        MockHttpServletRequest dupReq = new MockHttpServletRequest("POST", "/api/im/conversations");
        dupReq.addHeader("Idempotency-Key", "req-ok");
        dupReq.addHeader("X-Request-Id", "req-idem-409");
        MockHttpServletResponse dupResp = new MockHttpServletResponse();
        assertFalse(interceptor.preHandle(dupReq, dupResp, handler));
        assertEquals(409, dupResp.getStatus());
        JsonNode json = new ObjectMapper().readTree(dupResp.getContentAsString());
        assertEquals(ErrorCode.REQUEST_ALREADY_SUBMITTED.getCode(), json.get("code").asInt());
        assertEquals("Request has already been submitted.", json.get("message").asText());
        assertEquals("req-idem-409", json.get("requestId").asText());
    }

    private static ApiIdempotencyProperties properties(boolean enabled, long ttlSeconds) {
        ApiIdempotencyProperties props = new ApiIdempotencyProperties();
        props.setEnabled(enabled);
        props.setTtlSeconds(ttlSeconds);
        return props;
    }

    private static HandlerMethod dummyWriteHandler() throws NoSuchMethodException {
        DummyController controller = new DummyController();
        Method method = DummyController.class.getDeclaredMethod("write", SessionPrincipal.class);
        return new HandlerMethod(controller, method);
    }

    private static final class DummyController {
        @SuppressWarnings("unused")
        void write(SessionPrincipal principal) {
        }
    }
}
