package com.cheeseocean.im.postoffice.connection;

import com.cheeseocean.im.common.api.enums.ConnectionState;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.enums.PlatformType;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.api.protocol.ClientEnvelope;
import com.cheeseocean.im.common.api.protocol.proto.ProtoAuthRequest;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import com.cheeseocean.im.common.core.auth.ImTokenAuthenticator;
import com.cheeseocean.im.common.core.auth.ImTokenPrincipal;
import com.cheeseocean.im.common.core.store.login.LoginLeaseClaim;
import com.cheeseocean.im.common.core.store.login.LoginLeaseStore;
import com.cheeseocean.im.common.core.store.route.OnlineRouteService;
import com.cheeseocean.im.postoffice.config.NodeIdentityProvider;
import com.cheeseocean.im.postoffice.config.ServerProperties;
import com.cheeseocean.im.postoffice.handler.AuthMessageHandler;
import com.cheeseocean.im.postoffice.kickoff.NodeCommandPublisher;
import io.netty.channel.Channel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * @author xxxcrel
 */
class ConnectionBindServiceTest {
    private final OnlineRouteService routes = mock(OnlineRouteService.class);
    private final LoginLeaseStore leases = mock(LoginLeaseStore.class);
    private final NodeCommandPublisher publisher = mock(NodeCommandPublisher.class);
    private final ExecutorService executor = Executors.newFixedThreadPool(2);
    private ConnectionManager manager;
    private ConnectionBindService binder;

