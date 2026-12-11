package com.cheeseocean.im.apiserver.auth;

import com.cheeseocean.im.apiserver.exception.ApiAuthenticationException;
import com.cheeseocean.im.apiserver.exception.ApiAuthorizationException;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 验证 /api/server/** 同端口 S2S 鉴权拦截器：未配置即拒绝、双密钥轮换与可选 CIDR 白名单。
 *
 * @author xxxcrel
 */
class ServerApiAuthInterceptorTest {

    @Test
    void shouldFailClosedWhenSecretNotConfigured() {
        ServerApiProperties props = new ServerApiProperties();
        ServerApiAuthInterceptor interceptor = new ServerApiAuthInterceptor(props);
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/server/tokens");
        req.addHeader(ServerApiAuthInterceptor.HEADER_SERVER_SECRET, "any-secret");

        assertThrows(ApiAuthorizationException.class,
                () -> interceptor.preHandle(req, new MockHttpServletResponse(), new Object()));
    }

    @Test
    void shouldAcceptCurrentAndPreviousSecretAndEnforceCidrAllowlist() {
        ServerApiProperties props = new ServerApiProperties();
        props.setSecret("new-server-secret-123456");
        props.setPreviousSecret("old-server-secret-123456");
        props.setAllowedIps("127.0.0.1,10.0.0.0/8,192.168.0.0/16");
        ServerApiAuthInterceptor interceptor = new ServerApiAuthInterceptor(props);

        MockHttpServletRequest okNew = new MockHttpServletRequest("POST", "/api/server/tokens");
        okNew.setRemoteAddr("10.12.34.56");
        okNew.addHeader(ServerApiAuthInterceptor.HEADER_SERVER_SECRET, "new-server-secret-123456");
        assertTrue(interceptor.preHandle(okNew, new MockHttpServletResponse(), new Object()));

        MockHttpServletRequest okOld = new MockHttpServletRequest("POST", "/api/server/tokens");
        okOld.setRemoteAddr("127.0.0.1");
        okOld.addHeader(ServerApiAuthInterceptor.HEADER_SERVER_SECRET, "old-server-secret-123456");
        assertTrue(interceptor.preHandle(okOld, new MockHttpServletResponse(), new Object()));

        MockHttpServletRequest badIp = new MockHttpServletRequest("POST", "/api/server/tokens");
        badIp.setRemoteAddr("8.8.8.8");
        badIp.addHeader(ServerApiAuthInterceptor.HEADER_SERVER_SECRET, "new-server-secret-123456");
        assertThrows(ApiAuthorizationException.class,
                () -> interceptor.preHandle(badIp, new MockHttpServletResponse(), new Object()));

        MockHttpServletRequest badSecret = new MockHttpServletRequest("POST", "/api/server/tokens");
        badSecret.setRemoteAddr("192.168.1.5");
        badSecret.addHeader(ServerApiAuthInterceptor.HEADER_SERVER_SECRET, "wrong");
        assertThrows(ApiAuthenticationException.class,
                () -> interceptor.preHandle(badSecret, new MockHttpServletResponse(), new Object()));
    }
}
