package com.cheeseocean.im.postbox.service.impl;

import com.cheeseocean.im.common.api.enums.PlatformType;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 验证活跃设备 Token 读取时的节流续期行为。
 *
 * @author xxxcrel
 */
class DeviceTokenServiceImplTest {

    @Test
    @SuppressWarnings("unchecked")
    void activeUserLookupShouldRefreshTokenTtlOnceWithinThrottleWindow() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redisTemplate.opsForHash()).thenReturn(hashOps);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);

        when(hashOps.entries("cheese_im:user_device_token:user-active")).thenReturn(Map.of(
                String.valueOf(PlatformType.IOS.getCode()), "ios-tok-active",
                "vendor:" + PlatformType.IOS.getCode(), "APNs"));

        DeviceTokenServiceImpl service = new DeviceTokenServiceImpl(redisTemplate, 30);

        List<DeviceTokenServiceImpl.DeviceTokenEntry> first = service.getUserDeviceTokenEntries("user-active");
        List<DeviceTokenServiceImpl.DeviceTokenEntry> second = service.getUserDeviceTokenEntries("user-active");

        assertEquals(1, first.size());
        assertEquals(1, second.size());
        verify(redisTemplate, times(1)).expire("cheese_im:user_device_token:user-active", Duration.ofDays(30));
        verify(redisTemplate, times(1)).expire("cheese_im:device_token:ios-tok-active", Duration.ofDays(37));
        verify(valueOps, times(1)).set(
                eq("cheese_im:token_active_time:ios-tok-active"), anyString(), eq(Duration.ofDays(37)));
    }
}
