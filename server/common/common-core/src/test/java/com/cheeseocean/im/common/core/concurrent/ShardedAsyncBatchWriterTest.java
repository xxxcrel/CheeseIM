package com.cheeseocean.im.common.core.concurrent;

import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * @author xxxcrel
 */
class ShardedAsyncBatchWriterTest {

    record Item(String key, long seq) {
    }

    @Test
    void coalescesEntriesAndRecoversWithoutDeadlockWhenFallbackQueueIsFull() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        List<Item> persisted = new CopyOnWriteArrayList<>();
        CountDownLatch recovered = new CountDownLatch(1);

        ShardedAsyncBatchWriter<String, Item> writer = new ShardedAsyncBatchWriter<>(
                "test_writer",
                "test-writer-",
                LoggerFactory.getLogger(ShardedAsyncBatchWriterTest.class),
                1,
                1,
                16,
                true,
                Item::key,
                (a, b) -> b.seq() > a.seq() ? b : a,
                batch -> {
                    if (attempts.incrementAndGet() <= 2) {
                        throw new IllegalStateException("transient mongo failure");
                    }
                    persisted.addAll(batch);
                    recovered.countDown();
                },
                item -> {
                    throw new IllegalStateException("sync failure");
                });

        writer.enqueue("u1", new Item("u1:c1", 5L));
        writer.enqueue("u1", new Item("u1:c1", 9L));

        assertTrue(recovered.await(3, TimeUnit.SECONDS));
        writer.shutdown();
        assertTrue(attempts.get() >= 3);
        assertEquals(9L, persisted.stream().mapToLong(Item::seq).max().orElse(0L));
    }

    @Test
    void fallsBackToSyncPersistWhenBothQueuesAreFull() {
        List<Item> synced = new CopyOnWriteArrayList<>();
        ShardedAsyncBatchWriter<String, Item> writer = new ShardedAsyncBatchWriter<>(
                "test_sync",
                "test-sync-",
                LoggerFactory.getLogger(ShardedAsyncBatchWriterTest.class),
                1,
                1,
                16,
                false,
                Item::key,
                (a, b) -> b.seq() > a.seq() ? b : a,
                batch -> {
                },
                synced::add);

        writer.enqueue("u1", new Item("k1", 1L));
        writer.enqueue("u1", new Item("k2", 2L));
        writer.enqueue("u1", new Item("k3", 3L));

        assertEquals(List.of(new Item("k3", 3L)), synced);
        assertEquals(3L, writer.stats().accepted());
        assertEquals(1L, writer.stats().overflowFallbacks());
        writer.shutdown();
    }

    @Test
    void propagatesFailureWhenSyncFallbackFails() {
        ShardedAsyncBatchWriter<String, Item> writer = new ShardedAsyncBatchWriter<>(
                "test_sync_fail",
                "test-sync-fail-",
                LoggerFactory.getLogger(ShardedAsyncBatchWriterTest.class),
                1,
                1,
                16,
                false,
                Item::key,
                (a, b) -> b.seq() > a.seq() ? b : a,
                batch -> {
                },
                item -> {
                    throw new IllegalStateException("mongo down");
                });

        writer.enqueue("u1", new Item("k1", 1L));
        writer.enqueue("u1", new Item("k2", 2L));
        assertThrows(IllegalStateException.class, () -> writer.enqueue("u1", new Item("k3", 3L)));
        assertEquals(1L, writer.stats().exhaustedFailures());
        writer.shutdown();
    }

    @Test
    void lingerWindowCoalescesRapidEnqueuesIntoSingleBatchFlush() throws Exception {
        AtomicInteger batchCalls = new AtomicInteger();
        List<Item> persisted = new CopyOnWriteArrayList<>();
        CountDownLatch done = new CountDownLatch(1);
        ShardedAsyncBatchWriter<String, Item> writer = new ShardedAsyncBatchWriter<>(
                "test_linger",
                "test-linger-",
                LoggerFactory.getLogger(ShardedAsyncBatchWriterTest.class),
                1,
                64,
                16,
                40L,
                true,
                Item::key,
                (a, b) -> b.seq() > a.seq() ? b : a,
                batch -> {
                    batchCalls.incrementAndGet();
                    persisted.addAll(batch);
                    if (persisted.size() >= 3) {
                        done.countDown();
                    }
                },
                item -> {
                });

        writer.enqueue("u1", new Item("k1", 1L));
        Thread.sleep(5L);
        writer.enqueue("u1", new Item("k1", 2L));
        writer.enqueue("u1", new Item("k2", 3L));
        writer.enqueue("u1", new Item("k3", 4L));

        assertTrue(done.await(2, TimeUnit.SECONDS));
        writer.shutdown();
        assertEquals(1, batchCalls.get());
        assertEquals(3, persisted.size());
    }
}
