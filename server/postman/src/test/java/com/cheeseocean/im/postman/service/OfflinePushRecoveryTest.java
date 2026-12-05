package com.cheeseocean.im.postman.service;

import com.cheeseocean.im.common.api.dto.route.RouteSnapshot;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.DeliveryState;
import com.cheeseocean.im.common.api.enums.OfflinePushTriggerReason;
import com.cheeseocean.im.common.api.enums.PlatformType;
import com.cheeseocean.im.common.api.enums.PushAttemptState;
import com.cheeseocean.im.common.api.enums.PushOutcomeType;
import com.cheeseocean.im.common.api.event.OfflinePushEvent;
import com.cheeseocean.im.common.api.protocol.ProtoOfflinePushEventMapper;
import com.cheeseocean.im.common.api.route.OnlineRouteQueryService;
import com.cheeseocean.im.postman.entity.PushAttempt;
import com.cheeseocean.im.postman.entity.PushMessage;
import com.cheeseocean.im.postman.listener.OfflinePushDeliveryException;
import com.cheeseocean.im.postman.listener.OfflinePushEventListener;
import com.cheeseocean.im.postman.provider.PushProvider;
import com.cheeseocean.im.postman.service.impl.DeviceTokenServiceImpl;
import com.cheeseocean.im.postman.service.impl.MessagePushServiceImpl;
import com.cheeseocean.im.postman.service.impl.OfflinePushServiceImpl;
import com.cheeseocean.im.postman.state.PushStateStore;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * R09 端到端代码验收测试：覆盖厂商可重试失败、执行器拒绝/超时、模糊结果去重保护与晚成功收敛、
 * claim 后崩溃租约恢复、ownerToken 围栏、重试耗尽/永久拒绝进终态与 DLT、以及重新上线不误推。
 */
class OfflinePushRecoveryTest {

    @Test
    void retryableVendorFailureShouldRecoverAndNeverDuplicateAfterSuccess() {
        AtomicInteger vendorCalls = new AtomicInteger();
        TestHarness harness = TestHarness.create(30_000L, 3, 500L, Runnable::run, pushMessage -> {
            int call = vendorCalls.incrementAndGet();
            if (call == 1) {
                return PushProvider.PushResult.retryableFailure("503 Service Unavailable", "APNs");
            }
            return PushProvider.PushResult.success("apns-ok-" + call, "APNs");
        });

        byte[] payload = encodeEvent("msg-retry-1", "userB", "s:userA:userB", 10L, OfflinePushTriggerReason.ROUTE_ABSENT);

        OfflinePushDeliveryException firstError = assertThrows(
                OfflinePushDeliveryException.class, () -> harness.listener.onMessage(payload));
        assertEquals(PushOutcomeType.RETRYABLE_FAILED, firstError.getOutcome());
        assertEquals(PushAttemptState.RETRYABLE_FAILED, harness.store.findAttempt("msg-retry-1", "userB").orElseThrow().getState());
        assertEquals(0, harness.store.getDailyPushCount("userB"), "失败后必须归还日配额");

        harness.listener.onMessage(payload);
        assertEquals(PushAttemptState.SUCCEEDED, harness.store.findAttempt("msg-retry-1", "userB").orElseThrow().getState());
        assertEquals(2, harness.store.findAttempt("msg-retry-1", "userB").orElseThrow().getAttemptCount());
        assertEquals(1, harness.store.getDailyPushCount("userB"));

        // 成功后再次重放不得重复调用厂商
        harness.listener.onMessage(payload);
        assertEquals(2, vendorCalls.get());
    }

