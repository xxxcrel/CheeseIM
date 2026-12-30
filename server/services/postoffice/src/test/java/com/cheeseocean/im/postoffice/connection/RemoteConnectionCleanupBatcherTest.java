package com.cheeseocean.im.postoffice.connection;

import com.cheeseocean.im.common.core.store.login.LoginLeaseRenewal;
import com.cheeseocean.im.common.core.store.login.LoginLeaseStore;
import com.cheeseocean.im.common.core.store.route.OnlineRouteService;
import com.cheeseocean.im.common.core.store.route.RouteUnregister;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * {@link RemoteConnectionCleanupBatcher} 单元测试，覆盖突发断连合批、单条租约兼容、
 * 锁竞争延迟摘除折叠、单侧异常隔离、队列溢出与有界优雅停机排空。
 *
 * @author xxxcrel
 */
class RemoteConnectionCleanupBatcherTest {

    @Test
    @SuppressWarnings("unchecked")
    void burstDisconnectsCoalesceIntoRouteAndLeaseBatchesWithDeduplication() throws Exception {
        OnlineRouteService routeService = mock(OnlineRouteService.class);
        LoginLeaseStore leaseStore = mock(LoginLeaseStore.class);
        int totalConnections = 120;
        AtomicInteger routeBatches = new AtomicInteger(0);
        AtomicInteger leaseBatches = new AtomicInteger(0);
        List<RouteUnregister> receivedRoutes = new CopyOnWriteArrayList<>();
        List<LoginLeaseRenewal> receivedLeases = new CopyOnWriteArrayList<>();
        CountDownLatch allLeasesFlushed = new CountDownLatch(1);

        doAnswer(invocation -> {
            List<RouteUnregister> chunk = invocation.getArgument(0);
            assertTrue(chunk.size() <= 500);
            routeBatches.incrementAndGet();
            receivedRoutes.addAll(chunk);
            return null;
        }).when(routeService).unregisterBatch(anyList());

        doAnswer(invocation -> {
            List<LoginLeaseRenewal> chunk = invocation.getArgument(0);
            assertTrue(chunk.size() <= 500);
            leaseBatches.incrementAndGet();
            receivedLeases.addAll(chunk);
            if (receivedLeases.size() >= totalConnections) {
                allLeasesFlushed.countDown();
            }
            return null;
        }).when(leaseStore).releaseBatch(anyList());

        RemoteConnectionCleanupBatcher batcher = new RemoteConnectionCleanupBatcher(
                1,
                1_000,
                500,
                40L,
                routeService,
                leaseStore,
                true,
                null);
        try {
            // 对 conn-0 连续入队两次（先仅路由、后仅租约），验证同微批按 connectionId 合并保留最新非空字段。
            assertTrue(batcher.enqueueDetached(
                    "conn-0",
                    new RouteUnregister("u-0", "d-0", "s-0", "conn-0"),
                    null));
            assertTrue(batcher.enqueueDetached(
                    "conn-0",
                    null,
                    new LoginLeaseRenewal("default", "u-0", "conn-0", 1L)));

            for (int i = 1; i < totalConnections; i++) {
                String connId = "conn-" + i;
                String userId = "u-" + i;
                assertTrue(batcher.enqueueDetached(
                        connId,
                        new RouteUnregister(userId, "d-" + i, "s-" + i, connId),
                        new LoginLeaseRenewal("default", userId, connId, i + 1L)));
            }

            assertTrue(allLeasesFlushed.await(3, TimeUnit.SECONDS));
            assertEquals(totalConnections, receivedRoutes.size());
            assertEquals(totalConnections, receivedLeases.size());
            assertTrue(routeBatches.get() <= 5, "突发断连应聚拢为极少批次数: actual=" + routeBatches.get());
            assertTrue(leaseBatches.get() <= 5, "突发租约释放应聚拢为极少批次数: actual=" + leaseBatches.get());
            verify(leaseStore, never()).release(any());
        } finally {
            batcher.shutdown(Duration.ofSeconds(2));
        }
    }

