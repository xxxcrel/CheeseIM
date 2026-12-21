package com.cheeseocean.im.postbox.listener;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.route.RouteSnapshot;
import com.cheeseocean.im.common.api.enums.DeliveryState;
import com.cheeseocean.im.common.api.enums.OfflinePushTriggerReason;
import com.cheeseocean.im.common.api.enums.PlatformType;
import com.cheeseocean.im.common.api.enums.PushAttemptState;
import com.cheeseocean.im.common.api.enums.PushOutcomeType;
import com.cheeseocean.im.common.api.event.OfflinePushEvent;
import com.cheeseocean.im.common.api.protocol.ProtoOfflinePushEventMapper;
import com.cheeseocean.im.common.core.store.route.OnlineRouteService;
import com.cheeseocean.im.postbox.entity.OfflinePushResult;
import com.cheeseocean.im.postbox.entity.PushAttempt;
import com.cheeseocean.im.postbox.entity.PushMessage;
import com.cheeseocean.im.postbox.provider.PushProvider;
import com.cheeseocean.im.postbox.service.OfflinePushService;
import com.cheeseocean.im.postbox.service.PushDecisionService;
import com.cheeseocean.im.postbox.service.impl.DeviceTokenServiceImpl;
import com.cheeseocean.im.postbox.service.impl.MessagePushServiceImpl;
import com.cheeseocean.im.postbox.service.impl.OfflinePushServiceImpl;
import com.cheeseocean.im.postbox.state.PushStateStore;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P1-02 离线推送抑制与厂商舱壁治理测试：
 * 1. 同批重复 (serverMsgId, userId) 批内去重，禁止并发抢租约触发 IN_FLIGHT 整批失败；
 * 2. 复查已重新上线用户时抑制厂商调用并记录 online_suppressed 指标；
 * 3. 慢厂商舱壁饱和时隔离健康厂商、返回 RETRYABLE_FAILED 并归还当日配额。
 */
class P102OfflinePushSuppressionTest {

    private SimpleMeterRegistry registry;

    @BeforeEach
    void setUpMetrics() {
        registry = new SimpleMeterRegistry();
        Metrics.addRegistry(registry);
    }

    @AfterEach
    void tearDownMetrics() {
        Metrics.removeRegistry(registry);
        registry.close();
    }

