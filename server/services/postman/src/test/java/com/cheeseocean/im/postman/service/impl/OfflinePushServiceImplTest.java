package com.cheeseocean.im.postman.service.impl;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.enums.PlatformType;
import com.cheeseocean.im.postman.entity.OfflinePushResult;
import com.cheeseocean.im.postman.entity.PushMessage;
import com.cheeseocean.im.postman.provider.PushProvider;
import com.cheeseocean.im.postman.service.DeviceTokenService;
import com.cheeseocean.im.postman.state.PushStateStore;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * @author xxxcrel
 */
class OfflinePushServiceImplTest {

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
    void rejectedExecutorShouldReturnOneStableFailureWithoutRunningUserTask() {
        Executor rejectingExecutor = command -> {
            throw new RejectedExecutionException("queue full");
        };
        OfflinePushServiceImpl service = service(rejectingExecutor, 100L);

        OfflinePushResult result = service.pushMessageToUsers(message(), List.of("user-rejected"));

        assertEquals(List.of("user-rejected"), result.getFailedUsers());
        assertTrue(result.getSuccessUsers() == null || result.getSuccessUsers().isEmpty());
        assertEquals("离线推送服务繁忙", result.getUserErrors().get("user-rejected"));
        assertEquals(1.0, registry.get("cheeseim.offline.push")
                .tags("provider", "none", "result", "rejected").counter().count());
    }

    @Test
    void neverCompletingExecutorShouldTimeoutAndReturnFrozenFailureSnapshot() {
        Executor neverRuns = command -> { /* 模拟已受理但永久不执行的饱和执行器。 */ };
        OfflinePushServiceImpl service = service(neverRuns, 100L);

        OfflinePushResult result = assertTimeoutPreemptively(Duration.ofSeconds(1),
                () -> service.pushMessageToUsers(message(), List.of("user-timeout")));

        assertEquals(List.of("user-timeout"), result.getFailedUsers());
        assertTrue(result.getSuccessUsers() == null || result.getSuccessUsers().isEmpty());
        assertEquals("离线推送执行超时", result.getUserErrors().get("user-timeout"));
        assertTrue(result.getProviderResults().isEmpty());
        assertEquals(1.0, registry.get("cheeseim.offline.push")
                .tags("provider", "none", "result", "timeout").counter().count());
    }

    @Test
    @SuppressWarnings("unchecked")
    void vendorDispatchShouldRecordLowCardinalityMicrometerSuccessAndRetryableMetrics() {
        DeviceTokenService tokenService = mock(DeviceTokenService.class);
        when(tokenService.getUserDeviceTokens("user-1"))
                .thenReturn(Map.of(PlatformType.ANDROID.getCode(), "fcm-token"));

        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);
        when(redisTemplate.opsForHash()).thenReturn(hashOps);
        when(hashOps.entries(anyString())).thenReturn(Map.of(
                "userID", "user-1",
                "enabled", "true",
                "maxDailyCount", "100",
                "allowDuringQuietTime", "true"));

        PushStateStore pushStateStore = mock(PushStateStore.class);
        when(pushStateStore.claimDailyQuota(anyString(), anyInt())).thenReturn(true);

        PushProvider fcmProvider = mock(PushProvider.class);
        when(fcmProvider.isAvailable()).thenReturn(true);
        when(fcmProvider.getProviderName()).thenReturn("FCM");
        when(fcmProvider.supportsPlatform(PlatformType.ANDROID)).thenReturn(true);
        when(fcmProvider.sendPush(any(PushMessage.class)))
                .thenReturn(PushProvider.PushResult.success("msg-1"))
                .thenReturn(PushProvider.PushResult.retryableFailure("503", "unavailable"));

        OfflinePushServiceImpl service = new OfflinePushServiceImpl(
                List.of(fcmProvider),
                tokenService,
                redisTemplate,
                pushStateStore,
                Runnable::run,
                10,
                1000L);

        service.pushMessageToUsers(message(), List.of("user-1"));
        service.pushMessageToUsers(message(), List.of("user-1"));

