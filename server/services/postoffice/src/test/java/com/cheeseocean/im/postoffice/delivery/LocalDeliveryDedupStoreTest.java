package com.cheeseocean.im.postoffice.delivery;

import com.cheeseocean.im.common.core.node.NodeIdentityProvider;
import com.cheeseocean.im.postoffice.config.PostOfficeProperties;
import com.cheeseocean.im.postoffice.connection.ConnectionManager;
import com.cheeseocean.im.postoffice.connection.UserConnection;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link LocalDeliveryDedupStore} 单元测试，覆盖进程内有界去重状态机原子语义、
 * {@code inFlight} 免淘汰保护、按连接 O(1) 环形淘汰与断连即时释放。
 *
 * @author xxxcrel
 */
class LocalDeliveryDedupStoreTest {

    @Test
    void firstClaimThenCommitShouldReturnDeliveredOnRepeatClaim() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        Metrics.addRegistry(registry);
        try {
            AtomicLong now = new AtomicLong(1_000L);
            LocalDeliveryDedupStore store = new LocalDeliveryDedupStore(600, 30, 256, now::get);

            DeliveryDedupStore.Claim first = store.claim("d-1", "u-1", "conn-1");
            assertThat(first.status()).isEqualTo(DeliveryDedupStore.ClaimStatus.ACQUIRED);
            assertThat(first.key()).isEqualTo("d-1\0u-1\0conn-1");
            assertThat(first.token()).isNotBlank();
            assertThat(store.inFlightSize()).isEqualTo(1);

            assertThat(store.commit(first)).isTrue();
            assertThat(store.inFlightSize()).isZero();
            assertThat(store.deliveredCount("conn-1")).isEqualTo(1);

            DeliveryDedupStore.Claim replay = store.claim("d-1", "u-1", "conn-1");
            assertThat(replay.status()).isEqualTo(DeliveryDedupStore.ClaimStatus.DELIVERED);
            assertThat(store.claimAsync("d-1", "u-1", "conn-1").join().status())
                    .isEqualTo(DeliveryDedupStore.ClaimStatus.DELIVERED);

            assertThat(registry.get("cheeseim.delivery.dedup.claim")
                    .tag("status", "acquired").counter().count()).isEqualTo(1.0);
            assertThat(registry.get("cheeseim.delivery.dedup.claim")
                    .tag("status", "delivered").counter().count()).isEqualTo(2.0);
        } finally {
            Metrics.removeRegistry(registry);
            registry.close();
        }
    }

    @Test
    void concurrentInProgressShouldAllowOnlySingleWinner() {
        AtomicLong now = new AtomicLong(1_000L);
        LocalDeliveryDedupStore store = new LocalDeliveryDedupStore(600, 30, 256, now::get);
        CountDownLatch startGate = new CountDownLatch(1);

        CompletableFuture<DeliveryDedupStore.Claim> first = CompletableFuture.supplyAsync(() -> {
            await(startGate);
            return store.claim("d-race", "u-1", "conn-1");
        });
        CompletableFuture<DeliveryDedupStore.Claim> second = CompletableFuture.supplyAsync(() -> {
            await(startGate);
            return store.claim("d-race", "u-1", "conn-1");
        });

        startGate.countDown();
        List<DeliveryDedupStore.ClaimStatus> statuses = List.of(first.join().status(), second.join().status());
        assertThat(statuses).containsExactlyInAnyOrder(
                DeliveryDedupStore.ClaimStatus.ACQUIRED,
                DeliveryDedupStore.ClaimStatus.IN_PROGRESS);
    }

    @Test
    void abortShouldReleaseInProgressLeaseAndAllowReclaim() {
        AtomicLong now = new AtomicLong(1_000L);
        LocalDeliveryDedupStore store = new LocalDeliveryDedupStore(600, 30, 256, now::get);

        DeliveryDedupStore.Claim first = store.claim("d-abort", "u-1", null);
        assertThat(first.status()).isEqualTo(DeliveryDedupStore.ClaimStatus.ACQUIRED);
        assertThat(first.key()).isEqualTo("d-abort\0u-1\0*");
        assertThat(store.claim("d-abort", "u-1", null).status())
                .isEqualTo(DeliveryDedupStore.ClaimStatus.IN_PROGRESS);

        assertThat(store.abortAsync(first).join()).isTrue();
        assertThat(store.inFlightSize()).isZero();

        DeliveryDedupStore.Claim reclaimed = store.claim("d-abort", "u-1", null);
        assertThat(reclaimed.status()).isEqualTo(DeliveryDedupStore.ClaimStatus.ACQUIRED);
        assertThat(reclaimed.token()).isNotEqualTo(first.token());
    }

    @Test
    void expiredClaimAndDeliveredEntriesShouldBeReclaimable() {
        AtomicLong now = new AtomicLong(10_000L);
        LocalDeliveryDedupStore store = new LocalDeliveryDedupStore(60, 5, 256, now::get);

        DeliveryDedupStore.Claim claim = store.claim("d-exp", "u-1", "conn-1");
        assertThat(claim.status()).isEqualTo(DeliveryDedupStore.ClaimStatus.ACQUIRED);

        // 租约未到期前不可重领
        now.addAndGet(4_999L);
        assertThat(store.claim("d-exp", "u-1", "conn-1").status())
                .isEqualTo(DeliveryDedupStore.ClaimStatus.IN_PROGRESS);

        // 超过 5s claim TTL 后可重新抢占，旧 token 失效不可再 commit
        now.addAndGet(1L);
        DeliveryDedupStore.Claim reclaimed = store.claim("d-exp", "u-1", "conn-1");
        assertThat(reclaimed.status()).isEqualTo(DeliveryDedupStore.ClaimStatus.ACQUIRED);
        assertThat(store.commit(claim)).isFalse();
        assertThat(store.commitAsync(reclaimed).join()).isTrue();

        // DELIVERED 未过期前返回 DELIVERED，超过 60s 后惰性过期可重新抢占
        now.addAndGet(59_999L);
        assertThat(store.claim("d-exp", "u-1", "conn-1").status())
                .isEqualTo(DeliveryDedupStore.ClaimStatus.DELIVERED);
        now.addAndGet(1L);
        assertThat(store.claim("d-exp", "u-1", "conn-1").status())
                .isEqualTo(DeliveryDedupStore.ClaimStatus.ACQUIRED);
    }

    @Test
    void tokenMismatchOrInvalidClaimShouldRejectCommitAndAbort() {
        AtomicLong now = new AtomicLong(1_000L);
        LocalDeliveryDedupStore store = new LocalDeliveryDedupStore(600, 30, 256, now::get);

        assertThat(store.claim(null, "u-1", "conn-1").status())
                .isEqualTo(DeliveryDedupStore.ClaimStatus.UNAVAILABLE);
        assertThat(store.claim("d-1", null, "conn-1").status())
                .isEqualTo(DeliveryDedupStore.ClaimStatus.UNAVAILABLE);

        DeliveryDedupStore.Claim valid = store.claim("d-tok", "u-1", "conn-1");
        DeliveryDedupStore.Claim wrongToken = DeliveryDedupStore.Claim.acquired(valid.key(), "wrong-token");

        assertThat(store.commit(wrongToken)).isFalse();
        assertThat(store.abort(wrongToken)).isFalse();
        assertThat(store.commit(null)).isFalse();
        assertThat(store.abort(null)).isFalse();
        assertThat(store.commit(DeliveryDedupStore.Claim.status(DeliveryDedupStore.ClaimStatus.DELIVERED))).isFalse();

        // 原租约仍然有效并可正常 commit，commit 后再次 commit/abort 均被拒绝
        assertThat(store.commit(valid)).isTrue();
        assertThat(store.commit(valid)).isFalse();
        assertThat(store.abort(valid)).isFalse();
    }

    @Test
    void highVolumeDeliveredRingEvictionMustNeverEvictConcurrentInProgressClaims() {
        AtomicLong now = new AtomicLong(1_000L);
        int ringCapacity = 8;
        LocalDeliveryDedupStore store = new LocalDeliveryDedupStore(600, 30, ringCapacity, now::get);

        // 先在同连接与跨连接各建立一批正在写 socket 的 IN_PROGRESS 条目（总数远超 ringCapacity）
        List<DeliveryDedupStore.Claim> activeClaims = new ArrayList<>();
        for (int i = 0; i < 32; i++) {
            String connId = (i % 2 == 0) ? "conn-hot" : "conn-other";
            DeliveryDedupStore.Claim inFlightClaim = store.claim("inflight-" + i, "u-1", connId);
            assertThat(inFlightClaim.status()).isEqualTo(DeliveryDedupStore.ClaimStatus.ACQUIRED);
            activeClaims.add(inFlightClaim);
        }

        // 在同一连接上高频提交 5,000 条已投递消息（触发数千次满环淘汰，跨越旧版 4,096 周期扫描阈值）
        for (int i = 0; i < 5_000; i++) {
            DeliveryDedupStore.Claim delivered = store.claim("burst-" + i, "u-1", "conn-hot");
            assertThat(delivered.status()).isEqualTo(DeliveryDedupStore.ClaimStatus.ACQUIRED);
            assertThat(store.commit(delivered)).isTrue();
        }
        assertThat(store.deliveredCount("conn-hot")).isEqualTo(ringCapacity);

        // 全部 32 个并发中的 IN_PROGRESS 条目绝不能被满环淘汰，重入必须仍返回 IN_PROGRESS 且最终可由原持有人 commit
        assertThat(store.inFlightSize()).isEqualTo(32);
        for (int i = 0; i < 32; i++) {
            String connId = (i % 2 == 0) ? "conn-hot" : "conn-other";
            assertThat(store.claim("inflight-" + i, "u-1", connId).status())
                    .isEqualTo(DeliveryDedupStore.ClaimStatus.IN_PROGRESS);
            assertThat(store.commit(activeClaims.get(i))).isTrue();
            assertThat(store.claim("inflight-" + i, "u-1", connId).status())
                    .isEqualTo(DeliveryDedupStore.ClaimStatus.DELIVERED);
        }
        assertThat(store.inFlightSize()).isZero();
    }

    @Test
    void perConnectionRingShouldEvictOldestAndEvictConnectionShouldIsolateOtherConnections() {
        AtomicLong now = new AtomicLong(1_000L);
        int maxPerConn = 4;
        LocalDeliveryDedupStore store = new LocalDeliveryDedupStore(600, 30, maxPerConn, now::get);

        // conn-1 依次提交 6 条（超过容量 4），最老的 d-0、d-1 应被 O(1) 弹出，d-2..d-5 仍保持 DELIVERED
        for (int i = 0; i < 6; i++) {
            DeliveryDedupStore.Claim claim = store.claim("d-" + i, "u-1", "conn-1");
            assertThat(claim.status()).isEqualTo(DeliveryDedupStore.ClaimStatus.ACQUIRED);
            assertThat(store.commit(claim)).isTrue();
            assertThat(store.deliveredCount("conn-1")).isLessThanOrEqualTo(maxPerConn);
        }
        assertThat(store.deliveredCount("conn-1")).isEqualTo(maxPerConn);

        for (int i = 2; i < 6; i++) {
            assertThat(store.claim("d-" + i, "u-1", "conn-1").status())
                    .isEqualTo(DeliveryDedupStore.ClaimStatus.DELIVERED);
        }
        // 最老的两条已被淘汰，重领时应返回 ACQUIRED
        DeliveryDedupStore.Claim evictedZero = store.claim("d-0", "u-1", "conn-1");
        assertThat(evictedZero.status()).isEqualTo(DeliveryDedupStore.ClaimStatus.ACQUIRED);
        assertThat(store.abort(evictedZero)).isTrue();

        // conn-2 独立提交记录
        DeliveryDedupStore.Claim conn2Claim = store.claim("d-conn2", "u-2", "conn-2");
        assertThat(store.commit(conn2Claim)).isTrue();
        assertThat(store.deliveredConnectionCount()).isEqualTo(2);

        // 驱逐 conn-1 后即时释放其已投递环，不影响 conn-2
        store.evictConnection("conn-1");
        assertThat(store.deliveredCount("conn-1")).isZero();
        assertThat(store.deliveredConnectionCount()).isEqualTo(1);
        assertThat(store.claim("d-5", "u-1", "conn-1").status())
                .isEqualTo(DeliveryDedupStore.ClaimStatus.ACQUIRED);
        assertThat(store.claim("d-conn2", "u-2", "conn-2").status())
                .isEqualTo(DeliveryDedupStore.ClaimStatus.DELIVERED);
    }

    @Test
    void connectionManagerRemoveConnectionShouldEvictConnectionDedupStateImmediately() {
        AtomicLong now = new AtomicLong(1_000L);
        LocalDeliveryDedupStore store = new LocalDeliveryDedupStore(600, 30, 16, now::get);

        NodeIdentityProvider nodeIdentity = new NodeIdentityProvider(
                "node-1", "cheese-im-postoffice", "default", "dev", "unknown", "", "");
        ConnectionManager manager = new ConnectionManager(
                emptyProvider(),
                provider(store),
                nodeIdentity,
                new PostOfficeProperties(),
                emptyProvider(),
                emptyProvider());

        EmbeddedChannel ch1 = new EmbeddedChannel();
        EmbeddedChannel ch2 = new EmbeddedChannel();
        try {
            UserConnection conn1 = new UserConnection();
            conn1.setConnectionId("conn-rm-1");
            conn1.setChannel(ch1);
            assertThat(manager.registerPendingConnection(conn1)).isTrue();

            UserConnection conn2 = new UserConnection();
            conn2.setConnectionId("conn-rm-2");
            conn2.setChannel(ch2);
            assertThat(manager.registerPendingConnection(conn2)).isTrue();

            DeliveryDedupStore.Claim c1 = manager.claimDelivery("deliv-1", "u-1", "conn-rm-1");
            assertThat(manager.commitDelivery(c1)).isTrue();
            DeliveryDedupStore.Claim c2 = manager.claimDelivery("deliv-1", "u-1", "conn-rm-2");
            assertThat(manager.commitDelivery(c2)).isTrue();
            assertThat(store.deliveredCount("conn-rm-1")).isEqualTo(1);
            assertThat(store.deliveredCount("conn-rm-2")).isEqualTo(1);

            assertThat(manager.removeConnection("conn-rm-1")).isTrue();
            assertThat(store.deliveredCount("conn-rm-1")).isZero();
            assertThat(store.deliveredCount("conn-rm-2")).isEqualTo(1);
            assertThat(store.claim("deliv-1", "u-1", "conn-rm-2").status())
                    .isEqualTo(DeliveryDedupStore.ClaimStatus.DELIVERED);
        } finally {
            manager.destroy();
            ch1.finishAndReleaseAll();
            ch2.finishAndReleaseAll();
        }
    }

    @Test
    void lateCommitAfterEvictConnectionMustNotRecreateDeliveredRing() {
        AtomicLong now = new AtomicLong(1_000L);
        LocalDeliveryDedupStore store = new LocalDeliveryDedupStore(600, 30, 16, now::get);

        // 先提交一条消息使连接持有活跃环，再申请在途 claim 并执行断连驱逐。
        DeliveryDedupStore.Claim warm = store.claim("d-warm", "u-1", "conn-gone");
        assertThat(store.commit(warm)).isTrue();
        DeliveryDedupStore.Claim inFlight = store.claim("d-late", "u-1", "conn-gone");
        assertThat(inFlight.status()).isEqualTo(DeliveryDedupStore.ClaimStatus.ACQUIRED);
        assertThat(store.deliveredConnectionCount()).isEqualTo(1);

        // 连接断开后摘除 ring，随后晚到的写完成回调不得在 deliveredByConn 中重建残留条目。
        store.evictConnection("conn-gone");
        assertThat(store.deliveredConnectionCount()).isZero();

        assertThat(store.commit(inFlight)).isFalse();
        assertThat(store.inFlightSize()).isZero();
        assertThat(store.deliveredConnectionCount()).isZero();
        assertThat(store.deliveredCount("conn-gone")).isZero();
    }

    @Test
    void claimThenAbortOnClosedConnectionMustNotAllocateDeliveredRing() {
        AtomicLong now = new AtomicLong(1_000L);
        LocalDeliveryDedupStore store = new LocalDeliveryDedupStore(600, 30, 16, now::get);

        DeliveryDedupStore.Claim claim = store.claim("d-closed", "u-1", "conn-already-evicted");
        assertThat(claim.status()).isEqualTo(DeliveryDedupStore.ClaimStatus.ACQUIRED);
        assertThat(store.deliveredConnectionCount()).isZero();

        assertThat(store.abort(claim)).isTrue();
        assertThat(store.inFlightSize()).isZero();
        assertThat(store.deliveredConnectionCount()).isZero();
    }

    @Test
    void freshClaimThenEvictThenCommitMustNotCreateOrphanDeliveredRing() {
        AtomicLong now = new AtomicLong(1_000L);
        LocalDeliveryDedupStore store = new LocalDeliveryDedupStore(600, 30, 16, now::get);

        DeliveryDedupStore.Claim claim = store.claim("d-fresh", "u-1", "conn-fresh");
        assertThat(claim.status()).isEqualTo(DeliveryDedupStore.ClaimStatus.ACQUIRED);
        assertThat(store.deliveredConnectionCount()).isZero();

        store.evictConnection("conn-fresh");
        assertThat(store.inFlightSize()).isZero();
        assertThat(store.commit(claim)).isFalse();
        assertThat(store.deliveredConnectionCount()).isZero();
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(value);
        return provider;
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> emptyProvider() {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(null);
        return provider;
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
