package com.cheeseocean.im.postbox.service.impl;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.enums.PlatformType;
import com.cheeseocean.im.postbox.entity.OfflinePushResult;
import com.cheeseocean.im.postbox.entity.PushMessage;
import com.cheeseocean.im.postbox.provider.PushProvider;
import com.cheeseocean.im.postbox.state.PushStateStore;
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
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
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
        DeviceTokenServiceImpl tokenService = mock(DeviceTokenServiceImpl.class);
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

    private OfflinePushServiceImpl service(Executor executor, long timeoutMillis) {
        return new OfflinePushServiceImpl(
                List.of(),
                mock(DeviceTokenServiceImpl.class),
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