        assertEquals(1.0, registry.get("cheeseim.offline.push")
                .tags("provider", "FCM", "result", "success").counter().count());
        assertNotNull(registry.get("cheeseim.offline.push.latency")
                .tags("provider", "FCM", "result", "success").timer());
        assertEquals(1.0, registry.get("cheeseim.offline.push")
                .tags("provider", "FCM", "result", "retryable").counter().count());
    }

    @Test
    @SuppressWarnings("unchecked")
    void vendorRoutingShouldMatchTaggedAndroidOemProviderOverDefault() {
        DeviceTokenService tokenService = mock(DeviceTokenService.class);
        when(tokenService.getUserDeviceTokenEntries("user-hw"))
                .thenReturn(List.of(new DeviceTokenService.DeviceTokenEntry(
                        PlatformType.ANDROID.getCode(), "hw-tok", "Huawei")));

        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);
        when(redisTemplate.opsForHash()).thenReturn(hashOps);
        when(hashOps.entries(anyString())).thenReturn(Map.of(
                "userID", "user-hw",
                "enabled", "true",
                "maxDailyCount", "100",
                "allowDuringQuietTime", "true"));

        PushStateStore pushStateStore = mock(PushStateStore.class);
        when(pushStateStore.claimDailyQuota(anyString(), anyInt())).thenReturn(true);

        PushProvider fcmProvider = mock(PushProvider.class);
        when(fcmProvider.isAvailable()).thenReturn(true);
        when(fcmProvider.getProviderName()).thenReturn("FCM");
        when(fcmProvider.supportsPlatform(PlatformType.ANDROID)).thenReturn(true);

        PushProvider huaweiProvider = mock(PushProvider.class);
        when(huaweiProvider.isAvailable()).thenReturn(true);
        when(huaweiProvider.getProviderName()).thenReturn("Huawei");
        when(huaweiProvider.supportsPlatform(PlatformType.ANDROID)).thenReturn(true);
        when(huaweiProvider.sendPush(any(PushMessage.class)))
                .thenReturn(PushProvider.PushResult.success("hw-msg-1", "HUAWEI"));

        OfflinePushServiceImpl service = new OfflinePushServiceImpl(
                List.of(fcmProvider, huaweiProvider),
                tokenService,
                redisTemplate,
                pushStateStore,
                Runnable::run,
                10,
                1000L,
                4,
                50L);

        OfflinePushResult result = service.pushMessageToUsers(message(), List.of("user-hw"));

        assertEquals(List.of("user-hw"), result.getSuccessUsers());
        assertEquals(1.0, registry.get("cheeseim.offline.push")
                .tags("provider", "Huawei", "result", "success").counter().count());
    }

    @Test
    @SuppressWarnings("unchecked")
    void vendorBulkheadShouldRejectSaturatedVendorWithoutBlockingHealthyVendor() throws Exception {
        DeviceTokenService tokenService = mock(DeviceTokenService.class);
        when(tokenService.getUserDeviceTokenEntries("u-slow-1"))
                .thenReturn(List.of(new DeviceTokenService.DeviceTokenEntry(
                        PlatformType.ANDROID.getCode(), "tok-1", "SlowVendor")));
        when(tokenService.getUserDeviceTokenEntries("u-slow-2"))
                .thenReturn(List.of(new DeviceTokenService.DeviceTokenEntry(
                        PlatformType.ANDROID.getCode(), "tok-2", "SlowVendor")));
        when(tokenService.getUserDeviceTokenEntries("u-fast"))
                .thenReturn(List.of(new DeviceTokenService.DeviceTokenEntry(
                        PlatformType.IOS.getCode(), "tok-3", "APNs")));

        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);
        when(redisTemplate.opsForHash()).thenReturn(hashOps);
        when(hashOps.entries(anyString())).thenReturn(Map.of(
                "userID", "u",
                "enabled", "true",
                "maxDailyCount", "100",
                "allowDuringQuietTime", "true"));

        PushStateStore pushStateStore = mock(PushStateStore.class);
        when(pushStateStore.claimDailyQuota(anyString(), anyInt())).thenReturn(true);

        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        PushProvider slowProvider = mock(PushProvider.class);
        when(slowProvider.isAvailable()).thenReturn(true);
        when(slowProvider.getProviderName()).thenReturn("SlowVendor");
        when(slowProvider.supportsPlatform(PlatformType.ANDROID)).thenReturn(true);
        when(slowProvider.sendPush(any(PushMessage.class))).thenAnswer(inv -> {
            entered.countDown();
            release.await(2, TimeUnit.SECONDS);
            return PushProvider.PushResult.success("slow-ok", "SLOW");
        });

        PushProvider apnsProvider = mock(PushProvider.class);
        when(apnsProvider.isAvailable()).thenReturn(true);
        when(apnsProvider.getProviderName()).thenReturn("APNs");
        when(apnsProvider.supportsPlatform(PlatformType.IOS)).thenReturn(true);
        when(apnsProvider.sendPush(any(PushMessage.class)))
                .thenReturn(PushProvider.PushResult.success("apns-ok", "APNS"));

        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            OfflinePushServiceImpl service = new OfflinePushServiceImpl(
                    List.of(slowProvider, apnsProvider),
                    tokenService,
                    redisTemplate,
                    pushStateStore,
                    pool,
                    10,
                    3000L,
                    1,
                    30L);

            Future<OfflinePushResult> firstSlow =
                    pool.submit(() -> service.pushMessageToUser(message(), "u-slow-1"));
            assertTrue(entered.await(2, TimeUnit.SECONDS));

            // 慢厂商并发舱壁为 1 时，第二个请求快速被拒，健康厂商 APNs 不受阻塞。
            OfflinePushResult secondSlow = service.pushMessageToUser(message(), "u-slow-2");
            OfflinePushResult fastResult = service.pushMessageToUser(message(), "u-fast");
            release.countDown();

            assertEquals(List.of("u-slow-2"), secondSlow.getFailedUsers());
            assertEquals(List.of("u-fast"), fastResult.getSuccessUsers());
            assertEquals(List.of("u-slow-1"), firstSlow.get(2, TimeUnit.SECONDS).getSuccessUsers());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void multiDeviceUserShouldDispatchAllDevicesAndEvictInvalidSecondaryToken() {
        DeviceTokenService tokenService = mock(DeviceTokenService.class);
        when(tokenService.findUserDeviceTokenEntries("user-multi"))
                .thenReturn(Optional.of(List.of(
                        new DeviceTokenService.DeviceTokenEntry(PlatformType.IOS.getCode(), "ios-tok", "APNs"),
                        new DeviceTokenService.DeviceTokenEntry(PlatformType.ANDROID.getCode(), "mi-dead-tok", "Xiaomi"))));

        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);
        when(redisTemplate.opsForHash()).thenReturn(hashOps);
        when(hashOps.entries(anyString())).thenReturn(Map.of(
                "userID", "user-multi",
                "enabled", "true",
                "maxDailyCount", "100",
                "allowDuringQuietTime", "true"));

        PushStateStore pushStateStore = mock(PushStateStore.class);
        when(pushStateStore.claimDailyQuota(anyString(), anyInt())).thenReturn(true);

        PushProvider apnsProvider = mock(PushProvider.class);
        when(apnsProvider.isAvailable()).thenReturn(true);
        when(apnsProvider.getProviderName()).thenReturn("APNs");
        when(apnsProvider.supportsPlatform(PlatformType.IOS)).thenReturn(true);
        when(apnsProvider.sendPush(any(PushMessage.class)))
                .thenReturn(PushProvider.PushResult.success("apns-1", "APNs"));

        PushProvider xiaomiProvider = mock(PushProvider.class);
        when(xiaomiProvider.isAvailable()).thenReturn(true);
        when(xiaomiProvider.getProviderName()).thenReturn("Xiaomi");
        when(xiaomiProvider.supportsPlatform(PlatformType.ANDROID)).thenReturn(true);
        when(xiaomiProvider.sendPush(any(PushMessage.class)))
                .thenReturn(PushProvider.PushResult.terminalFailure("小米推送失败: 20301 - error - invalid regid", "Xiaomi"));

        OfflinePushServiceImpl service = new OfflinePushServiceImpl(
                List.of(apnsProvider, xiaomiProvider),
                tokenService,
                redisTemplate,
                pushStateStore,
                Runnable::run,
                10,
                1000L,
                4,
                50L);

        OfflinePushResult result = service.pushMessageToUsers(message(), List.of("user-multi"));

        assertEquals(List.of("user-multi"), result.getSuccessUsers());
        verify(apnsProvider, times(1)).sendPush(any(PushMessage.class));
        verify(xiaomiProvider, times(1)).sendPush(any(PushMessage.class));
        verify(tokenService, times(1)).removeDeviceToken("user-multi", PlatformType.ANDROID.getCode());
    }

    private OfflinePushServiceImpl service(Executor executor, long timeoutMillis) {
        return new OfflinePushServiceImpl(
                List.of(),
                mock(DeviceTokenService.class),
                mock(StringRedisTemplate.class),
                mock(PushStateStore.class),
                executor,
                10,
                timeoutMillis);
    }

    private Message message() {
        Message message = new Message();
        message.setServerMsgId("message-1");
        return message;
    }
}