    @Test
    void singleLeaseInBatchShouldCallSingleReleaseForMockCompatibility() throws Exception {
        OnlineRouteService routeService = mock(OnlineRouteService.class);
        LoginLeaseStore leaseStore = mock(LoginLeaseStore.class);
        CountDownLatch leaseReleased = new CountDownLatch(1);
        doAnswer(invocation -> {
            leaseReleased.countDown();
            return null;
        }).when(leaseStore).release(any(LoginLeaseRenewal.class));

        RemoteConnectionCleanupBatcher batcher = new RemoteConnectionCleanupBatcher(
                1,
                16,
                500,
                10L,
                routeService,
                leaseStore,
                true,
                null);
        try {
            RouteUnregister route = new RouteUnregister("u-single", "d-1", "s-1", "conn-single");
            LoginLeaseRenewal lease = new LoginLeaseRenewal("default", "u-single", "conn-single", 9L);
            assertTrue(batcher.enqueueDetached("conn-single", route, lease));
            assertTrue(leaseReleased.await(2, TimeUnit.SECONDS));

            verify(routeService, times(1)).unregisterBatch(List.of(route));
            verify(leaseStore, times(1)).release(lease);
            verify(leaseStore, never()).releaseBatch(anyList());
        } finally {
            batcher.shutdown(Duration.ofSeconds(2));
        }
    }

    @Test
    void deferredDetachShouldFoldLockBusyItemsIntoSameMicroBatch() throws Exception {
        OnlineRouteService routeService = mock(OnlineRouteService.class);
        LoginLeaseStore leaseStore = mock(LoginLeaseStore.class);
        Set<String> detachedIds = new HashSet<>();
        List<RouteUnregister> receivedRoutes = new CopyOnWriteArrayList<>();
        List<LoginLeaseRenewal> receivedLeases = new CopyOnWriteArrayList<>();
        CountDownLatch flushed = new CountDownLatch(1);

        doAnswer(invocation -> {
            List<RouteUnregister> chunk = invocation.getArgument(0);
            receivedRoutes.addAll(chunk);
            return null;
        }).when(routeService).unregisterBatch(anyList());

        doAnswer(invocation -> {
            List<LoginLeaseRenewal> chunk = invocation.getArgument(0);
            receivedLeases.addAll(chunk);
            if (receivedLeases.size() >= 3) {
                flushed.countDown();
            }
            return null;
        }).when(leaseStore).releaseBatch(anyList());

        RemoteConnectionCleanupBatcher batcher = new RemoteConnectionCleanupBatcher(
                1,
                64,
                50,
                40L,
                routeService,
                leaseStore,
                true,
                connId -> {
                    synchronized (detachedIds) {
                        detachedIds.add(connId);
                    }
                    if ("conn-missing".equals(connId)) {
                        return null;
                    }
                    return new RemoteConnectionCleanupBatcher.DetachedCleanupPayload(
                            new RouteUnregister("u-" + connId, "d-" + connId, "s-" + connId, connId),
                            new LoginLeaseRenewal("default", "u-" + connId, connId, 3L));
                });
        try {
            assertTrue(batcher.enqueueDetached(
                    "conn-direct",
                    new RouteUnregister("u-direct", "d-direct", "s-direct", "conn-direct"),
                    new LoginLeaseRenewal("default", "u-direct", "conn-direct", 1L)));
            assertTrue(batcher.enqueueDeferredDetach("conn-busy-1"));
            assertTrue(batcher.enqueueDeferredDetach("conn-busy-2"));
            assertTrue(batcher.enqueueDeferredDetach("conn-missing"));

            assertTrue(flushed.await(3, TimeUnit.SECONDS));
            assertEquals(3, receivedRoutes.size());
            assertEquals(3, receivedLeases.size());
            assertTrue(detachedIds.contains("conn-busy-1"));
            assertTrue(detachedIds.contains("conn-busy-2"));
            assertTrue(detachedIds.contains("conn-missing"));
        } finally {
            batcher.shutdown(Duration.ofSeconds(2));
        }
    }

