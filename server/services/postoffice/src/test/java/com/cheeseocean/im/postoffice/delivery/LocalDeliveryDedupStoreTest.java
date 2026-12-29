package com.cheeseocean.im.postoffice.delivery;

import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link LocalDeliveryDedupStore} 单元测试，覆盖进程内有界去重状态机原子语义与容量淘汰。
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
            LocalDeliveryDedupStore store = new LocalDeliveryDedupStore(600, 30, 1_000, now::get);

            DeliveryDedupStore.Claim first = store.claim("d-1", "u-1", "conn-1");
            assertThat(first.status()).isEqualTo(DeliveryDedupStore.ClaimStatus.ACQUIRED);
            assertThat(first.key()).isEqualTo("d-1\0u-1\0conn-1");
            assertThat(first.token()).isNotBlank();

            assertThat(store.commit(first)).isTrue();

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
    void concurrentInProgressShouldAllowOnlySingleWinner() throws Exception {
        AtomicLong now = new AtomicLong(1_000L);
        LocalDeliveryDedupStore store = new LocalDeliveryDedupStore(600, 30, 1_000, now::get);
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
        LocalDeliveryDedupStore store = new LocalDeliveryDedupStore(600, 30, 1_000, now::get);

        DeliveryDedupStore.Claim first = store.claim("d-abort", "u-1", null);
        assertThat(first.status()).isEqualTo(DeliveryDedupStore.ClaimStatus.ACQUIRED);
        assertThat(first.key()).isEqualTo("d-abort\0u-1\0*");
        assertThat(store.claim("d-abort", "u-1", null).status())
                .isEqualTo(DeliveryDedupStore.ClaimStatus.IN_PROGRESS);

        assertThat(store.abortAsync(first).join()).isTrue();

        DeliveryDedupStore.Claim reclaimed = store.claim("d-abort", "u-1", null);
        assertThat(reclaimed.status()).isEqualTo(DeliveryDedupStore.ClaimStatus.ACQUIRED);
        assertThat(reclaimed.token()).isNotEqualTo(first.token());
    }

    @Test
    void expiredClaimAndDeliveredEntriesShouldBeReclaimable() {
        AtomicLong now = new AtomicLong(10_000L);
        LocalDeliveryDedupStore store = new LocalDeliveryDedupStore(60, 5, 1_000, now::get);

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

        // DELIVERED 未过期前返回 DELIVERED，超过 60s 后可重新抢占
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
        LocalDeliveryDedupStore store = new LocalDeliveryDedupStore(600, 30, 1_000, now::get);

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
    void capacityLimitShouldEvictAndKeepStoreBounded() {
        AtomicLong now = new AtomicLong(1_000L);
        int maxEntries = 20;
        LocalDeliveryDedupStore store = new LocalDeliveryDedupStore(600, 30, maxEntries, now::get);

        for (int i = 0; i < 60; i++) {
            DeliveryDedupStore.Claim claim = store.claim("d-" + i, "u-1", "conn-1");
            assertThat(claim.status()).isEqualTo(DeliveryDedupStore.ClaimStatus.ACQUIRED);
            if (i % 2 == 0) {
                assertThat(store.commit(claim)).isTrue();
            }
            assertThat(store.size()).isLessThanOrEqualTo(maxEntries);
        }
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
