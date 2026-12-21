package com.cheeseocean.im.postoffice.connection;

import com.cheeseocean.im.common.api.session.SessionPrincipal;
import com.cheeseocean.im.postoffice.config.NodeIdentityProvider;
import com.cheeseocean.im.postoffice.config.ServerProperties;
import com.cheeseocean.im.common.core.store.route.OnlineRouteService;
import io.netty.channel.Channel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 验证 {@link ConnectionManager} 断连清理时远端 Redis 操作已移出分片锁，
 * 慢 Redis 不会阻塞同分片锁上其他连接的注册与注销。
 *
 * @author xxxcrel
 */
class ConnectionManagerConcurrencyTest {

    private final ExecutorService executor = Executors.newFixedThreadPool(2);
    private ConnectionManager manager;

    @AfterEach
    void tearDown() {
        executor.shutdownNow();
        if (manager != null) {
            manager.destroy();
        }
    }

    @Test
    void slowRedisUnregisterMustNotBlockOtherConnectionsInSameLockShard() throws Exception {
        OnlineRouteService routeService = mock(OnlineRouteService.class);
        CountDownLatch unregisterEntered = new CountDownLatch(1);
        CountDownLatch releaseUnregister = new CountDownLatch(1);
        doAnswer(invocation -> {
            unregisterEntered.countDown();
            assertTrue(releaseUnregister.await(5, TimeUnit.SECONDS));
            return null;
        }).when(routeService).unregister(anyString(), anyString(), anyString());

        ServerProperties properties = new ServerProperties();
        manager = new ConnectionManager(
                provider(routeService),
                provider(null),
                new NodeIdentityProvider("node-a", "cheese-im-postoffice", "default", "", ""),
                properties,
                provider(null),
                provider(null));

        // 构造两个落入同一 connectionLock 与 userLock 分片的连接
        String connId1 = "conn-1";
        String connId2 = findSameShardId(connId1, ConnectionManager.CONNECTION_LOCK_SHARDS);

        UserConnection first = authenticatedConnection(connId1, "user-same", "ios-1", "sess-1");
        UserConnection second = pendingConnection(connId2);

        Future<Boolean> removingFirst = executor.submit(() -> manager.removeConnection(connId1));
        try {
            assertTrue(unregisterEntered.await(5, TimeUnit.SECONDS), "应进入远端 Redis unregister");

            // 此时 first 的远端 unregister 仍阻塞中；同分片另一个连接的加锁操作必须无阻塞立即完成。
            Future<Boolean> addingSecond = executor.submit(() ->
                    manager.addConnection(second, session("user-same", "android-1", "sess-2")));
            assertTrue(addingSecond.get(2, TimeUnit.SECONDS),
                    "慢 Redis 远端注销不得持有分片锁阻塞同分片其它连接");
            assertEquals(1L, manager.getTotalConnectionCount());
        } finally {
            releaseUnregister.countDown();
        }

        assertTrue(removingFirst.get(5, TimeUnit.SECONDS));
        assertEquals(1L, manager.getTotalConnectionCount());
    }

    private UserConnection authenticatedConnection(String connId, String userId, String deviceId, String sessionId) {
        UserConnection conn = pendingConnection(connId);
        assertTrue(manager.addConnection(conn, session(userId, deviceId, sessionId)));
        return conn;
    }

    private UserConnection pendingConnection(String connId) {
        Channel channel = mock(Channel.class);
        when(channel.isActive()).thenReturn(true);
        UserConnection conn = new UserConnection();
        conn.setConnectionID(connId);
        conn.setChannel(channel);
        conn.setContext(new ConnectionContext());
        assertTrue(manager.registerPendingConnection(conn));
        return conn;
    }

    private static SessionPrincipal session(String userId, String deviceId, String sessionId) {
        SessionPrincipal session = new SessionPrincipal();
        session.setUserId(userId);
        session.setDeviceId(deviceId);
        session.setSessionId(sessionId);
        session.setPlatform("ios");
        session.setTokenVersion(1L);
        return session;
    }

    private static String findSameShardId(String reference, int shards) {
        int target = Math.floorMod(reference.hashCode(), shards);
        for (int i = 2; i < 100_000; i++) {
            String candidate = "conn-" + i;
            if (Math.floorMod(candidate.hashCode(), shards) == target) {
                return candidate;
            }
        }
        throw new IllegalStateException("Unable to find colliding shard id");
    }

    private static <T> ObjectProvider<T> provider(T value) {
        @SuppressWarnings("unchecked")
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(value);
        return provider;
    }
}