    @Test
    void routeFlushFailureMustNotSkipLeaseFlush() throws Exception {
        OnlineRouteService routeService = mock(OnlineRouteService.class);
        LoginLeaseStore leaseStore = mock(LoginLeaseStore.class);
        doThrow(new IllegalStateException("redis route timeout")).when(routeService).unregisterBatch(anyList());
        CountDownLatch leaseFlushed = new CountDownLatch(1);
        doAnswer(invocation -> {
            leaseFlushed.countDown();
            return null;
        }).when(leaseStore).releaseBatch(anyList());

        RemoteConnectionCleanupBatcher batcher = new RemoteConnectionCleanupBatcher(
                1,
                16,
                50,
                15L,
                routeService,
                leaseStore,
                true,
                null);
        try {
            assertTrue(batcher.enqueueDetached(
                    "conn-1",
                    new RouteUnregister("u1", "d1", "s1", "conn-1"),
                    new LoginLeaseRenewal("default", "u1", "conn-1", 1L)));
            assertTrue(batcher.enqueueDetached(
                    "conn-2",
                    new RouteUnregister("u2", "d2", "s2", "conn-2"),
                    new LoginLeaseRenewal("default", "u2", "conn-2", 2L)));

            assertTrue(leaseFlushed.await(2, TimeUnit.SECONDS));
            verify(routeService, times(1)).unregisterBatch(anyList());
            verify(leaseStore, times(1)).releaseBatch(anyList());
        } finally {
            batcher.shutdown(Duration.ofSeconds(2));
        }
    }

    @Test
    void queueOverflowShouldReturnFalseWhenBoundedCapacityExhausted() throws Exception {
        OnlineRouteService routeService = mock(OnlineRouteService.class);
        CountDownLatch workerBlocked = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1);
        doAnswer(invocation -> {
            workerBlocked.countDown();
            releaseWorker.await(5, TimeUnit.SECONDS);
            return null;
        }).when(routeService).unregisterBatch(anyList());

