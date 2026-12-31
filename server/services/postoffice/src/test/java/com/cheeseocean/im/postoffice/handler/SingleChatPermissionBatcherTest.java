package com.cheeseocean.im.postoffice.handler;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.enums.ReceiveOption;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionRequest;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionResult;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionService;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.postoffice.config.PostOfficeProperties;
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
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link SingleChatPermissionBatcher} 非阻塞单飞与有界异步微批聚合器单元测试。
 *
 * @author xxxcrel
 */
class SingleChatPermissionBatcherTest {

    @Test
    void nullDelegateShouldReturnCompletedNullFutureImmediately() {
        SingleChatPermissionBatcher batcher = new SingleChatPermissionBatcher(
                () -> null,
                enabledCacheConfig(5_000L),
                true,
                16,
                10L,
                64,
                2,
                1_500L);
        try {
            CompletableFuture<MessageSendPermissionResult> future = batcher.checkAsync(permRequest("u1", "u2"));
            assertTrue(future.isDone());
            assertNull(future.join());
            assertEquals(0, batcher.inFlightKeyCount());
        } finally {
            batcher.shutdown();
        }
    }

    @Test
    void l1CacheHitShouldReturnImmediatelyWithoutRpcOrLinger() throws Exception {
        AtomicInteger batchCalls = new AtomicInteger();
        MessageSendPermissionService delegate = new MessageSendPermissionService() {
            @Override
            public MessageSendPermissionResult check(MessageSendPermissionRequest request) {
                throw new AssertionError("expected checkBatch");
            }

            @Override
            public List<MessageSendPermissionResult> checkBatch(List<MessageSendPermissionRequest> requests) {
                batchCalls.incrementAndGet();
                List<MessageSendPermissionResult> results = new ArrayList<>(requests.size());
                for (int i = 0; i < requests.size(); i++) {
                    results.add(MessageSendPermissionResult.allow(
                            ReceiveOption.RECEIVE.getCode(),
                            ReceiveOption.DO_NOT_DISTURB.getCode()));
                }
                return results;
            }
        };

        SingleChatPermissionBatcher batcher = new SingleChatPermissionBatcher(
                () -> delegate,
                enabledCacheConfig(5_000L),
                true,
                16,
                50L,
                64,
                2,
                1_500L);
        try {
            MessageSendPermissionResult first = batcher.checkAsync(permRequest("u1", "u2"))
                    .get(5, TimeUnit.SECONDS);
            assertNotNull(first);
            assertFalse(first.isBlockedByReceiver());
            assertEquals(ReceiveOption.DO_NOT_DISTURB.getCode(), first.getConversationReceiveOption());
            assertEquals(1, batchCalls.get());
            assertEquals(0, batcher.inFlightKeyCount());

            CompletableFuture<MessageSendPermissionResult> cachedFuture = batcher.checkAsync(permRequest("u1", "u2"));
            assertTrue(cachedFuture.isDone(), "L1 cache hit must complete immediately without linger");
            MessageSendPermissionResult cached = cachedFuture.join();
            assertEquals(ReceiveOption.DO_NOT_DISTURB.getCode(), cached.getConversationReceiveOption());
            assertEquals(1, batchCalls.get(), "L1 cache hit must not issue additional RPC");
        } finally {
            batcher.shutdown();
        }
    }

    @Test
    void burstMissShouldCoalesceIntoSingleCheckBatchWithPositionalResultsAndMetrics() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        Metrics.addRegistry(registry);

        List<List<MessageSendPermissionRequest>> capturedBatches = new CopyOnWriteArrayList<>();
        MessageSendPermissionService delegate = new MessageSendPermissionService() {
            @Override
            public MessageSendPermissionResult check(MessageSendPermissionRequest request) {
                throw new AssertionError("expected checkBatch");
            }

            @Override
            public List<MessageSendPermissionResult> checkBatch(List<MessageSendPermissionRequest> requests) {
                capturedBatches.add(List.copyOf(requests));
                List<MessageSendPermissionResult> results = new ArrayList<>(requests.size());
                for (MessageSendPermissionRequest req : requests) {
                    if ("u2".equals(req.getReceiverId())) {
                        results.add(MessageSendPermissionResult.allow(
                                ReceiveOption.RECEIVE.getCode(), ReceiveOption.RECEIVE.getCode()));
                    } else if ("u3".equals(req.getReceiverId())) {
                        results.add(MessageSendPermissionResult.allow(
                                ReceiveOption.DO_NOT_DISTURB.getCode(), ReceiveOption.RECEIVE.getCode()));
                    } else if ("u4".equals(req.getReceiverId())) {
                        results.add(MessageSendPermissionResult.blocked(
                                ReceiveOption.RECEIVE.getCode(), ReceiveOption.RECEIVE.getCode()));
                    } else {
                        results.add(null);
                    }
                }
                return results;
            }
        };