    @AfterEach
    void cleanup() {
        executor.shutdownNow();
        if (manager != null) manager.destroy();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void lateAuthAfterDisconnectMustNotReviveOrKickValidConnection(boolean enforceLease) throws Exception {
        setup(enforceLease);
        UserConnection valid = pending("valid");
        assertTrue(binder.bindAuthenticated(valid, session("valid-session")));
        UserConnection stale = pending("stale");
        ImTokenAuthenticator auth = mock(ImTokenAuthenticator.class);
        CountDownLatch rpcEntered = new CountDownLatch(1);
        CountDownLatch returnRpc = new CountDownLatch(1);
        when(auth.authenticate("token")).thenAnswer(invocation -> {
            rpcEntered.countDown();
            assertTrue(returnRpc.await(5, TimeUnit.SECONDS));
            return principal("userA", "stale-session", "android-2");
        });
        AuthMessageHandler handler = new AuthMessageHandler(binder, provider(auth), null, null);
        clearInvocations(routes, leases, publisher, valid.getChannel());
        var result = executor.submit(() -> handler.handle(stale, authEnvelope()));
        try {
            assertTrue(rpcEntered.await(5, TimeUnit.SECONDS));
            when(stale.getChannel().isActive()).thenReturn(false);
            assertTrue(manager.removeConnectionByChannel(stale.getChannel()));
        } finally {
            returnRpc.countDown();
        }
        assertFalse(result.get(5, TimeUnit.SECONDS).isSuccess());
        assertFalse(stale.isAuthenticated());
        assertNull(stale.getUserID());
        assertEquals(ConnectionState.CLOSED, stale.getContext().getState());
        assertNull(manager.getConnection("stale"));
        assertNull(manager.getConnectionByChannel(stale.getChannel()));
        assertTrue(manager.getSessionConnections("stale-session").isEmpty());
        assertEquals(List.of(valid), manager.getUserConnections("userA"));
        assertSame(valid, manager.getConnection("valid"));
        assertTrue(valid.isAuthenticated());
        assertEquals(1, manager.getTotalConnectionCount());
        assertEquals(1, manager.getOnlineUserCount());
        assertFalse(manager.removeConnection("stale"));
        verifyNoInteractions(routes, leases, publisher);
        verify(valid.getChannel(), never()).close();
        verify(valid.getChannel(), never()).writeAndFlush(any());
    }

    @Test
    void pendingMustStillExistAsSameInstanceWhenPromotionAcquiresRealLock() throws Exception {
        setup(true);
        UserConnection stale = pending("reused-id");
        LocalConnectionRegistry registry = (LocalConnectionRegistry) ReflectionTestUtils.getField(manager, "registry");
        ReentrantLock lock = registry.connectionLock(stale.getConnectionID());
        CountDownLatch started = new CountDownLatch(1);
        lock.lock();
        Future<Boolean> binding;
        UserConnection replacement;
        try {
            binding = executor.submit(() -> {
                started.countDown();
                return binder.bindAuthenticated(stale, session("stale-session"));
            });
            assertTrue(started.await(5, TimeUnit.SECONDS));
            assertTrue(manager.removeConnection("reused-id"));
            replacement = pending("reused-id");
        } finally {
            lock.unlock();
        }
        assertFalse(binding.get(5, TimeUnit.SECONDS));
        assertSame(replacement, manager.getConnection("reused-id"));
        assertNull(stale.getUserID());
        assertFalse(stale.isAuthenticated());
        assertEquals(1, manager.getTotalConnectionCount());
        verifyNoInteractions(routes, leases, publisher);
    }

    @ParameterizedTest
    @ValueSource(strings = {"inactive", "closing", "closed", "disconnected"})
    void nonPromotablePendingMustNotHaveAuthenticationSideEffects(String state) {
        setup(true);
        UserConnection connection = pending("conn-1");
        switch (state) {
            case "inactive" -> when(connection.getChannel().isActive()).thenReturn(false);
            case "closing" -> connection.getContext().setState(ConnectionState.CLOSING);
            case "closed" -> connection.getContext().setState(ConnectionState.CLOSED);
            case "disconnected" -> connection.setStatus(UserConnection.STATUS_DISCONNECTED);
            default -> fail("unknown test state");
        }
        assertFalse(binder.bindAuthenticated(connection, session("session-1")));
        assertNull(connection.getUserID());
        assertFalse(connection.isAuthenticated());
        assertEquals(1, manager.getTotalConnectionCount());
        assertTrue(manager.removeConnection("conn-1"));
        assertFalse(manager.removeConnection("conn-1"));
        assertEquals(0, manager.getTotalConnectionCount());
        verifyNoInteractions(routes, leases, publisher);
    }

    @Test
    void promotionBeforeRemovalMustCleanEveryIndexAndReleaseExactlyOnce() throws Exception {
        setup(true);
        UserConnection connection = pending("conn-1");
        CountDownLatch routeEntered = new CountDownLatch(1);
        CountDownLatch finishRoute = new CountDownLatch(1);
        doAnswer(invocation -> {
            routeEntered.countDown();
            assertTrue(finishRoute.await(5, TimeUnit.SECONDS));
            return null;
        }).when(routes).register(any());
        var binding = executor.submit(() -> binder.bindAuthenticated(connection, session("session-1")));
        CountDownLatch removalStarted = new CountDownLatch(1);
        Future<Boolean> removal;
        try {
            assertTrue(routeEntered.await(5, TimeUnit.SECONDS));
            removal = executor.submit(() -> {
                removalStarted.countDown();
                return manager.removeConnection("conn-1");
            });
            assertTrue(removalStarted.await(5, TimeUnit.SECONDS));
            // 路由注册已移出分片锁，并发断连移除必须无阻塞立即完成，不再被慢 Redis 卡死。
            assertTrue(removal.get(2, TimeUnit.SECONDS));
        } finally {
            finishRoute.countDown();
        }
        assertFalse(binding.get(5, TimeUnit.SECONDS));
        assertFalse(manager.removeConnection("conn-1"));
        assertFalse(binder.bindAuthenticated(connection, session("session-1")));
        assertFalse(connection.isAuthenticated());
        assertEquals(ConnectionState.CLOSED, connection.getContext().getState());
        assertNull(manager.getConnectionByChannel(connection.getChannel()));
        assertTrue(manager.getUserConnections("userA").isEmpty());
        assertTrue(manager.getSessionConnections("session-1").isEmpty());
        assertTrue(manager.getDeviceConnections("userA", "android-2").isEmpty());
        assertEquals(0, manager.getTotalConnectionCount());
        assertEquals(0, manager.getOnlineUserCount());
        verify(leases, times(1)).claim(any(), any(), anyInt());
        verify(leases, times(1)).release(any());
        verify(routes, times(1)).register(any());
        verify(routes, Mockito.atLeastOnce()).unregister("userA", "android-2", "conn-1");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void duplicateAuthAndOnlineTokenRefreshMustSucceedWhileCrossIdentityMustFail(boolean enforceLease) {
        setup(enforceLease);
        UserConnection connection = pending("conn-1");
        ImTokenAuthenticator auth = mock(ImTokenAuthenticator.class);
        when(auth.authenticate("token")).thenAnswer(invocation -> principal("userA", "session-1", "android-2"));
        AuthMessageHandler handler = new AuthMessageHandler(binder, provider(auth), null, null);
        assertTrue(handler.handle(connection, authEnvelope()).isSuccess());
        assertEquals(PlatformType.ANDROID, connection.getPlatformType());
        assertEquals(PlatformType.ANDROID, connection.getContext().getPlatformCode());
        assertTrue(connection.getContext().getSessionValidatedAt() > 0);
        clearInvocations(routes, leases, publisher, connection.getChannel());

        // 同 jti 幂等重放不触发路由/租约重写或自踢
        assertTrue(handler.handle(connection, authEnvelope()).isSuccess());
        assertEquals(1, manager.getTotalConnectionCount());
        assertEquals(1, manager.getOnlineUserCount());
        verifyNoInteractions(routes, leases, publisher);
        verify(connection.getChannel(), never()).close();
        verify(connection.getChannel(), never()).writeAndFlush(any());

        // 同 (userId, deviceId, platform) 携带新 jti 在线续期，平滑迁移 session 索引
        assertTrue(binder.bindAuthenticated(connection, session("session-2")));
        assertEquals("session-2", connection.getSessionId());
        assertTrue(manager.getSessionConnections("session-1").isEmpty());
        assertEquals(List.of(connection), manager.getSessionConnections("session-2"));
        verify(routes, times(1)).register(any());

        // 跨用户或跨设备篡改必须拒绝
        SessionPrincipal otherUser = session("session-3");
        otherUser.setUserId("userB");
        assertFalse(binder.bindAuthenticated(connection, otherUser));
        assertEquals("userA", connection.getUserID());
        assertEquals("session-2", connection.getSessionId());
    }

    @Test
    void bannedTokenMustReturn403AndCloseConnection() {
        setup(false);
        UserConnection connection = pending("conn-ban");
        ImTokenAuthenticator auth = mock(ImTokenAuthenticator.class);
        when(auth.authenticate("token")).thenThrow(new BusinessException(ErrorCode.USER_BANNED));
        AuthMessageHandler handler = new AuthMessageHandler(binder, provider(auth), null, null);

        var result = handler.handle(connection, authEnvelope());
        assertFalse(result.isSuccess());
        assertTrue(result.isShouldClose());
        assertEquals(403, ((Map<?, ?>) result.getResponseEnvelope().getBody()).get("code"));
    }

    @Test
    void routeRegistrationFailureMustReleaseSlotAndLeaseOnlyOnce() {
        setup(true);
        UserConnection connection = pending("conn-1");
        doThrow(new IllegalStateException("route unavailable")).when(routes).register(any());
        assertFalse(binder.bindAuthenticated(connection, session("session-1")));
        assertFalse(connection.isAuthenticated());
        assertEquals(ConnectionState.CLOSED, connection.getContext().getState());
        assertNull(manager.getConnection("conn-1"));
        assertFalse(manager.removeConnection("conn-1"));
        assertEquals(0, manager.getTotalConnectionCount());
        assertEquals(0, manager.getOnlineUserCount());
        assertTrue(manager.getSessionConnections("session-1").isEmpty());
        verify(leases, times(1)).release(any());
    }

    private void setup(boolean enforceLease) {
        ServerProperties properties = new ServerProperties();
        properties.getLoginLease().setEnforce(enforceLease);
        when(leases.claim(any(), any(), anyInt())).thenReturn(
                new LoginLeaseClaim(LoginLeaseClaim.Status.ACCEPTED, 1, List.of()));
        NodeIdentityProvider nodeIdentity = new NodeIdentityProvider(
                "test-node", "cheese-im-postoffice", "default", "", "");
        manager = new ConnectionManager(provider(routes), provider(null), nodeIdentity,
                properties, provider(leases), provider(publisher));
        binder = new ConnectionBindService(manager);
    }

    private UserConnection pending(String id) {
        Channel channel = mock(Channel.class);
        when(channel.isActive()).thenReturn(true);
        UserConnection connection = new UserConnection();
        connection.setConnectionID(id);
        connection.setChannel(channel);
        connection.setContext(new ConnectionContext());
        assertTrue(manager.registerPendingConnection(connection));
        return connection;
    }

    private static SessionPrincipal session(String id) {
        SessionPrincipal session = new SessionPrincipal();
        session.setUserId("userA");
        session.setSessionId(id);
        session.setDeviceId("android-2");
        session.setPlatform("android");
        session.setTokenVersion(1L);
        session.setLoginAt(System.currentTimeMillis());
        session.setExpiresAt(System.currentTimeMillis() + 3_600_000L);
        return session;
    }

    private static ImTokenPrincipal principal(String userId, String jti, String deviceId) {
        long now = System.currentTimeMillis();
        return new ImTokenPrincipal(userId, deviceId, PlatformType.ANDROID.getCode(), "android", jti, now, now + 3_600_000L);
    }

    private static ClientEnvelope authEnvelope() {
        ClientEnvelope envelope = new ClientEnvelope();
        envelope.setRequestId("auth-1");
        envelope.setBody(ProtoAuthRequest.newBuilder().setToken("token").build().toByteArray());
        return envelope;
    }

    private static <T> ObjectProvider<T> provider(T value) {
        @SuppressWarnings("unchecked") ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(value);
        return provider;
    }
}