    @Test
    void executorRejectionShouldMarkRetryableAndRecoverOnNextAttempt() {
        AtomicBoolean rejectFirst = new AtomicBoolean(true);
        AtomicInteger vendorCalls = new AtomicInteger();
        Executor flakyExecutor = command -> {
            if (rejectFirst.compareAndSet(true, false)) {
                throw new RejectedExecutionException("queue full");
            }
            command.run();
        };

        TestHarness harness = TestHarness.create(30_000L, 3, 500L, flakyExecutor, pushMessage -> {
            vendorCalls.incrementAndGet();
            return PushProvider.PushResult.success("apns-ok", "APNs");
        });

        byte[] payload = encodeEvent("msg-reject-1", "userB", "s:userA:userB", 11L, OfflinePushTriggerReason.ROUTE_ABSENT);

        OfflinePushDeliveryException rejected = assertThrows(
                OfflinePushDeliveryException.class, () -> harness.listener.onMessage(payload));
        assertEquals(PushOutcomeType.RETRYABLE_FAILED, rejected.getOutcome());
        assertEquals(0, vendorCalls.get());
        assertEquals(PushAttemptState.RETRYABLE_FAILED, harness.store.findAttempt("msg-reject-1", "userB").orElseThrow().getState());

        harness.listener.onMessage(payload);
        assertEquals(1, vendorCalls.get());
        assertEquals(PushAttemptState.SUCCEEDED, harness.store.findAttempt("msg-reject-1", "userB").orElseThrow().getState());
    }

    @Test
    void queuedExecutorTimeoutBeforeVendorDispatchShouldAbortStaleTaskAndAllowRetry() {
        List<Runnable> deferredQueue = new ArrayList<>();
        AtomicBoolean holdFirst = new AtomicBoolean(true);
        AtomicInteger vendorCalls = new AtomicInteger();
        Executor queuingExecutor = command -> {
            if (holdFirst.compareAndSet(true, false)) {
                deferredQueue.add(command);
                return;
            }
            command.run();
        };

        TestHarness harness = TestHarness.create(30_000L, 3, 100L, queuingExecutor, pushMessage -> {
            vendorCalls.incrementAndGet();
            return PushProvider.PushResult.success("apns-ok", "APNs");
        });

        byte[] payload = encodeEvent("msg-queue-timeout", "userB", "s:userA:userB", 12L, OfflinePushTriggerReason.ROUTE_ABSENT);

        OfflinePushDeliveryException timeoutEx = assertThrows(
                OfflinePushDeliveryException.class, () -> harness.listener.onMessage(payload));
        assertEquals(PushOutcomeType.RETRYABLE_FAILED, timeoutEx.getOutcome());
        assertEquals(PushAttemptState.RETRYABLE_FAILED, harness.store.findAttempt("msg-queue-timeout", "userB").orElseThrow().getState());

        // 模拟原先积压在线程池队列里的任务随后才被调度执行：因已被超时中止，绝不可晚发厂商。
        assertEquals(1, deferredQueue.size());
        deferredQueue.get(0).run();
        assertEquals(0, vendorCalls.get());

        // 下一次重试正常成功
        harness.listener.onMessage(payload);
        assertEquals(1, vendorCalls.get());
        assertEquals(PushAttemptState.SUCCEEDED, harness.store.findAttempt("msg-queue-timeout", "userB").orElseThrow().getState());
    }

    @Test
    void ambiguousInFlightTimeoutShouldPreserveDedupDuringLeaseAndConvergeOnLateVendorSuccess() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch vendorEntered = new CountDownLatch(1);
            CountDownLatch releaseVendor = new CountDownLatch(1);
            CountDownLatch vendorFinished = new CountDownLatch(1);
            AtomicInteger vendorCalls = new AtomicInteger();

