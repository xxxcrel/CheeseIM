package com.cheeseocean.im.postoffice.connection;

import com.cheeseocean.im.common.api.enums.ConnectionState;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import com.cheeseocean.im.common.core.node.NodeIdentityProvider;
import com.cheeseocean.im.common.core.store.login.LoginLease;
import com.cheeseocean.im.common.core.store.login.LoginLeaseClaim;
import com.cheeseocean.im.common.core.store.login.LoginLeaseRenewal;
import com.cheeseocean.im.common.core.store.login.LoginLeaseStore;
import com.cheeseocean.im.common.core.store.route.OnlineRouteService;
import com.cheeseocean.im.common.core.store.route.RouteUnregister;
import com.cheeseocean.im.postoffice.config.PostOfficeProperties;
import com.cheeseocean.im.postoffice.kickoff.NodeCommandPublisher;
import io.netty.channel.Channel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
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
        }).when(routeService).unregister(anyString(), anyString(), anyString(), anyString());

        PostOfficeProperties properties = new PostOfficeProperties();
        manager = new ConnectionManager(
                provider(routeService),
                provider(null),
                new NodeIdentityProvider("node-a", "cheese-im-postoffice", "default", "dev", "unknown", "", ""),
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

    @Test
    void disconnectDuringClaimMustAbortCommitAndReleaseOnlyOwnGeneration() throws Exception {
        OnlineRouteService routeService = mock(OnlineRouteService.class);
        LoginLeaseStore leaseStore = mock(LoginLeaseStore.class);
        CountDownLatch claimEntered = new CountDownLatch(1);
        CountDownLatch releaseClaim = new CountDownLatch(1);
        when(leaseStore.claim(any(), anyString(), anyInt())).thenAnswer(invocation -> {
            claimEntered.countDown();
            assertTrue(releaseClaim.await(5, TimeUnit.SECONDS));
            return new LoginLeaseClaim(LoginLeaseClaim.Status.ACCEPTED, 7L, List.of());
        });

        PostOfficeProperties properties = new PostOfficeProperties();
        properties.getLoginLease().setEnforce(true);
        manager = new ConnectionManager(
                provider(routeService),
                provider(null),
                new NodeIdentityProvider("node-a", "cheese-im-postoffice", "default", "dev", "unknown", "", ""),
                properties,
                provider(leaseStore),
                provider(null));

        UserConnection stale = pendingConnection("conn-stale");
        Future<Boolean> adding = executor.submit(() ->
                manager.addConnection(stale, session("user-1", "ios-1", "sess-7")));
        try {
            assertTrue(claimEntered.await(5, TimeUnit.SECONDS));
            // 在锁外 claim 执行期间，连接断开并被本地摘除。
            assertTrue(manager.removeConnection("conn-stale"));
        } finally {
            releaseClaim.countDown();
        }

        assertFalse(adding.get(5, TimeUnit.SECONDS));
        assertFalse(stale.isAuthenticated());
        assertEquals(ConnectionState.CLOSED, stale.getState());
        assertNull(manager.getConnection("conn-stale"));
        assertTrue(manager.getUserConnections("user-1").isEmpty());
        assertTrue(manager.getSessionConnections("sess-7").isEmpty());
        assertTrue(manager.getDeviceConnections("user-1", "ios-1").isEmpty());
        assertEquals(0L, manager.getTotalConnectionCount());
        assertEquals(0L, manager.getOnlineUserCount());

        ArgumentCaptor<LoginLeaseRenewal> released = ArgumentCaptor.forClass(LoginLeaseRenewal.class);
        verify(leaseStore, times(1)).release(released.capture());
        assertEquals("conn-stale", released.getValue().connectionId());
        assertEquals("user-1", released.getValue().userId());
        assertEquals(7L, released.getValue().generation());
        verify(routeService, never()).register(any());
    }

    @Test
    void localLimitAndGlobalClaimRejectionMustLeavePendingAndIndexesConsistent() {
        OnlineRouteService routeService = mock(OnlineRouteService.class);
        LoginLeaseStore leaseStore = mock(LoginLeaseStore.class);
        when(leaseStore.claim(any(), anyString(), anyInt()))
                .thenReturn(new LoginLeaseClaim(LoginLeaseClaim.Status.ACCEPTED, 1L, List.of()))
                .thenReturn(new LoginLeaseClaim(LoginLeaseClaim.Status.REJECTED_LIMIT, 0L, List.of()));

        PostOfficeProperties properties = new PostOfficeProperties();
        properties.getLoginLease().setEnforce(true);
        properties.getConnection().setMaxConnectionsPerUser(1);
        properties.getConnection().setMultiLoginStrategy("DEFAULT_NOT_KICK");
        manager = new ConnectionManager(
                provider(routeService),
                provider(null),
                new NodeIdentityProvider("node-a", "cheese-im-postoffice", "default", "dev", "unknown", "", ""),
                properties,
                provider(leaseStore),
                provider(null));

        UserConnection first = authenticatedConnection("conn-1", "user-limit", "ios-1", "sess-1");
        UserConnection rejected = pendingConnection("conn-2");
        assertFalse(manager.addConnection(rejected, session("user-limit", "android-1", "sess-2")));

        assertSame(first, manager.getConnection("conn-1"));
        assertSame(rejected, manager.getConnection("conn-2"));
        assertEquals(ConnectionState.PENDING, rejected.getState());
        assertFalse(rejected.isAuthenticated());
        assertEquals(List.of(first), manager.getUserConnections("user-limit"));
        assertTrue(manager.getSessionConnections("sess-2").isEmpty());
        assertTrue(manager.getDeviceConnections("user-limit", "android-1").isEmpty());
        assertEquals(2L, manager.getTotalConnectionCount());
        assertEquals(1L, manager.getOnlineUserCount());
        verify(leaseStore, never()).release(any());

        // 切到关闭全局租约模式验证本地上限拒绝同样不污染索引。
        manager.destroy();
        PostOfficeProperties localProps = new PostOfficeProperties();
        localProps.getLoginLease().setEnforce(false);
        localProps.getConnection().setMaxConnectionsPerUser(1);
        localProps.getConnection().setMultiLoginStrategy("DEFAULT_NOT_KICK");
        manager = new ConnectionManager(
                provider(routeService),
                provider(null),
                new NodeIdentityProvider("node-a", "cheese-im-postoffice", "default", "dev", "unknown", "", ""),
                localProps,
                provider(null),
                provider(null));
        UserConnection localFirst = authenticatedConnection("l-1", "user-local", "ios-1", "ls-1");
        UserConnection localRejected = pendingConnection("l-2");
        assertFalse(manager.addConnection(localRejected, session("user-local", "android-1", "ls-2")));
        assertEquals(ConnectionState.PENDING, localRejected.getState());
        assertNull(localRejected.getPlatformType());
        assertEquals(List.of(localFirst), manager.getUserConnections("user-local"));
        assertEquals(2L, manager.getTotalConnectionCount());
        assertEquals(1L, manager.getOnlineUserCount());
    }

    @Test
    void routeFailureAfterIdReuseMustNotRemoveReplacementConnection() throws Exception {
        OnlineRouteService routeService = mock(OnlineRouteService.class);
        LoginLeaseStore leaseStore = mock(LoginLeaseStore.class);
        CountDownLatch routeEntered = new CountDownLatch(1);
        CountDownLatch releaseRoute = new CountDownLatch(1);
        when(leaseStore.claim(any(), anyString(), anyInt()))
                .thenReturn(new LoginLeaseClaim(LoginLeaseClaim.Status.ACCEPTED, 10L, List.of()));
        doAnswer(invocation -> {
            routeEntered.countDown();
            assertTrue(releaseRoute.await(5, TimeUnit.SECONDS));
            throw new IllegalStateException("route down");
        }).when(routeService).register(any());

        PostOfficeProperties properties = new PostOfficeProperties();
        properties.getLoginLease().setEnforce(true);
        manager = new ConnectionManager(
                provider(routeService),
                provider(null),
                new NodeIdentityProvider("node-a", "cheese-im-postoffice", "default", "dev", "unknown", "", ""),
                properties,
                provider(leaseStore),
                provider(null));

        UserConnection original = pendingConnection("reused-conn");
        Future<Boolean> addingOriginal = executor.submit(() ->
                manager.addConnection(original, session("user-r", "ios-1", "sess-old")));
        UserConnection replacement;
        try {
            assertTrue(routeEntered.await(5, TimeUnit.SECONDS));
            // 原连接被移除后同 ID 被新连接复用。
            assertTrue(manager.removeConnection("reused-conn"));
            replacement = pendingConnection("reused-conn");
        } finally {
            releaseRoute.countDown();
        }

        assertFalse(addingOriginal.get(5, TimeUnit.SECONDS));
        assertSame(replacement, manager.getConnection("reused-conn"));
        assertEquals(1L, manager.getTotalConnectionCount());
    }

    @Test
    void staleGenerationKickIsNoopAndDestroyReleasesBatchSafely() {
        OnlineRouteService routeService = mock(OnlineRouteService.class);
        LoginLeaseStore leaseStore = mock(LoginLeaseStore.class);
        when(leaseStore.claim(any(), anyString(), anyInt()))
                .thenReturn(new LoginLeaseClaim(LoginLeaseClaim.Status.ACCEPTED, 5L, List.of()));
        doThrow(new IllegalStateException("redis down")).when(leaseStore).releaseBatch(any());

        PostOfficeProperties properties = new PostOfficeProperties();
        properties.getLoginLease().setEnforce(true);
        manager = new ConnectionManager(
                provider(routeService),
                provider(null),
                new NodeIdentityProvider("node-a", "cheese-im-postoffice", "default", "dev", "unknown", "", ""),
                properties,
                provider(leaseStore),
                provider(null));

        UserConnection current = authenticatedConnection("conn-gen", "user-g", "ios-1", "sess-g");
        assertEquals(5L, current.getLoginLeaseGeneration());
        manager.kickConnectionById("conn-gen", 4L, "stale kick");
        assertSame(current, manager.getConnection("conn-gen"));
        assertTrue(current.isAuthenticated());
        verify(current.getChannel(), never()).close();

        // 停机释放批次抛异常时不得向外逃逸，且必须完成清理。
        manager.destroy();
        verify(leaseStore, times(1)).releaseBatch(any());
        assertNull(manager.getConnection("conn-gen"));
        manager = null;
    }

    @Test
    void globalEvictionRemoteKickoffMustBeNonBlockingAndNotStallCleanupBatcher() throws Exception {
        OnlineRouteService routeService = mock(OnlineRouteService.class);
        LoginLeaseStore leaseStore = mock(LoginLeaseStore.class);
        NodeCommandPublisher publisher = mock(NodeCommandPublisher.class);
        CompletableFuture<Boolean> slowRemoteKickoff = new CompletableFuture<>();
        when(publisher.publishKickoffAsync(eq("node-remote"), any())).thenReturn(slowRemoteKickoff);

        LoginLease remoteVictim = new LoginLease(
                "default", "user-evict", "conn-old-remote", 1L,
                "node-remote", "ios-1", 1, "MOBILE", "sess-old", 0L);
        when(leaseStore.claim(any(), anyString(), anyInt()))
                .thenReturn(new LoginLeaseClaim(LoginLeaseClaim.Status.ACCEPTED, 2L, List.of(remoteVictim)))
                .thenReturn(new LoginLeaseClaim(LoginLeaseClaim.Status.ACCEPTED, 3L, List.of()));

        CountDownLatch batchUnregistered = new CountDownLatch(1);
        doAnswer(invocation -> {
            batchUnregistered.countDown();
            return null;
        }).when(routeService).unregisterBatch(anyList());

        PostOfficeProperties properties = new PostOfficeProperties();
        properties.getLoginLease().setEnforce(true);
        properties.getConnection().setCleanupThreads(1);
        properties.getConnection().setCleanupLingerMs(5L);
        manager = new ConnectionManager(
                provider(routeService),
                provider(null),
                new NodeIdentityProvider("node-a", "cheese-im-postoffice", "default", "dev", "unknown", "", ""),
                properties,
                provider(leaseStore),
                provider(publisher));

        // 即使远端踢线 future 永不完成，新连接认证必须立即返回且不阻塞唯一的断连清理线程。
        UserConnection incoming = pendingConnection("conn-new");
        long startedAt = System.nanoTime();
        assertTrue(manager.addConnection(incoming, session("user-evict", "ios-1", "sess-new")));
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
        assertTrue(elapsedMs < 1_000L, "跨节点踢线不得阻塞认证返回: elapsedMs=" + elapsedMs);
        verify(publisher, times(1)).publishKickoffAsync(eq("node-remote"), any());
        verify(publisher, never()).publishKickoff(anyString(), any());

        // 此时唯一清理分片线程必须仍可立即响应异步断连批清理。
        UserConnection other = authenticatedConnection("conn-other", "user-other", "ios-2", "sess-other");
        manager.removeConnectionByChannelAsync(other.getChannel());
        assertTrue(batchUnregistered.await(2, TimeUnit.SECONDS),
                "慢跨节点踢线不得阻塞断连批清理工作线程");
    }

    @Test
    @SuppressWarnings("unchecked")
    void closeAndBatchCleanupShouldDetachLocallyCloseChannelsAndChunkRemoteBatches() {
        OnlineRouteService routeService = mock(OnlineRouteService.class);
        LoginLeaseStore leaseStore = mock(LoginLeaseStore.class);
        when(leaseStore.claim(any(), anyString(), anyInt()))
                .thenReturn(new LoginLeaseClaim(LoginLeaseClaim.Status.ACCEPTED, 1L, List.of()));

        PostOfficeProperties properties = new PostOfficeProperties();
        properties.getLoginLease().setEnforce(true);
        manager = new ConnectionManager(
                provider(routeService),
                provider(null),
                new NodeIdentityProvider("node-a", "cheese-im-postoffice", "default", "dev", "unknown", "", ""),
                properties,
                provider(leaseStore),
                provider(null));

        int total = 510;
        List<UserConnection> connections = new ArrayList<>(total);
        for (int i = 0; i < total; i++) {
            connections.add(authenticatedConnection("batch-conn-" + i, "u-" + i, "ios-" + i, "sess-" + i));
        }
        assertEquals(total, manager.getTotalConnectionCount());

        manager.closeAndBatchCleanup(connections);

        assertEquals(0L, manager.getTotalConnectionCount());
        assertEquals(0L, manager.getOnlineUserCount());
        verify(connections.get(0).getChannel(), times(1)).close();
        verify(connections.get(total - 1).getChannel(), times(1)).close();

        ArgumentCaptor<List<RouteUnregister>> routeCaptor = ArgumentCaptor.forClass(List.class);
        verify(routeService, times(2)).unregisterBatch(routeCaptor.capture());
        int routeTotal = 0;
        for (List<RouteUnregister> chunk : routeCaptor.getAllValues()) {
            assertTrue(chunk.size() <= 500);
            routeTotal += chunk.size();
        }
        assertEquals(total, routeTotal);

        ArgumentCaptor<List<LoginLeaseRenewal>> leaseCaptor = ArgumentCaptor.forClass(List.class);
        verify(leaseStore, times(2)).releaseBatch(leaseCaptor.capture());
        int leaseTotal = 0;
        for (List<LoginLeaseRenewal> chunk : leaseCaptor.getAllValues()) {
            assertTrue(chunk.size() <= 500);
            leaseTotal += chunk.size();
        }
        assertEquals(total, leaseTotal);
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
        conn.setConnectionId(connId);
        conn.setChannel(channel);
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
