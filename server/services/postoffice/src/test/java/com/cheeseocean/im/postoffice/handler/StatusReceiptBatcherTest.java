package com.cheeseocean.im.postoffice.handler;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.cheeseocean.im.common.api.dto.conversation.DeliveryAckCommand;
import com.cheeseocean.im.common.api.dto.conversation.DeliverySeqUpdate;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link StatusReceiptBatcher} 有界异步微批聚合器单元测试。
 *
 * @author xxxcrel
 */
class StatusReceiptBatcherTest {

    @Test
    void burstShouldCoalesceIntoSingleBatchCallWithPositionalMappingIncludingMultiDeviceAndNullSlot()
            throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        Metrics.addRegistry(registry);

        List<List<DeliveryAckCommand>> capturedBatches = new CopyOnWriteArrayList<>();
        StatusReceiptBatcher<DeliveryAckCommand, DeliverySeqUpdate> batcher = new StatusReceiptBatcher<>(
                "delivery",
                16,
                40L,
                128,
                4,
                1_500L,
                commands -> {
                    capturedBatches.add(List.copyOf(commands));
                    List<DeliverySeqUpdate> responses = new ArrayList<>(commands.size());
                    for (DeliveryAckCommand command : commands) {
                        if ("op-invalid".equals(command.getOpId())) {
                            responses.add(null);
                            continue;
                        }
                        DeliverySeqUpdate update = new DeliverySeqUpdate();
                        update.setConversationId(command.getConversationId());
                        update.setRecipientUserId(command.getUserId());
                        update.setDeviceId(command.getDeviceId());
                        update.setDeliveredSeq(command.getMaxDeliveredSeq());
                        responses.add(update);
                    }
                    return responses;
                });

