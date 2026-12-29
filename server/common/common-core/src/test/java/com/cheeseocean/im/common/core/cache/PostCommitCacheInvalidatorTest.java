package com.cheeseocean.im.common.core.cache;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * @author xxxcrel
 */
class PostCommitCacheInvalidatorTest {

    private SimpleMeterRegistry meterRegistry;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        Metrics.addRegistry(meterRegistry);
    }

    @AfterEach
    void tearDown() {
        Metrics.removeRegistry(meterRegistry);
        meterRegistry.close();
    }

    @Test
    @SuppressWarnings("unchecked")
    void batchShouldIsolateFirstRegionFailureAndStillEvictRemainingRegions() {
        CacheRegion<Object> first = mock(CacheRegion.class);
        CacheRegion<Object> second = mock(CacheRegion.class);
        CacheRegion<Object> third = mock(CacheRegion.class);
        when(first.name()).thenReturn("im:conv:detail:");
        when(second.name()).thenReturn("im:conv:ids:");
        when(third.name()).thenReturn("im:conv:pinned:");
        doThrow(new RuntimeException("redis down")).when(first).evictAll(any());

        AtomicLong clock = new AtomicLong(1_000L);
        try (PostCommitCacheInvalidator invalidator = new PostCommitCacheInvalidator(
                16, 3, 500L, 4_000L, clock::get, false)) {
            assertDoesNotThrow(() -> invalidator.batch()
                    .evictAll(first, List.of("u1:s:u1:u2", "u2:s:u1:u2"))
                    .evictAll(second, List.of("u1"))
                    .evict(third, "u1")
                    .execute());

            verify(second).evict("u1");
            verify(third).evict("u1");
            assertEquals(2, invalidator.pendingCount());
            assertEquals(1.0, counterValue("im:conv:detail:", "failed"));
            assertEquals(2.0, counterValue("im:conv:detail:", "retry_scheduled"));
            assertEquals(1.0, counterValue("im:conv:ids:", "succeeded"));
            assertEquals(1.0, counterValue("im:conv:pinned:", "succeeded"));
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void failedEvictionShouldRetryWithExponentialBackoffAndRecoverWhenCacheRecovers() {
        CacheRegion<Object> region = mock(CacheRegion.class);
        when(region.name()).thenReturn("im:conv:detail:");
        AtomicBoolean healthy = new AtomicBoolean(false);
        AtomicInteger attempts = new AtomicInteger();
        doAnswer(invocation -> {
            attempts.incrementAndGet();
            if (!healthy.get()) {
                throw new RuntimeException("transient redis outage");
            }
            return null;
        }).when(region).evict(anyString());

        AtomicLong clock = new AtomicLong(10_000L);
        try (PostCommitCacheInvalidator invalidator = new PostCommitCacheInvalidator(
                16, 5, 500L, 4_000L, clock::get, false)) {
            invalidator.evict(region, "u1:s:u1:u2");
            assertEquals(1, invalidator.pendingCount());
            assertEquals(1, attempts.get());

            // 尚未到达首次退避时间（10_500），不触发重试。
            clock.set(10_499L);
            assertEquals(0, invalidator.drainDue());
            assertEquals(1, attempts.get());

            // 到达首次重试时间，仍失败，指数退避再延后 500ms（attempt=1 -> 500ms）。
            clock.set(10_500L);
            assertEquals(0, invalidator.drainDue());
            assertEquals(2, attempts.get());
            assertEquals(1, invalidator.pendingCount());
            assertEquals(1.0, counterValue("im:conv:detail:", "retry_failed"));

            // 第二次重试前仍失败，退避翻倍至 1000ms（attempt=2 -> 1000ms）。
            clock.set(11_000L);
            assertEquals(0, invalidator.drainDue());
            assertEquals(3, attempts.get());

            clock.set(11_999L);
            assertEquals(0, invalidator.drainDue());
            assertEquals(3, attempts.get());

            // Redis 恢复后到达退避点，补偿成功并清空积压。
            healthy.set(true);
            clock.set(12_000L);
            assertEquals(1, invalidator.drainDue());
            assertEquals(4, attempts.get());
            assertEquals(0, invalidator.pendingCount());
            assertEquals(1.0, counterValue("im:conv:detail:", "retry_succeeded"));
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void duplicateKeysShouldCoalesceAndBacklogShouldEnforceUpperBound() {
        CacheRegion<Object> region = mock(CacheRegion.class);
        when(region.name()).thenReturn("business:friend:list:");
        doThrow(new RuntimeException("redis unavailable")).when(region).evict(anyString());

        AtomicLong clock = new AtomicLong(1_000L);
        try (PostCommitCacheInvalidator invalidator = new PostCommitCacheInvalidator(
                2, 3, 500L, 4_000L, clock::get, false)) {
            invalidator.evict(region, "u1");
            invalidator.evict(region, "u1");
            invalidator.evict(region, "u2");
            invalidator.evict(region, "u3");

            assertEquals(2, invalidator.pendingCount());
            assertEquals(1.0, counterValue("business:friend:list:", "dropped"));
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void exhaustedRetriesShouldDropEntryAndRecordExhaustedMetric() {
        CacheRegion<Object> region = mock(CacheRegion.class);
        when(region.name()).thenReturn("group:send-metadata:v1:");
        doThrow(new RuntimeException("persistent redis failure")).when(region).evict(anyString());

        AtomicLong clock = new AtomicLong(1_000L);
        try (PostCommitCacheInvalidator invalidator = new PostCommitCacheInvalidator(
                8, 2, 100L, 1_000L, clock::get, false)) {
            invalidator.evict(region, "g1");
            assertEquals(1, invalidator.pendingCount());

            clock.set(1_100L);
            assertEquals(0, invalidator.drainDue());
            assertEquals(1, invalidator.pendingCount());

            clock.set(1_200L);
            assertEquals(0, invalidator.drainDue());
            assertEquals(0, invalidator.pendingCount());
            assertEquals(1.0, counterValue("group:send-metadata:v1:", "exhausted"));
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void narrowInvalidationRegionShouldShareBatchIsolationDedupAndRetryWithCacheRegion() {
        CacheRegion<Object> detailRegion = mock(CacheRegion.class);
        when(detailRegion.name()).thenReturn("im:conv:detail:");

        List<String> evicted = new ArrayList<>();
        AtomicBoolean failViewReady = new AtomicBoolean(true);
        CacheInvalidationRegion viewReadyRegion = new CacheInvalidationRegion() {
            @Override
            public String name() {
                return "conv:view_ready:";
            }

            @Override
            public void evict(String key) {
                if (failViewReady.get()) {
                    throw new RuntimeException("redis timeout");
                }
                evicted.add(key);
            }

            @Override
            public void evictAll(Collection<String> keys) {
                if (failViewReady.get()) {
                    throw new RuntimeException("redis timeout");
                }
                evicted.addAll(keys);
            }
        };

        AtomicLong clock = new AtomicLong(2_000L);
        try (PostCommitCacheInvalidator invalidator = new PostCommitCacheInvalidator(
                8, 3, 200L, 1_000L, clock::get, false)) {
            assertDoesNotThrow(() -> invalidator.batch()
                    .evictAll(viewReadyRegion, List.of("s:u1:u2", "", "   ", "s:u1:u2"))
                    .evictAll(viewReadyRegion, List.of())
                    .evict(viewReadyRegion, " ")
                    .evict(detailRegion, "u1:s:u1:u2")
                    .execute());

            verify(detailRegion).evict("u1:s:u1:u2");
            assertEquals(1, invalidator.pendingCount());
            assertEquals(1.0, counterValue("conv:view_ready:", "failed"));
            assertEquals(1.0, counterValue("im:conv:detail:", "succeeded"));

            // 重复键按 (regionName, key) 合并，不新增待重试条目。
            invalidator.evict(viewReadyRegion, "s:u1:u2");
            assertEquals(1, invalidator.pendingCount());

            failViewReady.set(false);
            clock.set(2_200L);
            assertEquals(1, invalidator.drainDue());
            assertEquals(0, invalidator.pendingCount());
            assertEquals(List.of("s:u1:u2"), evicted);
            assertEquals(1.0, counterValue("conv:view_ready:", "retry_succeeded"));
        }
    }

    @Test
    void singleHashUserConvStateUnreadInvalidationRegionShouldIsolateAndRetryOnFailure() {
        List<String> invalidatedUsers = new ArrayList<>();
        AtomicBoolean failUnread = new AtomicBoolean(true);
        CacheInvalidationRegion unreadRegion = new CacheInvalidationRegion() {
            @Override
            public String name() {
                return "uc:s:";
            }

            @Override
            public void evict(String key) {
                if (failUnread.get()) {
                    throw new RuntimeException("hdel u failed");
                }
                invalidatedUsers.add(key);
            }

            @Override
            public void evictAll(Collection<String> keys) {
                if (failUnread.get()) {
                    throw new RuntimeException("batch hdel u failed");
                }
                invalidatedUsers.addAll(keys);
            }
        };

        AtomicLong clock = new AtomicLong(3_000L);
        try (PostCommitCacheInvalidator invalidator = new PostCommitCacheInvalidator(
                8, 3, 200L, 1_000L, clock::get, false)) {
            assertDoesNotThrow(() -> invalidator.evictAll(unreadRegion, List.of("u1:g:crew", "u2:g:crew")));
            assertEquals(2, invalidator.pendingCount());
            assertEquals(1.0, counterValue("uc:s:", "failed"));

            failUnread.set(false);
            clock.set(3_200L);
            assertEquals(2, invalidator.drainDue());
            assertEquals(0, invalidator.pendingCount());
            assertEquals(2, invalidatedUsers.size());
            assertEquals(2.0, counterValue("uc:s:", "retry_succeeded"));
        }
    }

    private double counterValue(String region, String result) {
        Collection<Counter> counters = meterRegistry.find("cheeseim.cache.invalidation")
                .tag("region", region)
                .tag("result", result)
                .counters();
        List<Counter> list = new ArrayList<>(counters);
        return list.stream().mapToDouble(Counter::count).sum();
    }
}