            TestHarness harness = TestHarness.create(30_000L, 3, 100L, executor, pushMessage -> {
                vendorCalls.incrementAndGet();
                vendorEntered.countDown();
                try {
                    assertTrue(releaseVendor.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    // 被 cancel(true) 中断后仍模拟厂商实际已受理并返回成功
                    Thread.interrupted();
                } finally {
                    vendorFinished.countDown();
                }
                return PushProvider.PushResult.success("apns-late-ok", "APNs");
            });

            byte[] payload = encodeEvent("msg-ambig-ok", "userB", "s:userA:userB", 13L, OfflinePushTriggerReason.ROUTE_ABSENT);

            OfflinePushDeliveryException first = assertThrows(
                    OfflinePushDeliveryException.class, () -> harness.listener.onMessage(payload));
            assertTrue(vendorEntered.await(2, TimeUnit.SECONDS));
            assertEquals(PushOutcomeType.AMBIGUOUS, first.getOutcome());

            PushAttempt afterTimeout = harness.store.findAttempt("msg-ambig-ok", "userB").orElseThrow();
            assertEquals(PushAttemptState.AMBIGUOUS, afterTimeout.getState(), "模糊结果必须保留去重记录而非删除");
            assertTrue(afterTimeout.getLeaseUntilMillis() > harness.nowMillis.get());

            // 租约未过期前立即重试：受去重租约保护，不得再次调用厂商，但仍抛出异常供队列重试/DLT 感知
            OfflinePushDeliveryException activeRetry = assertThrows(
                    OfflinePushDeliveryException.class, () -> harness.listener.onMessage(payload));
            assertEquals(PushOutcomeType.AMBIGUOUS, activeRetry.getOutcome());
            assertEquals(1, vendorCalls.get());

            // 原厂商调用在租约期内晚返回成功，通过 ownerToken 围栏收敛为 SUCCEEDED
            releaseVendor.countDown();
            assertTrue(vendorFinished.await(2, TimeUnit.SECONDS));
            waitUntil(() -> harness.store.findAttempt("msg-ambig-ok", "userB")
                    .map(a -> a.getState() == PushAttemptState.SUCCEEDED).orElse(false));

            // 即使时间超过原租约，重放/redrive 也不得再重复推送
            harness.advanceMillis(60_000L);
            harness.listener.onMessage(payload);
            assertEquals(1, vendorCalls.get());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void ambiguousTimeoutShouldRecoverAfterLeaseExpiryAndFenceStaleOwner() {
        AtomicInteger vendorCalls = new AtomicInteger();
        TestHarness harness = TestHarness.create(30_000L, 3, 500L, Runnable::run, pushMessage -> {
            int call = vendorCalls.incrementAndGet();
            if (call == 1) {
                return PushProvider.PushResult.ambiguousFailure("socket read timed out", "APNs");
            }
            return PushProvider.PushResult.success("apns-after-lease", "APNs");
        });

        byte[] payload = encodeEvent("msg-ambig-expire", "userB", "g:grp-9", 16L, OfflinePushTriggerReason.ROUTE_ABSENT);

        OfflinePushDeliveryException first = assertThrows(
                OfflinePushDeliveryException.class, () -> harness.listener.onMessage(payload));
        assertEquals(PushOutcomeType.AMBIGUOUS, first.getOutcome());
        PushAttempt afterFirst = harness.store.findAttempt("msg-ambig-expire", "userB").orElseThrow();
        assertEquals(PushAttemptState.AMBIGUOUS, afterFirst.getState());
        String staleOwner = afterFirst.getOwnerToken();

        // 租约未过期前不重推厂商
        harness.advanceMillis(10_000L);
        assertEquals(PushOutcomeType.AMBIGUOUS,
                assertThrows(OfflinePushDeliveryException.class, () -> harness.listener.onMessage(payload)).getOutcome());
        assertEquals(1, vendorCalls.get());

        // 租约过期后恢复并重试成功
        harness.advanceMillis(25_000L);
        harness.listener.onMessage(payload);
        assertEquals(2, vendorCalls.get());
        assertEquals(PushAttemptState.SUCCEEDED,
                harness.store.findAttempt("msg-ambig-expire", "userB").orElseThrow().getState());

        // 旧 ownerToken 晚到回写必须被围栏拒绝
        assertFalse(harness.store.completeTerminalFailure("msg-ambig-expire", "userB", staleOwner, "late failure"));
        assertEquals(PushAttemptState.SUCCEEDED,
                harness.store.findAttempt("msg-ambig-expire", "userB").orElseThrow().getState());
    }

    @Test
    void crashAfterClaimShouldRecoverAfterLeaseExpiryAndFenceStaleOwner() {
        AtomicInteger vendorCalls = new AtomicInteger();
        TestHarness harness = TestHarness.create(30_000L, 3, 500L, Runnable::run, pushMessage -> {
            vendorCalls.incrementAndGet();
            return PushProvider.PushResult.success("apns-recovered", "APNs");
        });

        // 模拟 worker-1 在 claimPush 成功后立即进程崩溃（未调用任何 complete*）
        PushStateStore.PushClaim crashedClaim = harness.store.claimPush("msg-crash-1", "userB");
        assertTrue(crashedClaim.claimed());
        String staleOwnerToken = crashedClaim.claimedAttempt().getOwnerToken();

        byte[] payload = encodeEvent("msg-crash-1", "userB", "s:userA:userB", 14L, OfflinePushTriggerReason.ROUTE_ABSENT);

        // 租约未过期前：并发消费见到 IN_FLIGHT，不调用厂商，抛出重试信号
        harness.advanceMillis(10_000L);
        OfflinePushDeliveryException inFlight = assertThrows(
                OfflinePushDeliveryException.class, () -> harness.listener.onMessage(payload));
        assertEquals(PushOutcomeType.RETRYABLE_FAILED, inFlight.getOutcome());
        assertEquals(0, vendorCalls.get());

        // 租约过期后：新 worker 接管并成功推送
        harness.advanceMillis(25_000L);
        harness.listener.onMessage(payload);
        assertEquals(1, vendorCalls.get());
        PushAttempt recovered = harness.store.findAttempt("msg-crash-1", "userB").orElseThrow();
        assertEquals(PushAttemptState.SUCCEEDED, recovered.getState());
        assertEquals(2, recovered.getAttemptCount());

        // 旧崩溃 worker 若迟到恢复并尝试回写失败，必须被 ownerToken 围栏拒绝
        assertFalse(harness.store.completeTerminalFailure("msg-crash-1", "userB", staleOwnerToken, "late crash"));
        assertEquals(PushAttemptState.SUCCEEDED, harness.store.findAttempt("msg-crash-1", "userB").orElseThrow().getState());
    }

    @Test
    void exhaustedRetriesAndPermanentVendorRejectionShouldEnterTerminalStateAndSignalDlt() {
        AtomicInteger retryableCalls = new AtomicInteger();
        TestHarness retryableHarness = TestHarness.create(30_000L, 3, 500L, Runnable::run, pushMessage -> {
            retryableCalls.incrementAndGet();
            return PushProvider.PushResult.retryableFailure("429 TooManyRequests", "APNs");
        });
        byte[] retryPayload = encodeEvent("msg-exhaust", "userB", "g:grp-1", 20L, OfflinePushTriggerReason.ROUTE_ABSENT);

        assertEquals(PushOutcomeType.RETRYABLE_FAILED,
                assertThrows(OfflinePushDeliveryException.class, () -> retryableHarness.listener.onMessage(retryPayload)).getOutcome());
        assertEquals(PushOutcomeType.RETRYABLE_FAILED,
                assertThrows(OfflinePushDeliveryException.class, () -> retryableHarness.listener.onMessage(retryPayload)).getOutcome());

        // 第 3 次耗尽重试预算，原子进入 TERMINAL_FAILED 并抛出终态异常交给 DLT
        OfflinePushDeliveryException exhausted = assertThrows(
                OfflinePushDeliveryException.class, () -> retryableHarness.listener.onMessage(retryPayload));
        assertEquals(PushOutcomeType.TERMINAL_FAILED, exhausted.getOutcome());
        assertEquals(PushAttemptState.TERMINAL_FAILED,
                retryableHarness.store.findAttempt("msg-exhaust", "userB").orElseThrow().getState());
        assertEquals(DeliveryState.FAILED_FINAL, retryableHarness.store.deliveryState("msg-exhaust", "userB"));

        // 第 4 次即使队列再次投递也不再调用厂商，但仍抛出 TERMINAL_FAILED 确保路由到 DLT
        OfflinePushDeliveryException fourth = assertThrows(
                OfflinePushDeliveryException.class, () -> retryableHarness.listener.onMessage(retryPayload));
        assertEquals(PushOutcomeType.TERMINAL_FAILED, fourth.getOutcome());
        assertEquals(3, retryableCalls.get());

        // 厂商明确返回不可重试错误（如 BadDeviceToken）时，首次即进入 TERMINAL_FAILED
        AtomicInteger terminalCalls = new AtomicInteger();
        TestHarness terminalHarness = TestHarness.create(30_000L, 3, 500L, Runnable::run, pushMessage -> {
            terminalCalls.incrementAndGet();
            return PushProvider.PushResult.terminalFailure("APNs推送被拒绝: BadDeviceToken", "APNs");
        });
        byte[] badTokenPayload = encodeEvent("msg-bad-token", "userB", "s:userA:userB", 21L, OfflinePushTriggerReason.ROUTE_ABSENT);

        OfflinePushDeliveryException permanent = assertThrows(
                OfflinePushDeliveryException.class, () -> terminalHarness.listener.onMessage(badTokenPayload));
        assertEquals(PushOutcomeType.TERMINAL_FAILED, permanent.getOutcome());
        assertEquals(PushAttemptState.TERMINAL_FAILED,
                terminalHarness.store.findAttempt("msg-bad-token", "userB").orElseThrow().getState());

        assertThrows(OfflinePushDeliveryException.class, () -> terminalHarness.listener.onMessage(badTokenPayload));
        assertEquals(1, terminalCalls.get(), "终态失败后不得再次调用厂商");
    }

    @Test
    void userComingBackOnlineOrConfirmingReceiptBeforeRetryShouldSuppressPush() {
        AtomicInteger vendorCalls = new AtomicInteger();
        TestHarness harness = TestHarness.create(30_000L, 3, 500L, Runnable::run, pushMessage -> {
            vendorCalls.incrementAndGet();
            return PushProvider.PushResult.retryableFailure("503", "APNs");
        });

        // 场景 A：首次失败后用户重新上线，重试时由在线路由复检直接抑制
        byte[] routeAbsentPayload = encodeEvent("msg-online-back", "userB", "s:userA:userB", 30L, OfflinePushTriggerReason.ROUTE_ABSENT);
        assertThrows(OfflinePushDeliveryException.class, () -> harness.listener.onMessage(routeAbsentPayload));
        assertEquals(1, vendorCalls.get());

        harness.onlineRoutes.put("userB", List.of(new RouteSnapshot()));
        harness.listener.onMessage(routeAbsentPayload);
        assertEquals(1, vendorCalls.get(), "用户重新上线后重试不得误推厂商");

        // 场景 B：节点补偿事件在重试前收到在线确认，claimPush 原子拦截，不得误推
        harness.onlineRoutes.clear();
        byte[] nodeFailPayload = encodeEvent("msg-node-confirmed", "userB", "s:userA:userB", 31L, OfflinePushTriggerReason.NODE_DELIVERY_FAILED);
        assertThrows(OfflinePushDeliveryException.class, () -> harness.listener.onMessage(nodeFailPayload));
        assertEquals(2, vendorCalls.get());

        harness.messagePushService.recordDeliveryState("msg-node-confirmed", "userB", DeliveryState.ONLINE_CONFIRMED);
        harness.listener.onMessage(nodeFailPayload);
        assertEquals(2, vendorCalls.get(), "收到 ONLINE_CONFIRMED 后重试不得误推厂商");
    }

    @Test
    void disabledUserPushShouldMarkSkippedAndAckWithoutSendingToDlt() {
        AtomicInteger vendorCalls = new AtomicInteger();
        TestHarness harness = TestHarness.create(30_000L, 3, 500L, Runnable::run, pushMessage -> {
            vendorCalls.incrementAndGet();
            return PushProvider.PushResult.success("ok", "APNs");
        });
        harness.userPushConfig.put("enabled", "false");

        byte[] payload = encodeEvent("msg-disabled", "userB", "s:userA:userB", 40L, OfflinePushTriggerReason.ROUTE_ABSENT);

        harness.listener.onMessage(payload);
        assertEquals(0, vendorCalls.get());
        assertEquals(PushAttemptState.SKIPPED, harness.store.findAttempt("msg-disabled", "userB").orElseThrow().getState());
    }

    private static byte[] encodeEvent(String serverMsgId,
                                      String userId,
                                      String conversationId,
                                      long seq,
                                      OfflinePushTriggerReason triggerReason) {
        OfflinePushEvent event = new OfflinePushEvent();
        event.setServerMsgId(serverMsgId);
        event.setUserId(userId);
        event.setSenderId("userA");
        event.setConversationId(conversationId);
        event.setSeq(seq);
        event.setSessionType(conversationId.startsWith("g:") || conversationId.startsWith("ng:")
                ? ChatType.GROUP.getCode()
                : ChatType.PRIVATE.getCode());
        event.setContentType(ContentType.TEXT.getCode());
        event.setContent("hello");
        event.setTriggerReason(triggerReason);
        return ProtoOfflinePushEventMapper.toProto(event).toByteArray();
    }

    private static void waitUntil(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 3_000L;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(10L);
        }
        assertTrue(condition.getAsBoolean(), "等待条件收敛超时");
    }