        SingleChatPermissionBatcher batcher = new SingleChatPermissionBatcher(
                () -> delegate,
                enabledCacheConfig(5_000L),
                true,
                16,
                40L,
                128,
                4,
                1_500L);
        try {
            CompletableFuture<MessageSendPermissionResult> f1 = batcher.checkAsync(permRequest("u1", "u2"));
            CompletableFuture<MessageSendPermissionResult> f2 = batcher.checkAsync(permRequest("u1", "u3"));
            CompletableFuture<MessageSendPermissionResult> f3 = batcher.checkAsync(permRequest("u1", "u4"));
            CompletableFuture<MessageSendPermissionResult> f4 = batcher.checkAsync(permRequest("u1", "u5"));

            CompletableFuture.allOf(f1, f2, f3, f4).get(5, TimeUnit.SECONDS);

            assertEquals(1, capturedBatches.size(), "burst within linger window should coalesce into 1 RPC");
            assertEquals(4, capturedBatches.get(0).size());

            assertFalse(f1.join().isBlockedByReceiver());
            assertEquals(ReceiveOption.RECEIVE.getCode(), f1.join().getGlobalReceiveOption());

            assertFalse(f2.join().isBlockedByReceiver());
            assertEquals(ReceiveOption.DO_NOT_DISTURB.getCode(), f2.join().getGlobalReceiveOption());

            assertTrue(f3.join().isBlockedByReceiver());
            assertNull(f4.join());
            assertEquals(0, batcher.inFlightKeyCount());

            assertEquals(1.0, registry.get("cheeseim.gateway.permission.batch").counter().count());
            assertEquals(4.0, registry.get("cheeseim.gateway.permission.batch.items").counter().count());
            assertEquals(128.0, registry.get("cheeseim.gateway.permission.batcher.queue")
                    .tag("stat", "capacity").gauge().value());
            assertEquals(0.0, registry.get("cheeseim.gateway.permission.batcher.inflight").gauge().value());
        } finally {
            batcher.shutdown();
            Metrics.removeRegistry(registry);
            registry.close();
        }
    }

    @Test
    void singleFlightShouldCoalesceConcurrentSameKeyWithoutBlockingAndSurviveFollowerCancellation() throws Exception {
        CountDownLatch rpcStarted = new CountDownLatch(1);
        CountDownLatch releaseRpc = new CountDownLatch(1);
        List<List<MessageSendPermissionRequest>> capturedBatches = new CopyOnWriteArrayList<>();

        MessageSendPermissionService delegate = new MessageSendPermissionService() {
            @Override
            public MessageSendPermissionResult check(MessageSendPermissionRequest request) {
                throw new AssertionError("expected checkBatch");
            }

            @Override
            public List<MessageSendPermissionResult> checkBatch(List<MessageSendPermissionRequest> requests) {
                capturedBatches.add(List.copyOf(requests));
                rpcStarted.countDown();
                awaitQuietly(releaseRpc);
                List<MessageSendPermissionResult> results = new ArrayList<>(requests.size());
                for (int i = 0; i < requests.size(); i++) {
                    results.add(MessageSendPermissionResult.allow(
                            ReceiveOption.RECEIVE.getCode(), ReceiveOption.DO_NOT_DISTURB.getCode()));
                }
                return results;
            }
        };

        SingleChatPermissionBatcher batcher = new SingleChatPermissionBatcher(
                () -> delegate,
                enabledCacheConfig(5_000L),
                true,
                16,
                5L,
                64,
                2,
                5_000L);
        try {
            CompletableFuture<MessageSendPermissionResult> f1 = batcher.checkAsync(permRequest("u1", "u2"));
            assertTrue(rpcStarted.await(3, TimeUnit.SECONDS));
            assertEquals(1, batcher.inFlightKeyCount());

            // 并发 follower 必须立即非阻塞返回，不等待 in-flight RPC 完成。
            CompletableFuture<MessageSendPermissionResult> f2 = batcher.checkAsync(permRequest("u1", "u2"));
            CompletableFuture<MessageSendPermissionResult> f3 = batcher.checkAsync(permRequest("u1", "u2"));
            assertFalse(f2.isDone());
            assertFalse(f3.isDone());

            // 取消单个调用方 Future 不得影响共享 leader 及其他等待者。
            f2.cancel(true);
            assertTrue(f2.isCancelled());
            assertFalse(f1.isDone());
            assertFalse(f3.isDone());

            releaseRpc.countDown();
            MessageSendPermissionResult r1 = f1.get(5, TimeUnit.SECONDS);
            MessageSendPermissionResult r3 = f3.get(5, TimeUnit.SECONDS);

            assertEquals(1, capturedBatches.size());
            assertEquals(1, capturedBatches.get(0).size(), "same key must coalesce into 1 entry in checkBatch");
            assertEquals(ReceiveOption.DO_NOT_DISTURB.getCode(), r1.getConversationReceiveOption());
            assertEquals(ReceiveOption.DO_NOT_DISTURB.getCode(), r3.getConversationReceiveOption());
            assertEquals(0, batcher.inFlightKeyCount(), "inFlight must be empty after completion");
        } finally {
            releaseRpc.countDown();
            batcher.shutdown();
        }
    }

    @Test
    void blockedNullAndExceptionResultsShouldFailClosedAndNeverBeCached() throws Exception {
        Logger logger = (Logger) CommonLoggers.POSTOFFICE;
        Level originalLevel = logger.getLevel();
        logger.setLevel(Level.WARN);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);

        AtomicInteger rpcCalls = new AtomicInteger();
        MessageSendPermissionService delegate = new MessageSendPermissionService() {
            @Override
            public MessageSendPermissionResult check(MessageSendPermissionRequest request) {
                throw new AssertionError("expected checkBatch");
            }

            @Override
            public List<MessageSendPermissionResult> checkBatch(List<MessageSendPermissionRequest> requests) {
                rpcCalls.incrementAndGet();
                List<MessageSendPermissionResult> results = new ArrayList<>(requests.size());
                for (MessageSendPermissionRequest req : requests) {
                    switch (req.getReceiverId()) {
                        case "blocked" -> results.add(MessageSendPermissionResult.blocked(
                                ReceiveOption.RECEIVE.getCode(), ReceiveOption.RECEIVE.getCode()));
                        case "global-block" -> results.add(MessageSendPermissionResult.allow(
                                ReceiveOption.BLOCK.getCode(), ReceiveOption.RECEIVE.getCode()));
                        case "conv-block" -> results.add(MessageSendPermissionResult.allow(
                                ReceiveOption.RECEIVE.getCode(), ReceiveOption.BLOCK.getCode()));
                        case "null-slot" -> results.add(null);
                        case "boom" -> throw new RuntimeException("dubbo timeout");
                        default -> results.add(MessageSendPermissionResult.allow(
                                ReceiveOption.RECEIVE.getCode(), ReceiveOption.RECEIVE.getCode()));
                    }
                }
                return results;
            }
        };

        SingleChatPermissionBatcher batcher = new SingleChatPermissionBatcher(
                () -> delegate,
                enabledCacheConfig(5_000L),
                true,
                16,
                0L,
                64,
                2,
                5_000L);
        try {
            assertTrue(batcher.checkAsync(permRequest("u1", "blocked")).get(5, TimeUnit.SECONDS).isBlockedByReceiver());
            assertTrue(batcher.checkAsync(permRequest("u1", "blocked")).get(5, TimeUnit.SECONDS).isBlockedByReceiver());
            assertEquals(2, rpcCalls.get(), "blockedByReceiver result must not be cached");

            assertEquals(ReceiveOption.BLOCK.getCode(),
                    batcher.checkAsync(permRequest("u1", "global-block")).get(5, TimeUnit.SECONDS)
                            .getGlobalReceiveOption());
            assertEquals(ReceiveOption.BLOCK.getCode(),
                    batcher.checkAsync(permRequest("u1", "global-block")).get(5, TimeUnit.SECONDS)
                            .getGlobalReceiveOption());
            assertEquals(4, rpcCalls.get(), "global BLOCK result must not be cached");

            assertEquals(ReceiveOption.BLOCK.getCode(),
                    batcher.checkAsync(permRequest("u1", "conv-block")).get(5, TimeUnit.SECONDS)
                            .getConversationReceiveOption());
            assertEquals(ReceiveOption.BLOCK.getCode(),
                    batcher.checkAsync(permRequest("u1", "conv-block")).get(5, TimeUnit.SECONDS)
                            .getConversationReceiveOption());
            assertEquals(6, rpcCalls.get(), "conversation BLOCK result must not be cached");

            assertNull(batcher.checkAsync(permRequest("u1", "null-slot")).get(5, TimeUnit.SECONDS));
            assertNull(batcher.checkAsync(permRequest("u1", "null-slot")).get(5, TimeUnit.SECONDS));
            assertEquals(8, rpcCalls.get(), "null result must not be cached");

            for (int i = 0; i < 5; i++) {
                CompletableFuture<MessageSendPermissionResult> failed = batcher.checkAsync(permRequest("u1", "boom"));
                CompletionException ex = assertThrows(CompletionException.class, failed::join);
                assertEquals(ErrorCode.SERVICE_UNAVAILABLE, GatewayErrorMapper.mapException(ex));
            }
            assertEquals(13, rpcCalls.get(), "failed RPC must not be cached");
            assertEquals(0, batcher.inFlightKeyCount(), "inFlight must be empty after failures");

            long rpcWarnCount = appender.list.stream()
                    .filter(event -> event.getFormattedMessage().contains("event=permission_batch_rpc_failed"))
                    .count();
            assertEquals(1L, rpcWarnCount, "batch RPC failure warn must be rate-limited to 1 per second");
            assertTrue(appender.list.stream().allMatch(event -> event.getThrowableProxy() == null),
                    "rate-limited warn must not attach full stacktrace");
        } finally {
            batcher.shutdown();
            logger.detachAppender(appender);
            logger.setLevel(originalLevel);
        }
    }

    @Test
    void queueFullShouldFailImmediatelyWith1902RateLimitWarnAndCleanInFlight() throws Exception {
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
        MessageSendPermissionService delegate = new MessageSendPermissionService() {
            @Override
            public MessageSendPermissionResult check(MessageSendPermissionRequest request) {
                throw new AssertionError("expected checkBatch");
            }

            @Override
            public List<MessageSendPermissionResult> checkBatch(List<MessageSendPermissionRequest> requests) {
                firstStarted.countDown();
                awaitQuietly(releaseFirst);
                List<MessageSendPermissionResult> results = new ArrayList<>(requests.size());
                for (int i = 0; i < requests.size(); i++) {
                    results.add(MessageSendPermissionResult.allow(0, 0));
                }
                return results;
            }
        };

        SingleChatPermissionBatcher batcher = new SingleChatPermissionBatcher(
                () -> delegate,
                enabledCacheConfig(5_000L),
                true,
                1,
                0L,
                2,
                1,
                5_000L);
        try {
            CompletableFuture<MessageSendPermissionResult> inflight = batcher.checkAsync(permRequest("u1", "inflight"));
            assertTrue(firstStarted.await(3, TimeUnit.SECONDS));

            CompletableFuture<MessageSendPermissionResult> parked = batcher.checkAsync(permRequest("u1", "parked"));
            awaitCondition(() -> batcher.queuedCount() == 0, 2_000L);
            CompletableFuture<MessageSendPermissionResult> q1 = batcher.checkAsync(permRequest("u1", "q1"));
            CompletableFuture<MessageSendPermissionResult> q2 = batcher.checkAsync(permRequest("u1", "q2"));
            assertEquals(2, batcher.queuedCount());

            int overflowCount = 20;
            for (int i = 0; i < overflowCount; i++) {
                CompletableFuture<MessageSendPermissionResult> overflow =
                        batcher.checkAsync(permRequest("u1", "overflow-" + i));
                assertTrue(overflow.isCompletedExceptionally());
                CompletionException thrown = assertThrows(CompletionException.class, overflow::join);
                assertEquals(ErrorCode.SERVICE_UNAVAILABLE, GatewayErrorMapper.mapException(thrown));
            }

            long queueFullLogs = appender.list.stream()
                    .filter(event -> event.getFormattedMessage().contains("event=permission_batch_queue_full"))
                    .count();
            assertEquals(1L, queueFullLogs, "queue full warn must be rate-limited to 1 per second");
            assertEquals(
                    (double) overflowCount,
                    registry.get("cheeseim.gateway.event")
                            .tag("event", SingleChatPermissionBatcher.EVENT_QUEUE_FULL)
                            .counter()
                            .count());

            releaseFirst.countDown();
            CompletableFuture.allOf(inflight, parked, q1, q2).get(5, TimeUnit.SECONDS);
            assertEquals(0, batcher.inFlightKeyCount(), "rejected and completed entries must not leak inFlight");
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
    void queueWaitTimeoutShouldFailWith1902WithoutRpcAndCleanInFlight() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        Metrics.addRegistry(registry);

        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        AtomicInteger rpcInvocations = new AtomicInteger();

        MessageSendPermissionService delegate = new MessageSendPermissionService() {
            @Override
            public MessageSendPermissionResult check(MessageSendPermissionRequest request) {
                throw new AssertionError("expected checkBatch");
            }

            @Override
            public List<MessageSendPermissionResult> checkBatch(List<MessageSendPermissionRequest> requests) {
                rpcInvocations.incrementAndGet();
                firstStarted.countDown();
                awaitQuietly(releaseFirst);
                List<MessageSendPermissionResult> results = new ArrayList<>(requests.size());
                for (int i = 0; i < requests.size(); i++) {
                    results.add(MessageSendPermissionResult.allow(0, 0));
                }
                return results;
            }
        };

        SingleChatPermissionBatcher batcher = new SingleChatPermissionBatcher(
                () -> delegate,
                enabledCacheConfig(5_000L),
                true,
                1,
                0L,
                16,
                1,
                50L);
        try {
            CompletableFuture<MessageSendPermissionResult> first = batcher.checkAsync(permRequest("u1", "first"));
            assertTrue(firstStarted.await(3, TimeUnit.SECONDS));

            CompletableFuture<MessageSendPermissionResult> stale = batcher.checkAsync(permRequest("u1", "stale"));
            Thread.sleep(90L);
            releaseFirst.countDown();

            assertNotNull(first.get(5, TimeUnit.SECONDS));
            CompletionException ex = assertThrows(CompletionException.class, stale::join);
            assertEquals(ErrorCode.SERVICE_UNAVAILABLE, GatewayErrorMapper.mapException(ex));
            assertEquals(1, rpcInvocations.get(), "expired item must not invoke downstream checkBatch");
            assertEquals(0, batcher.inFlightKeyCount(), "timed-out entry must not leak inFlight");
            assertEquals(
                    1.0,
                    registry.get("cheeseim.gateway.event")
                            .tag("event", SingleChatPermissionBatcher.EVENT_QUEUE_TIMEOUT)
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
        AtomicInteger active = new AtomicInteger();
        AtomicInteger maxObserved = new AtomicInteger();
        MessageSendPermissionService delegate = new MessageSendPermissionService() {
            @Override
            public MessageSendPermissionResult check(MessageSendPermissionRequest request) {
                throw new AssertionError("expected checkBatch");
            }

            @Override
            public List<MessageSendPermissionResult> checkBatch(List<MessageSendPermissionRequest> requests) {
                int current = active.incrementAndGet();
                maxObserved.accumulateAndGet(current, Math::max);
                try {
                    Thread.sleep(40L);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                } finally {
                    active.decrementAndGet();
                }
                List<MessageSendPermissionResult> results = new ArrayList<>(requests.size());
                for (int i = 0; i < requests.size(); i++) {
                    results.add(MessageSendPermissionResult.allow(0, 0));
                }
                return results;
            }
        };

        SingleChatPermissionBatcher batcher = new SingleChatPermissionBatcher(
                () -> delegate,
                enabledCacheConfig(5_000L),
                true,
                2,
                0L,
                64,
                2,
                5_000L);
        try {
            List<CompletableFuture<MessageSendPermissionResult>> futures = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                futures.add(batcher.checkAsync(permRequest("u1", "peer-" + i)));
            }
            CompletableFuture.allOf(futures.toArray(new CompletableFuture<?>[0])).get(5, TimeUnit.SECONDS);

            for (CompletableFuture<MessageSendPermissionResult> future : futures) {
                assertFalse(future.join().isBlockedByReceiver());
            }
            assertTrue(maxObserved.get() <= 2, "max concurrent batches exceeded bound: " + maxObserved.get());
            assertEquals(0, batcher.inflightBatchCount());
            assertEquals(0, batcher.inFlightKeyCount());
        } finally {
            batcher.shutdown();
        }
    }

    @Test
    void shutdownShouldFailAllPendingAndInFlightFuturesWithZeroLeak() throws Exception {
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        MessageSendPermissionService delegate = new MessageSendPermissionService() {
            @Override
            public MessageSendPermissionResult check(MessageSendPermissionRequest request) {
                throw new AssertionError("expected checkBatch");
            }

            @Override
            public List<MessageSendPermissionResult> checkBatch(List<MessageSendPermissionRequest> requests) {
                firstStarted.countDown();
                awaitQuietly(releaseFirst);
                List<MessageSendPermissionResult> results = new ArrayList<>(requests.size());
                for (int i = 0; i < requests.size(); i++) {
                    results.add(MessageSendPermissionResult.allow(0, 0));
                }
                return results;
            }
        };

        SingleChatPermissionBatcher batcher = new SingleChatPermissionBatcher(
                () -> delegate,
                enabledCacheConfig(5_000L),
                true,
                1,
                0L,
                16,
                1,
                5_000L);
        try {
            CompletableFuture<MessageSendPermissionResult> inflight = batcher.checkAsync(permRequest("u1", "inflight"));
            assertTrue(firstStarted.await(3, TimeUnit.SECONDS));

            CompletableFuture<MessageSendPermissionResult> parked = batcher.checkAsync(permRequest("u1", "parked"));
            awaitCondition(() -> batcher.queuedCount() == 0, 2_000L);
            CompletableFuture<MessageSendPermissionResult> queued1 = batcher.checkAsync(permRequest("u1", "q1"));
            CompletableFuture<MessageSendPermissionResult> queued2 = batcher.checkAsync(permRequest("u1", "q2"));
            assertFalse(queued1.isDone());
            assertFalse(queued2.isDone());

            batcher.shutdown();

            for (CompletableFuture<MessageSendPermissionResult> pending : List.of(inflight, parked, queued1, queued2)) {
                CompletionException ex = assertThrows(CompletionException.class, pending::join);
                assertEquals(ErrorCode.SERVICE_UNAVAILABLE, GatewayErrorMapper.mapException(ex));
            }
            assertEquals(0, batcher.queuedCount());
            assertEquals(0, batcher.inFlightKeyCount());

            CompletableFuture<MessageSendPermissionResult> afterShutdown =
                    batcher.checkAsync(permRequest("u1", "after-shutdown"));
            assertTrue(afterShutdown.isCompletedExceptionally());
            CompletionException afterEx = assertThrows(CompletionException.class, afterShutdown::join);
            assertEquals(ErrorCode.SERVICE_UNAVAILABLE, GatewayErrorMapper.mapException(afterEx));
        } finally {
            releaseFirst.countDown();
            batcher.shutdown();
        }
    }

    @Test
    void disabledBatchingShouldFallbackDirectlyToSingleCheckWithCache() throws Exception {
        AtomicInteger singleChecks = new AtomicInteger();
        MessageSendPermissionService delegate = request -> {
            singleChecks.incrementAndGet();
            return MessageSendPermissionResult.allow(0, 0);
        };

        SingleChatPermissionBatcher batcher = new SingleChatPermissionBatcher(
                () -> delegate,
                enabledCacheConfig(5_000L),
                false,
                16,
                10L,
                64,
                2,
                1_500L);
        try {
            assertEquals(0, batcher.queueCapacity());
            MessageSendPermissionResult first = batcher.checkAsync(permRequest("u1", "u2")).get(5, TimeUnit.SECONDS);
            MessageSendPermissionResult second = batcher.checkAsync(permRequest("u1", "u2")).get(5, TimeUnit.SECONDS);
            assertFalse(first.isBlockedByReceiver());
            assertFalse(second.isBlockedByReceiver());
            assertEquals(1, singleChecks.get(), "disabled batching should still honor L1 cache");
            assertEquals(0, batcher.inFlightKeyCount());
        } finally {
            batcher.shutdown();
        }
    }

    private static PostOfficeProperties.SendPermissionCacheConfig enabledCacheConfig(long ttlMs) {
        PostOfficeProperties.SendPermissionCacheConfig config = new PostOfficeProperties.SendPermissionCacheConfig();
        config.setEnabled(true);
        config.setTtlMs(ttlMs);
        config.setMaxEntries(1_000);
        return config;
    }

    private static MessageSendPermissionRequest permRequest(String senderId, String receiverId) {
        MessageSendPermissionRequest request = new MessageSendPermissionRequest();
        request.setSenderId(senderId);
        request.setReceiverId(receiverId);
        request.setConversationId("s:" + senderId + ":" + receiverId);
        return request;
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private static void awaitCondition(BooleanSupplier condition, long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(5L);
        }
    }
}
