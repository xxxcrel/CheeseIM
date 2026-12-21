package com.cheeseocean.im.common.core.concurrent;

import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P1-04 异步写后缓冲恢复与隔离测试：
 * 1. 停机后入队不得静默丢弃在死队列中，必须走同步落盘；
 * 2. 停机最终批落盘遇到单条毒记录时逐条隔离，同批健康记录不丢失；
 * 3. 重试耗尽前逐条隔离健康记录，仅丢弃真正不可落盘的毒记录；
 * 4. 停机跨主队列/回退队列按聚合键去重合并最高水位；
 * 5. oldestPendingAgeMillis 覆盖本地重试缓冲中的积压条目。
 */
class P104AsyncPersistenceRecoveryTest {

    record Item(String key, long seq) {
    }

    private SimpleMeterRegistry registry;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        Metrics.addRegistry(registry);
    }

    @AfterEach
    void tearDown() {
        Metrics.removeRegistry(registry);
        registry.close();
    }

    @Test
    void enqueueAfterShutdownMustPersistSynchronouslyInsteadOfSilentlyDroppingInDeadQueue() {
        List<Item> synced = new CopyOnWriteArrayList<>();
        ShardedAsyncBatchWriter<String, Item> writer = new ShardedAsyncBatchWriter<>(
                "p104_post_shutdown",
                "p104-post-shutdown-",
                LoggerFactory.getLogger(P104AsyncPersistenceRecoveryTest.class),
                1,
                8,
                16,
                false,
                Item::key,
                (a, b) -> b.seq() >= a.seq() ? b : a,
                batch -> {
                },
                synced::add);

        writer.shutdown(Duration.ofSeconds(1));
        writer.enqueue("u1", new Item("u1:c1", 42L));

        assertEquals(List.of(new Item("u1:c1", 42L)), synced,
                "停机后新到达的写入不得静默落入已停止消费的内存队列，必须走同步持久化路径");
        assertEquals(1.0, registry.get("cheeseim.writer.operation")
                .tags("writer", "p104_post_shutdown", "result", "shutdown_sync").counter().count());
    }

    @Test
    void shutdownFinalFlushMustIsolatePoisonItemWithoutDroppingHealthySiblings() {
        List<Item> persisted = new CopyOnWriteArrayList<>();
        ShardedAsyncBatchWriter<String, Item> writer = new ShardedAsyncBatchWriter<>(
                "p104_shutdown_isolate",
                "p104-shutdown-isolate-",
                LoggerFactory.getLogger(P104AsyncPersistenceRecoveryTest.class),
                1,
                16,
                16,
                false,
                Item::key,
                (a, b) -> b.seq() >= a.seq() ? b : a,
                batch -> {
                    if (batch.stream().anyMatch(item -> "poison".equals(item.key()))) {
                        throw new IllegalStateException("batch poisoned");
                    }
                    persisted.addAll(batch);
                },
                item -> {
                    if ("poison".equals(item.key())) {
                        throw new IllegalStateException("poison item");
                    }
                    persisted.add(item);
                });

        writer.enqueue("u1", new Item("ok-1", 10L));
        writer.enqueue("u1", new Item("poison", 20L));
        writer.enqueue("u1", new Item("ok-2", 30L));
        writer.shutdown();

        assertEquals(Set.of(new Item("ok-1", 10L), new Item("ok-2", 30L)), Set.copyOf(persisted),
                "停机最终落盘遇到单条毒记录时必须逐条隔离，确保同批健康记录不丢失");
        assertEquals(1L, writer.stats().exhaustedFailures(), "仅真正失败的毒记录计入 exhaustedFailures");
        assertEquals(0, writer.pendingRetryCount());
        assertEquals(0L, writer.totalQueuedCount());
        assertEquals(2.0, registry.get("cheeseim.writer.operation")
                .tags("writer", "p104_shutdown_isolate", "result", "shutdown_isolated_success").counter().count());
        assertEquals(1.0, registry.get("cheeseim.writer.operation")
                .tags("writer", "p104_shutdown_isolate", "result", "shutdown_drop").counter().count());
    }

    @Test
    void retryExhaustionMustIsolateHealthyBatchSiblingsBeforeDroppingOnlyPoisonEntry() throws Exception {
        List<Item> persisted = new CopyOnWriteArrayList<>();
        CountDownLatch isolated = new CountDownLatch(1);
        ShardedAsyncBatchWriter<String, Item> writer = new ShardedAsyncBatchWriter<>(
                "p104_retry_isolate",
                "p104-retry-isolate-",
                LoggerFactory.getLogger(P104AsyncPersistenceRecoveryTest.class),
                1,
                16,
                16,
                5L,
                2,
                true,
                Item::key,
                (a, b) -> b.seq() >= a.seq() ? b : a,
                batch -> {
                    if (batch.stream().anyMatch(item -> "poison".equals(item.key()))) {
                        throw new IllegalStateException("poisoned batch");
                    }
                    persisted.addAll(batch);
                },
                item -> {
                    if ("poison".equals(item.key())) {
                        throw new IllegalStateException("poison sync");
                    }
                    persisted.add(item);
                    isolated.countDown();
                });

        writer.enqueue("u1", new Item("healthy", 7L));
        writer.enqueue("u1", new Item("poison", 8L));

        assertTrue(isolated.await(3, TimeUnit.SECONDS), "健康记录应在重试耗尽前被逐条隔离成功持久化");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (writer.stats().exhaustedFailures() < 1L && System.nanoTime() < deadline) {
            Thread.sleep(10L);
        }
        writer.shutdown();

        assertEquals(List.of(new Item("healthy", 7L)), persisted);
        assertEquals(1L, writer.stats().exhaustedFailures());
        assertEquals(1.0, registry.get("cheeseim.writer.operation")
                .tags("writer", "p104_retry_isolate", "result", "retry_isolated_success").counter().count());
        assertEquals(1.0, registry.get("cheeseim.writer.operation")
                .tags("writer", "p104_retry_isolate", "result", "retry_dropped").counter().count());
    }

    @Test
    void shutdownShouldCoalesceDuplicateKeysAcrossMainAndFallbackQueuesIntoSingleHighestWrite() {
        List<Item> flushed = new CopyOnWriteArrayList<>();
        AtomicInteger batchCalls = new AtomicInteger();
        ShardedAsyncBatchWriter<String, Item> writer = new ShardedAsyncBatchWriter<>(
                "p104_coalesce_tiers",
                "p104-coalesce-tiers-",
                LoggerFactory.getLogger(P104AsyncPersistenceRecoveryTest.class),
                1,
                1,
                16,
                false,
                Item::key,
                (a, b) -> b.seq() >= a.seq() ? b : a,
                batch -> {
                    batchCalls.incrementAndGet();
                    flushed.addAll(batch);
                },
                flushed::add);

        // 第 1 条占满主队列，第 2 条同 key 更高 seq 进入回退队列。
        writer.enqueue("u1", new Item("u1:c1", 10L));
        writer.enqueue("u1", new Item("u1:c1", 25L));
        assertTrue(writer.oldestPendingAgeMillis() >= 0L);
        assertEquals(2L, writer.totalQueuedCount());

        writer.shutdown();

        assertEquals(1, batchCalls.get());
        assertEquals(List.of(new Item("u1:c1", 25L)), flushed);
        assertEquals(0L, writer.totalQueuedCount());
        assertEquals(0L, writer.oldestPendingAgeMillis());
    }
}