        RemoteConnectionCleanupBatcher batcher = new RemoteConnectionCleanupBatcher(
                1,
                2,
                1,
                0L,
                routeService,
                null,
                false,
                null);
        try {
            assertEquals(2, batcher.totalCapacity());
            assertTrue(batcher.enqueueDetached(
                    "conn-1", new RouteUnregister("u1", "d1", "s1", "conn-1"), null));
            assertTrue(workerBlocked.await(2, TimeUnit.SECONDS));

            assertTrue(batcher.enqueueDetached(
                    "conn-2", new RouteUnregister("u2", "d2", "s2", "conn-2"), null));
            assertTrue(batcher.enqueueDetached(
                    "conn-3", new RouteUnregister("u3", "d3", "s3", "conn-3"), null));
            assertEquals(2, batcher.totalQueued());
            assertFalse(batcher.enqueueDetached(
                    "conn-4", new RouteUnregister("u4", "d4", "s4", "conn-4"), null));
        } finally {
            releaseWorker.countDown();
            batcher.shutdown(Duration.ofSeconds(2));
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void boundedShutdownShouldDrainQueuedItemsAndReturnPromptlyOnTimeout() throws Exception {
        // 1. 正常停机应在超时前排空已入队项目并拒绝停机后的新入队。
        OnlineRouteService routeService = mock(OnlineRouteService.class);
        List<RouteUnregister> drained = new CopyOnWriteArrayList<>();
        doAnswer(invocation -> {
            List<RouteUnregister> chunk = invocation.getArgument(0);
            drained.addAll(chunk);
            return null;
        }).when(routeService).unregisterBatch(anyList());

        RemoteConnectionCleanupBatcher graceful = new RemoteConnectionCleanupBatcher(
                2,
                100,
                50,
                200L,
                routeService,
                null,
                false,
                null);
        for (int i = 0; i < 20; i++) {
            assertTrue(graceful.enqueueDetached(
                    "drain-" + i,
                    new RouteUnregister("u-" + i, "d-" + i, "s-" + i, "drain-" + i),
                    null));
        }
        graceful.shutdown(Duration.ofSeconds(2));
        assertEquals(20, drained.size());
        assertEquals(0, graceful.totalQueued());
        assertFalse(graceful.enqueueDetached(
                "after-shutdown",
                new RouteUnregister("u-after", "d-after", "s-after", "after-shutdown"),
                null));

        // 2. 当工作线程阻塞于慢 Redis 时，shutdown(timeout) 必须在有界时间内返回而非无限挂起。
        OnlineRouteService stalledRouteService = mock(OnlineRouteService.class);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch interruptedInWorker = new CountDownLatch(1);
        doAnswer(invocation -> {
            entered.countDown();
            try {
                Thread.sleep(10_000L);
            } catch (InterruptedException ex) {
                interruptedInWorker.countDown();
                Thread.currentThread().interrupt();
            }
            return null;
        }).when(stalledRouteService).unregisterBatch(anyList());

        RemoteConnectionCleanupBatcher stalled = new RemoteConnectionCleanupBatcher(
                1,
                10,
                1,
                0L,
                stalledRouteService,
                null,
                false,
                null);
        assertTrue(stalled.enqueueDetached(
                "stall-1", new RouteUnregister("u-s1", "d-1", "s-1", "stall-1"), null));
        assertTrue(entered.await(2, TimeUnit.SECONDS));
        assertTrue(stalled.enqueueDetached(
                "stall-2", new RouteUnregister("u-s2", "d-2", "s-2", "stall-2"), null));

        long startedAt = System.nanoTime();
        stalled.shutdown(Duration.ofMillis(120));
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
        assertTrue(elapsedMs < 1_500L, "停机应在有界超时内返回: elapsedMs=" + elapsedMs);
        assertTrue(interruptedInWorker.await(1, TimeUnit.SECONDS));
    }

    @Test
    @SuppressWarnings("unchecked")
    void shardCapacityCeilingShouldCoverConfiguredTotalCapacity() {
        OnlineRouteService routeService = mock(OnlineRouteService.class);
        RemoteConnectionCleanupBatcher batcher = new RemoteConnectionCleanupBatcher(
                3,
                10,
                500,
                15L,
                routeService,
                null,
                false,
                null);
        try {
            assertEquals(3, batcher.shardCount());
            assertTrue(batcher.totalCapacity() >= 10);
            assertEquals(12, batcher.totalCapacity());
        } finally {
            batcher.shutdown(Duration.ofSeconds(1));
        }

        // 同时验证超过 500 条的去重批次仍按 <=500 切分下发 Redis。
        OnlineRouteService chunkedRouteService = mock(OnlineRouteService.class);
        List<Integer> chunkSizes = new CopyOnWriteArrayList<>();
        CountDownLatch done = new CountDownLatch(1);
        doAnswer(invocation -> {
            List<RouteUnregister> chunk = invocation.getArgument(0);
            chunkSizes.add(chunk.size());
            int sum = 0;
            for (int size : chunkSizes) {
                sum += size;
            }
            if (sum >= 520) {
                done.countDown();
            }
            return null;
        }).when(chunkedRouteService).unregisterBatch(anyList());

        RemoteConnectionCleanupBatcher largeBatcher = new RemoteConnectionCleanupBatcher(
                1,
                1_000,
                600,
                30L,
                chunkedRouteService,
                null,
                false,
                null);
        try {
            List<String> ids = new ArrayList<>(520);
            for (int i = 0; i < 520; i++) {
                String id = "big-" + i;
                ids.add(id);
                assertTrue(largeBatcher.enqueueDetached(
                        id, new RouteUnregister("u-" + i, "d-" + i, "s-" + i, id), null));
            }
            assertEquals(520, ids.size());
            assertTrue(done.await(3, TimeUnit.SECONDS));
            ArgumentCaptor<List<RouteUnregister>> captor = ArgumentCaptor.forClass(List.class);
            verify(chunkedRouteService, atLeast(2)).unregisterBatch(captor.capture());
            for (List<RouteUnregister> slice : captor.getAllValues()) {
                assertTrue(slice.size() <= 500);
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError(exception);
        } finally {
            largeBatcher.shutdown(Duration.ofSeconds(2));
        }
    }
}