    private static final class TestHarness {
        final AtomicLong                     nowMillis;
        final LeaseInMemoryPushStateStore    store;
        final Map<String, List<RouteSnapshot>> onlineRoutes;
        final Map<Object, Object>            userPushConfig;
        final MessagePushServiceImpl         messagePushService;
        final OfflinePushEventListener       listener;

        private TestHarness(AtomicLong nowMillis,
                            LeaseInMemoryPushStateStore store,
                            Map<String, List<RouteSnapshot>> onlineRoutes,
                            Map<Object, Object> userPushConfig,
                            MessagePushServiceImpl messagePushService,
                            OfflinePushEventListener listener) {
            this.nowMillis = nowMillis;
            this.store = store;
            this.onlineRoutes = onlineRoutes;
            this.userPushConfig = userPushConfig;
            this.messagePushService = messagePushService;
            this.listener = listener;
        }

        void advanceMillis(long delta) {
            nowMillis.addAndGet(delta);
        }

        @SuppressWarnings("unchecked")
        static TestHarness create(long leaseMillis,
                                  int maxAttempts,
                                  long batchTimeoutMillis,
                                  Executor executor,
                                  Function<PushMessage, PushProvider.PushResult> vendorHandler) {
            AtomicLong nowMillis = new AtomicLong(1_700_000_000_000L);
            LeaseInMemoryPushStateStore store = new LeaseInMemoryPushStateStore(nowMillis, leaseMillis, maxAttempts);

            DeviceTokenServiceImpl deviceTokenService = mock(DeviceTokenServiceImpl.class);
            when(deviceTokenService.getUserDeviceTokens(anyString()))
                    .thenReturn(Map.of(PlatformType.IOS.getCode(), "ios-token-1234567890"));

            Map<Object, Object> userPushConfig = new HashMap<>();
            userPushConfig.put("userID", "userB");
            userPushConfig.put("enabled", "true");
            userPushConfig.put("maxDailyCount", "100");
            userPushConfig.put("allowDuringQuietTime", "true");

            StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
            HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);
            when(redisTemplate.opsForHash()).thenReturn(hashOps);
            when(hashOps.entries(anyString())).thenReturn(userPushConfig);

