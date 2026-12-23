package com.cheeseocean.im.postoffice.auth;

import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.protocol.ClientEnvelope;
import com.cheeseocean.im.common.api.protocol.proto.ProtoAuthRequest;
import com.cheeseocean.im.common.core.auth.ImTokenAuthenticator;
import com.cheeseocean.im.postoffice.config.ServerProperties;
import com.cheeseocean.im.postoffice.connection.ConnectionManager;
import com.cheeseocean.im.postoffice.connection.UserConnection;
import com.cheeseocean.im.postoffice.handler.AuthMessageHandler;
import com.cheeseocean.im.postoffice.handler.MessageHandler;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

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
import static org.mockito.Mockito.when;

/**
 * 验证网关 AUTH 重连风暴令牌桶限流语义：超限返回 {@code ErrorCode.RATE_LIMITED} 并关闭连接，且不触发本地验签与 Redis 撤销查询。
 *
 * @author xxxcrel
 */
class AuthAdmissionLimiterTest {

    @Test
    void tokenBucketShouldEnforceBurstAndRefillMonotonically() {
        AtomicLong clock = new AtomicLong(1_000_000_000L);
        AuthAdmissionLimiter limiter = limiter(10, 2, clock::get);

        assertTrue(limiter.isEnabled());
        assertTrue(limiter.tryAcquire());
        assertTrue(limiter.tryAcquire());
        assertFalse(limiter.tryAcquire(), "突发令牌耗尽后应拒绝");

        clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(100));
        assertTrue(limiter.tryAcquire());
        assertFalse(limiter.tryAcquire());
    }

    @Test
    void disabledLimiterShouldAlwaysAllow() {
        AuthAdmissionLimiter limiter = limiter(0, 0, System::nanoTime);
        assertFalse(limiter.isEnabled());
        for (int i = 0; i < 100; i++) {
            assertTrue(limiter.tryAcquire());
        }
    }

    @Test
    void runtimeAuthRateLimitUpdatesShouldTakeEffectImmediately() {
        AtomicLong clock = new AtomicLong(1_000_000_000L);
        ServerProperties properties = new ServerProperties();
        properties.getConnection().setAuthRateLimitPerSecond(10);
        properties.getConnection().setAuthRateLimitBurst(5);
        AuthAdmissionLimiter limiter = AuthAdmissionLimiter.withClock(properties, clock::get);

        assertTrue(limiter.tryAcquire());
        assertTrue(limiter.tryAcquire());
        // 当前剩余 3 枚令牌；将突发上限缩减至 1 时应平滑收敛到 1 枚，不被旧余量穿透
        properties.getConnection().setAuthRateLimitBurst(1);
        assertTrue(limiter.tryAcquire());
        assertFalse(limiter.tryAcquire(), "突发上限下调后应立即收敛剩余令牌");

        // 提高速率到 100/s（突发 2）并推进 20ms，应按新速率补充 2 枚令牌
        properties.getConnection().setAuthRateLimitPerSecond(100);
        properties.getConnection().setAuthRateLimitBurst(2);
        clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(20));
        assertTrue(limiter.tryAcquire());
        assertTrue(limiter.tryAcquire());
        assertFalse(limiter.tryAcquire());

        // 动态关闭限流（0）应立即放行，再重新开启应恢复限流
        properties.getConnection().setAuthRateLimitPerSecond(0);
        assertFalse(limiter.isEnabled());
        assertTrue(limiter.tryAcquire());
        assertTrue(limiter.tryAcquire());

        properties.getConnection().setAuthRateLimitPerSecond(10);
        properties.getConnection().setAuthRateLimitBurst(1);
        assertTrue(limiter.isEnabled());
        assertTrue(limiter.tryAcquire());
        assertFalse(limiter.tryAcquire());
    }

    @Test
    void authHandlerShouldReturnRateLimitedWithoutInvokingAuthenticatorWhenRateLimited() {
        ConnectionManager connectionManager = mock(ConnectionManager.class);
        ImTokenAuthenticator authenticator = mock(ImTokenAuthenticator.class);
        AtomicLong clock = new AtomicLong(1_000_000_000L);
        AuthAdmissionLimiter limiter = limiter(1, 1, clock::get);
        assertTrue(limiter.tryAcquire());

        AuthMessageHandler handler = new AuthMessageHandler(
                connectionManager, provider(authenticator), provider(limiter), null);

        UserConnection connection = new UserConnection();
        connection.setConnectionId("conn-rl-1");
        ClientEnvelope envelope = new ClientEnvelope();
        envelope.setCommand(CommandType.AUTH);
        envelope.setRequestId("auth-rl-1");
        envelope.setBody(ProtoAuthRequest.newBuilder().setToken("token-preserved").build().toByteArray());

        MessageHandler.HandleResult result = handler.handle(connection, envelope);

        assertFalse(result.isSuccess());
        assertTrue(result.isShouldClose());
        assertNotNull(result.getResponseEnvelope());
        assertEquals(CommandType.ERROR, result.getResponseEnvelope().getCommand());
        assertEquals(ErrorCode.RATE_LIMITED.getCode(), ((Map<?, ?>) result.getResponseEnvelope().getBody()).get("code"));
        verify(authenticator, never()).authenticate(anyString());
    }

    @Test
    void authHandlerShouldDropInactiveChannelWithoutConsumingRateLimitOrAuthenticating() {
        ConnectionManager connectionManager = mock(ConnectionManager.class);
        ImTokenAuthenticator authenticator = mock(ImTokenAuthenticator.class);
        AtomicLong clock = new AtomicLong(1_000_000_000L);
        AuthAdmissionLimiter limiter = limiter(1, 1, clock::get);
        AuthMessageHandler handler = new AuthMessageHandler(
                connectionManager, provider(authenticator), provider(limiter), null);

        EmbeddedChannel closedChannel = new EmbeddedChannel();
        closedChannel.close();
        UserConnection connection = new UserConnection("conn-closed-1", null, 1, closedChannel);

        ClientEnvelope envelope = new ClientEnvelope();
        envelope.setCommand(CommandType.AUTH);
        envelope.setRequestId("auth-closed-1");
        envelope.setBody(ProtoAuthRequest.newBuilder().setToken("token-dead").build().toByteArray());

        MessageHandler.HandleResult result = handler.handle(connection, envelope);

        assertFalse(result.isSuccess());
        verify(authenticator, never()).authenticate(anyString());
        assertTrue(limiter.tryAcquire(), "已关闭连接不应消耗限流令牌");
    }

    private static AuthAdmissionLimiter limiter(int ratePerSecond, int burst, java.util.function.LongSupplier clock) {
        ServerProperties properties = new ServerProperties();
        properties.getConnection().setAuthRateLimitPerSecond(ratePerSecond);
        properties.getConnection().setAuthRateLimitBurst(burst);
        return AuthAdmissionLimiter.withClock(properties, clock);
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(value);
        return provider;
    }
}
