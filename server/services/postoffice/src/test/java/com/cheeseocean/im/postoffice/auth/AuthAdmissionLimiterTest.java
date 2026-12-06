package com.cheeseocean.im.postoffice.auth;

import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.protocol.ClientEnvelope;
import com.cheeseocean.im.common.api.protocol.ProtoEnvelopeMapper;
import com.cheeseocean.im.common.api.protocol.proto.ProtoAuthRequest;
import com.cheeseocean.im.common.api.session.ConnectionAuthService;
import com.cheeseocean.im.postoffice.connection.ConnectionBindService;
import com.cheeseocean.im.postoffice.connection.UserConnection;
import com.cheeseocean.im.postoffice.handler.AuthMessageHandler;
import com.cheeseocean.im.postoffice.handler.MessageHandler;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * 验证网关 AUTH 重连风暴令牌桶限流语义：超限返回 429 并关闭连接，且不消费远端一次性 ws-ticket。
 */
class AuthAdmissionLimiterTest {

    @Test
    void tokenBucketShouldEnforceBurstAndRefillMonotonically() {
        AtomicLong clock = new AtomicLong(1_000_000_000L);
        AuthAdmissionLimiter limiter = new AuthAdmissionLimiter(10, 2, clock::get);

        assertTrue(limiter.isEnabled());
        assertTrue(limiter.tryAcquire());
        assertTrue(limiter.tryAcquire());
        assertFalse(limiter.tryAcquire(), "突发令牌耗尽后应拒绝");

        // 推进 100ms（10/s -> 补充 1 枚令牌）
        clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(100));
        assertTrue(limiter.tryAcquire());
        assertFalse(limiter.tryAcquire());
    }

    @Test
    void disabledLimiterShouldAlwaysAllow() {
        AuthAdmissionLimiter limiter = new AuthAdmissionLimiter(0, 0, System::nanoTime);
        assertFalse(limiter.isEnabled());
        for (int i = 0; i < 100; i++) {
            assertTrue(limiter.tryAcquire());
        }
    }

    @Test
    void authHandlerShouldReturn429WithoutConsumingTicketWhenRateLimited() {
        ConnectionBindService bindService = mock(ConnectionBindService.class);
        ConnectionAuthService authService = mock(ConnectionAuthService.class);
        AtomicLong clock = new AtomicLong(1_000_000_000L);
        AuthAdmissionLimiter limiter = new AuthAdmissionLimiter(1, 1, clock::get);
        // 预先耗尽唯一令牌
        assertTrue(limiter.tryAcquire());

        AuthMessageHandler handler = new AuthMessageHandler(bindService, limiter);
        ReflectionTestUtils.setField(handler, "connectionAuthService", authService);

        UserConnection connection = new UserConnection();
        connection.setConnectionID("conn-rl-1");
        ClientEnvelope envelope = new ClientEnvelope();
        envelope.setCommand(CommandType.AUTH);
        envelope.setRequestId("auth-rl-1");
        envelope.setBody(ProtoAuthRequest.newBuilder().setTicket("ticket-preserved").build().toByteArray());

        MessageHandler.HandleResult result = handler.handle(connection, envelope);

        assertFalse(result.isSuccess());
        assertTrue(result.isShouldClose());
        assertNotNull(result.getResponseEnvelope());
        assertEquals(CommandType.ERROR, result.getResponseEnvelope().getCommand());
        assertEquals(429, ((Map<?, ?>) result.getResponseEnvelope().getBody()).get("code"));
        verify(authService, never()).authenticateWsTicket(anyString());
    }
}