            PushProvider provider = new PushProvider() {
                @Override
                public PushResult sendPush(PushMessage pushMessage) {
                    return vendorHandler.apply(pushMessage);
                }

                @Override
                public String getProviderName() {
                    return "APNs";
                }

                @Override
                public boolean supportsPlatform(PlatformType platformType) {
                    return platformType == PlatformType.IOS;
                }

                @Override
                public boolean isAvailable() {
                    return true;
                }
            };

            OfflinePushServiceImpl offlinePushService = new OfflinePushServiceImpl(
                    List.of(provider),
                    deviceTokenService,
                    redisTemplate,
                    store,
                    executor,
                    10,
                    batchTimeoutMillis);
            MessagePushServiceImpl messagePushService = new MessagePushServiceImpl(
                    offlinePushService,
                    new PushDecisionService(),
                    store);

            Map<String, List<RouteSnapshot>> onlineRoutes = new HashMap<>();
            OnlineRouteQueryService routeQueryService = userId -> onlineRoutes.getOrDefault(userId, List.of());

            OfflinePushEventListener listener = new OfflinePushEventListener(messagePushService);
            ReflectionTestUtils.setField(listener, "onlineRouteQueryService", routeQueryService);

            return new TestHarness(nowMillis, store, onlineRoutes, userPushConfig, messagePushService, listener);
        }
    }

    /**
     * 与 {@code RedisPushStateStore} Lua 语义等价的内存租约状态机，用于确定性时钟与并发交错验证。
     */
    private static final class LeaseInMemoryPushStateStore implements PushStateStore {
        private final AtomicLong                 nowMillis;
        private final long                       leaseMillis;
        private final int                        maxAttempts;
        private final AtomicInteger              tokenSeq = new AtomicInteger();
        private final Map<String, PushAttempt>   attempts = new HashMap<>();
        private final Map<String, DeliveryState> states   = new HashMap<>();
        private final Map<String, Integer>       quotas   = new HashMap<>();

        LeaseInMemoryPushStateStore(AtomicLong nowMillis, long leaseMillis, int maxAttempts) {
            this.nowMillis = nowMillis;
            this.leaseMillis = leaseMillis;
            this.maxAttempts = maxAttempts;
        }

        @Override
        public synchronized PushClaim claimPush(String serverMsgId, String userId) {
            String key = key(serverMsgId, userId);
            DeliveryState deliveryState = states.getOrDefault(key, DeliveryState.INBOXED);
            if (deliveryState == DeliveryState.ONLINE_CONFIRMED || deliveryState == DeliveryState.READ) {
                return new PushClaim(null, deliveryState, false, ClaimStatus.ALREADY_CONFIRMED);
            }
            long now = nowMillis.get();
            PushAttempt existing = attempts.get(key);
            if (existing == null) {
                String token = "tok-" + tokenSeq.incrementAndGet();
                PushAttempt created = new PushAttempt(serverMsgId, userId, Instant.ofEpochMilli(now),
                        PushAttemptState.CLAIMED, 1, now + leaseMillis, token, null);
                attempts.put(key, created);
                return new PushClaim(created, deliveryState, false, ClaimStatus.CLAIMED);
            }
            PushAttemptState st = existing.getState();
            if (st == PushAttemptState.SUCCEEDED) {
                return new PushClaim(null, deliveryState, true, ClaimStatus.ALREADY_SUCCEEDED);
            }
            if (st == PushAttemptState.CANCELLED) {
                return new PushClaim(null, deliveryState, true, ClaimStatus.CANCELLED);
            }
            if (st == PushAttemptState.SKIPPED) {
                return new PushClaim(null, deliveryState, true, ClaimStatus.SKIPPED);
            }
            if (st == PushAttemptState.TERMINAL_FAILED) {
                return new PushClaim(null, deliveryState, true, ClaimStatus.TERMINAL_FAILED);
            }
            if (st == PushAttemptState.CLAIMED && now < existing.getLeaseUntilMillis()) {
                return new PushClaim(null, deliveryState, true, ClaimStatus.IN_FLIGHT);
            }
            if (st == PushAttemptState.AMBIGUOUS && now < existing.getLeaseUntilMillis()) {
                return new PushClaim(null, deliveryState, true, ClaimStatus.AMBIGUOUS_ACTIVE);
            }
            if (existing.getAttemptCount() >= maxAttempts) {
                PushAttempt exhausted = new PushAttempt(serverMsgId, userId, existing.getCreatedAt(),
                        PushAttemptState.TERMINAL_FAILED, existing.getAttemptCount(), 0L,
                        existing.getOwnerToken(), existing.getLastError());
                attempts.put(key, exhausted);
                states.put(key, DeliveryState.FAILED_FINAL);
                return new PushClaim(null, DeliveryState.FAILED_FINAL, true, ClaimStatus.EXHAUSTED);
            }
            String nextToken = "tok-" + tokenSeq.incrementAndGet();
            PushAttempt reclaimed = new PushAttempt(serverMsgId, userId, existing.getCreatedAt(),
                    PushAttemptState.CLAIMED, existing.getAttemptCount() + 1, now + leaseMillis, nextToken, null);
            attempts.put(key, reclaimed);
            return new PushClaim(reclaimed, deliveryState, false, ClaimStatus.CLAIMED);
        }

        @Override
        public synchronized boolean completeSuccess(String serverMsgId, String userId, String ownerToken) {
            return transition(serverMsgId, userId, ownerToken, PushAttemptState.SUCCEEDED, DeliveryState.PUSH_TRIGGERED, null) != null;
        }

        @Override
        public synchronized PushAttemptState completeRetryableFailure(String serverMsgId, String userId, String ownerToken, String errorMessage) {
            PushAttemptState settled = transition(serverMsgId, userId, ownerToken,
                    PushAttemptState.RETRYABLE_FAILED, DeliveryState.FAILED_RECOVERABLE, errorMessage);
            return settled == null ? PushAttemptState.RETRYABLE_FAILED : settled;
        }

        @Override
        public synchronized boolean completeAmbiguous(String serverMsgId, String userId, String ownerToken, String errorMessage) {
            return transition(serverMsgId, userId, ownerToken, PushAttemptState.AMBIGUOUS, DeliveryState.FAILED_RECOVERABLE, errorMessage) != null;
        }

        @Override
        public synchronized boolean completeTerminalFailure(String serverMsgId, String userId, String ownerToken, String errorMessage) {
            return transition(serverMsgId, userId, ownerToken, PushAttemptState.TERMINAL_FAILED, DeliveryState.FAILED_FINAL, errorMessage) != null;
        }

        @Override
        public synchronized boolean completeSkipped(String serverMsgId, String userId, String ownerToken, String reason) {
            return transition(serverMsgId, userId, ownerToken, PushAttemptState.SKIPPED, null, reason) != null;
        }

        private PushAttemptState transition(String serverMsgId,
                                            String userId,
                                            String ownerToken,
                                            PushAttemptState target,
                                            DeliveryState deliveryState,
                                            String errorMessage) {
            String key = key(serverMsgId, userId);
            PushAttempt current = attempts.get(key);
            if (current == null || !current.getOwnerToken().equals(ownerToken)) {
                return null;
            }
            if (current.getState() != PushAttemptState.CLAIMED && current.getState() != PushAttemptState.AMBIGUOUS) {
                return null;
            }
            PushAttemptState finalState = target;
            DeliveryState finalDelivery = deliveryState;
            if (finalState == PushAttemptState.RETRYABLE_FAILED && current.getAttemptCount() >= maxAttempts) {
                finalState = PushAttemptState.TERMINAL_FAILED;
                finalDelivery = DeliveryState.FAILED_FINAL;
            }
            long nextLease = finalState == PushAttemptState.AMBIGUOUS ? current.getLeaseUntilMillis() : 0L;
            attempts.put(key, new PushAttempt(serverMsgId, userId, current.getCreatedAt(),
                    finalState, current.getAttemptCount(), nextLease, current.getOwnerToken(), errorMessage));
            if (finalDelivery != null) {
                DeliveryState existingDelivery = states.get(key);
                if (existingDelivery != DeliveryState.ONLINE_CONFIRMED && existingDelivery != DeliveryState.READ) {
                    states.put(key, finalDelivery);
                }
            }
            return finalState;
        }

        @Override
        public synchronized void cancelAttempt(String serverMsgId, String userId) {
            String key = key(serverMsgId, userId);
            PushAttempt current = attempts.get(key);
            if (current == null) {
                attempts.put(key, new PushAttempt(serverMsgId, userId, Instant.ofEpochMilli(nowMillis.get()),
                        PushAttemptState.CANCELLED, 0, 0L, "", "cancelled"));
            } else {
                attempts.put(key, new PushAttempt(serverMsgId, userId, current.getCreatedAt(),
                        PushAttemptState.CANCELLED, current.getAttemptCount(), 0L, current.getOwnerToken(), "cancelled"));
            }
        }

        @Override
        public synchronized void recordDeliveryState(String serverMsgId, String userId, DeliveryState state) {
            states.put(key(serverMsgId, userId), state);
        }

        @Override
        public synchronized Optional<PushAttempt> findAttempt(String serverMsgId, String userId) {
            return Optional.ofNullable(attempts.get(key(serverMsgId, userId)));
        }

        @Override
        public synchronized Optional<PushAttempt> findAnyAttempt(String serverMsgId) {
            return attempts.values().stream().filter(a -> a.getServerMsgId().equals(serverMsgId)).findFirst();
        }

        @Override
        public synchronized boolean claimDailyQuota(String userId, int maxDailyCount) {
            int current = quotas.getOrDefault(userId, 0);
            if (current >= maxDailyCount) {
                return false;
            }
            quotas.put(userId, current + 1);
            return true;
        }

        @Override
        public synchronized void releaseDailyQuota(String userId) {
            quotas.computeIfPresent(userId, (k, v) -> Math.max(0, v - 1));
        }

        @Override
        public synchronized int getDailyPushCount(String userId) {
            return quotas.getOrDefault(userId, 0);
        }

        synchronized DeliveryState deliveryState(String serverMsgId, String userId) {
            return states.getOrDefault(key(serverMsgId, userId), DeliveryState.INBOXED);
        }

        private String key(String serverMsgId, String userId) {
            return serverMsgId + ":" + userId;
        }
    }
}