        try {
            // 同 (userId, convId) 不同设备不同 seq，验证 v1 严格 1:1 位置映射不做跨设备折叠，同时覆盖 null 响应槽。
            CompletableFuture<DeliverySeqUpdate> f1 = batcher.submit(
                    new DeliveryAckCommand("u2", "ios-1", "s:u1:u2", 10L, "op-1"));
            CompletableFuture<DeliverySeqUpdate> f2 = batcher.submit(
                    new DeliveryAckCommand("u2", "android-1", "s:u1:u2", 25L, "op-2"));
            CompletableFuture<DeliverySeqUpdate> f3 = batcher.submit(
                    new DeliveryAckCommand("u2", "web-1", "s:u1:u2", 99L, "op-invalid"));
            CompletableFuture<DeliverySeqUpdate> f4 = batcher.submit(
                    new DeliveryAckCommand("u3", "ios-2", "s:u1:u3", 7L, "op-4"));

            CompletableFuture.allOf(f1, f2, f3, f4).get(5, TimeUnit.SECONDS);

            assertEquals(1, capturedBatches.size(), "burst within linger window should coalesce into 1 RPC");
            assertEquals(4, capturedBatches.get(0).size());

            DeliverySeqUpdate u1 = f1.join();
            assertNotNull(u1);
            assertEquals("ios-1", u1.getDeviceId());
            assertEquals(10L, u1.getDeliveredSeq());

            DeliverySeqUpdate u2 = f2.join();
            assertNotNull(u2);
            assertEquals("android-1", u2.getDeviceId());
            assertEquals(25L, u2.getDeliveredSeq());

            assertNull(f3.join(), "null slot must stay null at exact positional index");

            DeliverySeqUpdate u4 = f4.join();
            assertNotNull(u4);
            assertEquals("u3", u4.getRecipientUserId());
            assertEquals(7L, u4.getDeliveredSeq());

            assertEquals(1.0, registry.get("cheeseim.gateway.status.batch")
                    .tag("kind", "delivery").counter().count());
            assertEquals(4.0, registry.get("cheeseim.gateway.status.batch.items")
                    .tag("kind", "delivery").counter().count());
            assertEquals(128.0, registry.get("cheeseim.gateway.status.batcher.queue")
                    .tag("kind", "delivery").tag("stat", "capacity").gauge().value());
            assertEquals(0.0, registry.get("cheeseim.gateway.status.batcher.inflight")
                    .tag("kind", "delivery").gauge().value());
        } finally {
            batcher.shutdown();
            Metrics.removeRegistry(registry);
            registry.close();
        }
    }

    @Test
    void queueFullShouldFailImmediatelyWith1902AndRateLimitWarnLogs() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        Metrics.addRegistry(registry);
        Logger logger = (Logger) CommonLoggers.POSTOFFICE;
        Level originalLevel = logger.getLevel();
        logger.setLevel(Level.WARN);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);

        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        StatusReceiptBatcher<String, String> batcher = new StatusReceiptBatcher<>(
                "delivery",
                1,
                0L,
                2,
                1,
                5_000L,
                items -> {
                    firstStarted.countDown();
                    awaitQuietly(releaseFirst);
                    return items;
                });

        try {
            // 1) 占满唯一在途批槽位
            CompletableFuture<String> inflight = batcher.submit("inflight-0");
            assertTrue(firstStarted.await(3, TimeUnit.SECONDS));

            // 2) 让聚合线程取出下一批并在 acquire() 阻塞，然后再填满容量为 2 的队列
            CompletableFuture<String> parked = batcher.submit("parked-1");
            awaitCondition(() -> batcher.queuedCount() == 0, 2_000L);
            CompletableFuture<String> q1 = batcher.submit("queued-1");
            CompletableFuture<String> q2 = batcher.submit("queued-2");
            assertEquals(2, batcher.queuedCount());

            // 3) 突发溢出 20 条应全部立刻 1902 失败，且 1 秒内仅输出 1 条 WARN
            int overflowCount = 20;
            for (int i = 0; i < overflowCount; i++) {
                CompletableFuture<String> overflow = batcher.submit("overflow-" + i);
                assertTrue(overflow.isCompletedExceptionally());
                CompletionException thrown = assertThrows(CompletionException.class, overflow::join);
                assertEquals(ErrorCode.SERVICE_UNAVAILABLE, GatewayErrorMapper.mapException(thrown));
            }

            long queueFullLogs = appender.list.stream()
                    .filter(event -> event.getFormattedMessage().contains("event=status_batch_queue_full"))
                    .count();
            assertEquals(1L, queueFullLogs, "queue full warn must be rate-limited to 1 per second");
            assertEquals(
                    (double) overflowCount,
                    registry.get("cheeseim.gateway.event")
                            .tag("event", StatusReceiptBatcher.EVENT_QUEUE_FULL)
                            .counter()
                            .count());

            releaseFirst.countDown();
            CompletableFuture.allOf(inflight, parked, q1, q2).get(5, TimeUnit.SECONDS);
            assertEquals("queued-2", q2.join());
        } finally {
            releaseFirst.countDown();
            batcher.shutdown();
            logger.detachAppender(appender);
            logger.setLevel(originalLevel);
            Metrics.removeRegistry(registry);
            registry.close();
        }
    }

    @Test
    void queueWaitTimeoutShouldFailWith1902WithoutCallingDownstreamRpc() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        Metrics.addRegistry(registry);

        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        AtomicInteger rpcInvocations = new AtomicInteger(0);
        StatusReceiptBatcher<String, String> batcher = new StatusReceiptBatcher<>(
                "read",
                1,
                0L,
                16,
                1,
                50L,
                items -> {
                    rpcInvocations.incrementAndGet();
                    firstStarted.countDown();
                    awaitQuietly(releaseFirst);
                    return items;
                });

        try {
            CompletableFuture<String> first = batcher.submit("first");
            assertTrue(firstStarted.await(3, TimeUnit.SECONDS));

            CompletableFuture<String> stale = batcher.submit("stale-in-queue");
            Thread.sleep(90L);
            releaseFirst.countDown();

            assertEquals("first", first.get(5, TimeUnit.SECONDS));
            CompletionException ex = assertThrows(CompletionException.class, stale::join);
            assertEquals(ErrorCode.SERVICE_UNAVAILABLE, GatewayErrorMapper.mapException(ex));
            assertEquals(1, rpcInvocations.get(), "expired item must not invoke downstream batch RPC");
            assertEquals(
                    1.0,
                    registry.get("cheeseim.gateway.event")
                            .tag("event", StatusReceiptBatcher.EVENT_QUEUE_TIMEOUT)
                            .counter()
                            .count());
        } finally {
            releaseFirst.countDown();
            batcher.shutdown();
            Metrics.removeRegistry(registry);
            registry.close();
        }
    }

    @Test
    void maxInflightBatchesShouldBoundConcurrentRpcExecution() throws Exception {
        AtomicInteger active = new AtomicInteger(0);
        AtomicInteger maxObserved = new AtomicInteger(0);
        StatusReceiptBatcher<Integer, Integer> batcher = new StatusReceiptBatcher<>(
                "delivery",
                2,
                0L,
                64,
                2,
                5_000L,
                items -> {
                    int current = active.incrementAndGet();
                    maxObserved.accumulateAndGet(current, Math::max);
                    try {
                        Thread.sleep(40L);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    } finally {
                        active.decrementAndGet();
                    }
                    return items;
                });

        try {
            List<CompletableFuture<Integer>> futures = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                futures.add(batcher.submit(i));
            }
            CompletableFuture.allOf(futures.toArray(new CompletableFuture<?>[0])).get(5, TimeUnit.SECONDS);

            for (int i = 0; i < 12; i++) {
                assertEquals(i, futures.get(i).join());
            }
            assertTrue(maxObserved.get() <= 2, "max concurrent batches exceeded bound: " + maxObserved.get());
            assertEquals(0, batcher.inflightBatchCount());
        } finally {
            batcher.shutdown();
        }
    }

    @Test
    void batchRpcFailureShouldCompleteAllFuturesWith1902AndRateLimitWarn() throws Exception {
        Logger logger = (Logger) CommonLoggers.POSTOFFICE;
        Level originalLevel = logger.getLevel();
        logger.setLevel(Level.WARN);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);

        StatusReceiptBatcher<String, String> batcher = new StatusReceiptBatcher<>(
                "read",
                4,
                5L,
                64,
                2,
                5_000L,
                items -> {
                    throw new RuntimeException("dubbo timeout");
                });

        try {
            List<CompletableFuture<String>> futures = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                futures.add(batcher.submit("item-" + i));
            }
            for (CompletableFuture<String> future : futures) {
                CompletionException ex = assertThrows(CompletionException.class, future::join);
                assertEquals(ErrorCode.SERVICE_UNAVAILABLE, GatewayErrorMapper.mapException(ex));
            }

            long failureLogs = appender.list.stream()
                    .filter(event -> event.getFormattedMessage().contains("event=status_batch_rpc_failed"))
                    .count();
            assertEquals(1L, failureLogs, "batch rpc failure warn must be rate-limited to 1 per second");
            assertTrue(appender.list.stream().allMatch(event -> event.getThrowableProxy() == null),
                    "rate-limited warn must not attach full stacktrace");
        } finally {
            batcher.shutdown();
            logger.detachAppender(appender);
            logger.setLevel(originalLevel);
        }
    }

    @Test
    void shutdownShouldFailAllPendingQueuedFuturesWithZeroLeak() throws Exception {
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        StatusReceiptBatcher<String, String> batcher = new StatusReceiptBatcher<>(
                "delivery",
                1,
                0L,
                16,
                1,
                5_000L,
                items -> {
                    firstStarted.countDown();
                    awaitQuietly(releaseFirst);
                    return items;
                });

        try {
            CompletableFuture<String> inflight = batcher.submit("inflight");
            assertTrue(firstStarted.await(3, TimeUnit.SECONDS));

            CompletableFuture<String> parked = batcher.submit("parked");
            awaitCondition(() -> batcher.queuedCount() == 0, 2_000L);
            CompletableFuture<String> queued1 = batcher.submit("queued-1");
            CompletableFuture<String> queued2 = batcher.submit("queued-2");
            assertFalse(queued1.isDone());
            assertFalse(queued2.isDone());

            batcher.shutdown();

            for (CompletableFuture<String> pending : List.of(parked, queued1, queued2)) {
                CompletionException ex = assertThrows(CompletionException.class, pending::join);
                assertEquals(ErrorCode.SERVICE_UNAVAILABLE, GatewayErrorMapper.mapException(ex));
            }

            CompletableFuture<String> afterShutdown = batcher.submit("after-shutdown");
            assertTrue(afterShutdown.isCompletedExceptionally());
            CompletionException afterEx = assertThrows(CompletionException.class, afterShutdown::join);
            assertEquals(ErrorCode.SERVICE_UNAVAILABLE, GatewayErrorMapper.mapException(afterEx));

            releaseFirst.countDown();
            assertEquals("inflight", inflight.get(5, TimeUnit.SECONDS));
        } finally {
            releaseFirst.countDown();
            batcher.shutdown();
        }
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private static void awaitCondition(java.util.function.BooleanSupplier condition, long timeoutMs)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(5L);
        }
    }
}