    @Test
    @SuppressWarnings("unchecked")
    void duplicateEventsInSameBatchShouldBeDedupedWithoutTriggeringInFlightBatchFailure() throws Exception {
        OnlineRouteService routeService = mock(OnlineRouteService.class);
        when(routeService.findByUsers(anyCollection())).thenReturn(Map.of("u2", List.of()));

        InMemoryClaimStore store = new InMemoryClaimStore();
        AtomicInteger vendorCalls = new AtomicInteger();
        CountDownLatch releaseVendor = new CountDownLatch(1);

        OfflinePushService offlinePushService = mock(OfflinePushService.class);
        when(offlinePushService.pushMessageToUser(any(), eq("u2"), any()))
                .thenAnswer(inv -> {
                    vendorCalls.incrementAndGet();
                    releaseVendor.await(150, TimeUnit.MILLISECONDS);
                    OfflinePushResult ok = OfflinePushResult.success(List.of("u2"));
                    ok.setUserOutcomes(Map.of("u2", PushOutcomeType.SUCCEEDED));
                    return ok;
                });

        MessagePushServiceImpl messagePushService = new MessagePushServiceImpl(
                offlinePushService, new PushDecisionService(), store);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            ObjectProvider<OnlineRouteService> routeProvider = mock(ObjectProvider.class);
            when(routeProvider.getIfAvailable()).thenReturn(routeService);
            ObjectProvider<Executor> executorProvider = mock(ObjectProvider.class);
            when(executorProvider.getIfAvailable()).thenReturn(pool);

            OfflinePushEventListener listener = new OfflinePushEventListener(
                    messagePushService, routeProvider, executorProvider);

            OfflinePushEvent first = buildEvent("dup-msg-1", "u2", OfflinePushTriggerReason.ROUTE_ABSENT);
            OfflinePushEvent duplicate = buildEvent("dup-msg-1", "u2", OfflinePushTriggerReason.ROUTE_ABSENT);

            byte[] p1 = ProtoOfflinePushEventMapper.toProto(first).toByteArray();
            byte[] p2 = ProtoOfflinePushEventMapper.toProto(duplicate).toByteArray();

            assertDoesNotThrow(() -> listener.onBatch(List.of(p1, p2)),
                    "同批重复离线推送事件应被批内去重，不得并发抢租约导致 IN_FLIGHT 整批失败");
            assertEquals(1, vendorCalls.get(), "重复事件只应触发一次厂商推送");
            assertEquals(1.0, registry.get("cheeseim.offline.push")
                    .tags("provider", "none", "result", "batch_dedup").counter().count());
        } finally {
            releaseVendor.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void onlineRecheckShouldRecordSuppressionMetricAndSkipVendorDispatch() throws Exception {
        OnlineRouteService routeService = mock(OnlineRouteService.class);
        when(routeService.findByUsers(anyCollection())).thenReturn(Map.of(
                "u-online", List.of(new RouteSnapshot()),
                "u-off", List.of()));
        MessagePushServiceImpl messagePushService = mock(MessagePushServiceImpl.class);
        when(messagePushService.pushOffline(any(OfflinePushEvent.class)))
                .thenReturn(PushResultHelper.ok("u-off"));

        ObjectProvider<OnlineRouteService> routeProvider = mock(ObjectProvider.class);
        when(routeProvider.getIfAvailable()).thenReturn(routeService);
        OfflinePushEventListener listener = new OfflinePushEventListener(messagePushService, routeProvider, null);

        byte[] p1 = ProtoOfflinePushEventMapper.toProto(
                buildEvent("m-on", "u-online", OfflinePushTriggerReason.ROUTE_ABSENT)).toByteArray();
        byte[] p2 = ProtoOfflinePushEventMapper.toProto(
                buildEvent("m-off", "u-off", OfflinePushTriggerReason.ROUTE_ABSENT)).toByteArray();

        listener.onBatch(List.of(p1, p2));

        assertEquals(1.0, registry.get("cheeseim.offline.push")
                .tags("provider", "none", "result", "online_suppressed").counter().count());
        verify(messagePushService, never()).pushOffline(
                org.mockito.ArgumentMatchers.<OfflinePushEvent>argThat(e -> e != null && "u-online".equals(e.getUserId())));
    }

    @Test
    @SuppressWarnings("unchecked")
    void saturatedSlowVendorBulkheadShouldIsolateHealthyVendorAndReleaseDailyQuota() throws Exception {
        DeviceTokenServiceImpl tokenService = mock(DeviceTokenServiceImpl.class);
        when(tokenService.findUserDeviceTokenEntries("u-apns-1")).thenReturn(Optional.of(List.of(
                new DeviceTokenServiceImpl.DeviceTokenEntry(PlatformType.IOS.getCode(), "apns-tok-1", "APNs"))));
        when(tokenService.findUserDeviceTokenEntries("u-apns-2")).thenReturn(Optional.of(List.of(
                new DeviceTokenServiceImpl.DeviceTokenEntry(PlatformType.IOS.getCode(), "apns-tok-2", "APNs"))));
        when(tokenService.findUserDeviceTokenEntries("u-fcm")).thenReturn(Optional.of(List.of(
                new DeviceTokenServiceImpl.DeviceTokenEntry(PlatformType.ANDROID.getCode(), "fcm-tok-1", "FCM"))));

        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);
        when(redisTemplate.opsForHash()).thenReturn(hashOps);
        when(hashOps.entries(anyString())).thenAnswer(inv -> {
            String key = inv.getArgument(0);
            return Map.of(
                    "userID", key,
                    "enabled", "true",
                    "maxDailyCount", "10",
                    "allowDuringQuietTime", "true");
        });

        PushStateStore quotaStore = mock(PushStateStore.class);
        when(quotaStore.claimDailyQuota(anyString(), anyInt())).thenReturn(true);

        CountDownLatch apnsEntered = new CountDownLatch(1);
        CountDownLatch releaseApns = new CountDownLatch(1);

        PushProvider slowApns = mock(PushProvider.class);
        when(slowApns.isAvailable()).thenReturn(true);
        when(slowApns.getProviderName()).thenReturn("APNs");
        when(slowApns.supportsPlatform(PlatformType.IOS)).thenReturn(true);
        when(slowApns.sendPush(any(PushMessage.class))).thenAnswer(inv -> {
            apnsEntered.countDown();
            releaseApns.await(3, TimeUnit.SECONDS);
            return PushProvider.PushResult.success("apns-ok", "APNs");
        });

        PushProvider fastFcm = mock(PushProvider.class);
        when(fastFcm.isAvailable()).thenReturn(true);
        when(fastFcm.getProviderName()).thenReturn("FCM");
        when(fastFcm.supportsPlatform(PlatformType.ANDROID)).thenReturn(true);
        when(fastFcm.sendPush(any(PushMessage.class)))
                .thenReturn(PushProvider.PushResult.success("fcm-ok", "FCM"));

        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            OfflinePushServiceImpl service = new OfflinePushServiceImpl(
                    List.of(slowApns, fastFcm),
                    tokenService,
                    redisTemplate,
                    quotaStore,
                    pool,
                    16,
                    5_000L,
                    1,
                    40L);

            Message msg = new Message();
            msg.setServerMsgId("srv-bulkhead");
            msg.setSenderId("u1");
            msg.setConversationId("s:u1:u2");

            CompletableFuture<OfflinePushResult> firstApns = CompletableFuture.supplyAsync(
                    () -> service.pushMessageToUser(msg, "u-apns-1"), pool);
            assertTrue(apnsEntered.await(2, TimeUnit.SECONDS));

            // 1. 同厂商第二请求在 40ms 舱壁等待后快速拒绝并归还日配额，不无限阻塞；
            OfflinePushResult rejectedApns = service.pushMessageToUser(msg, "u-apns-2");
            assertEquals(PushOutcomeType.RETRYABLE_FAILED, rejectedApns.outcomeFor("u-apns-2"));
            verify(quotaStore).releaseDailyQuota("u-apns-2");
            assertEquals(1.0, registry.get("cheeseim.offline.push")
                    .tags("provider", "APNs", "result", "bulkhead_rejected").counter().count());

            // 2. 健康厂商 FCM 不受慢 APNs 影响，立即成功完成；
            OfflinePushResult fcmResult = service.pushMessageToUser(msg, "u-fcm");
            assertEquals(PushOutcomeType.SUCCEEDED, fcmResult.outcomeFor("u-fcm"));

            releaseApns.countDown();
            assertEquals(PushOutcomeType.SUCCEEDED, firstApns.get(2, TimeUnit.SECONDS).outcomeFor("u-apns-1"));
        } finally {
            releaseApns.countDown();
            pool.shutdownNow();
        }
    }

    private static OfflinePushEvent buildEvent(String msgId, String userId, OfflinePushTriggerReason reason) {
        OfflinePushEvent event = new OfflinePushEvent();
        event.setServerMsgId(msgId);
        event.setUserId(userId);
        event.setConversationId("s:u1:" + userId);
        event.setSeq(10L);
        event.setContent("hello");
        event.setTriggerReason(reason);
        return event;
    }

    private static final class PushResultHelper {
        private static com.cheeseocean.im.common.api.dto.push.PushResult ok(String userId) {
            return com.cheeseocean.im.common.api.dto.push.PushResult.success(userId, "ok");
        }
    }

    private static final class InMemoryClaimStore implements PushStateStore {
        private final ConcurrentHashMap<String, PushAttemptState> states = new ConcurrentHashMap<>();

        @Override
        public synchronized PushClaim claimPush(String serverMsgId, String userId) {
            String key = serverMsgId + ":" + userId;
            PushAttemptState current = states.get(key);
            if (current == null) {
                states.put(key, PushAttemptState.CLAIMED);
                PushAttempt attempt = new PushAttempt(
                        serverMsgId, userId, Instant.now(), PushAttemptState.CLAIMED, 1,
                        System.currentTimeMillis() + 30_000L, "owner-1", null);
                return new PushClaim(attempt, DeliveryState.INBOXED, false, ClaimStatus.CLAIMED);
            }
            if (current == PushAttemptState.CLAIMED) {
                return new PushClaim(null, DeliveryState.INBOXED, true, ClaimStatus.IN_FLIGHT);
            }
            return new PushClaim(null, DeliveryState.PUSH_TRIGGERED, true, ClaimStatus.ALREADY_SUCCEEDED);
        }

        @Override
        public synchronized boolean completeSuccess(String serverMsgId, String userId, String ownerToken) {
            states.put(serverMsgId + ":" + userId, PushAttemptState.SUCCEEDED);
            return true;
        }

        @Override
        public void cancelAttempt(String serverMsgId, String userId) {
        }

        @Override
        public void recordDeliveryState(String serverMsgId, String userId, DeliveryState state) {
        }

        @Override
        public Optional<PushAttempt> findAttempt(String serverMsgId, String userId) {
            return Optional.empty();
        }

        @Override
        public Optional<PushAttempt> findAnyAttempt(String serverMsgId) {
            return Optional.empty();
        }

        @Override
        public boolean claimDailyQuota(String userId, int maxDailyCount) {
            return true;
        }

        @Override
        public void releaseDailyQuota(String userId) {
        }

        @Override
        public int getDailyPushCount(String userId) {
            return 0;
        }
    }
}
