package com.cheeseocean.im.infra.state.auth;

import com.cheeseocean.im.common.core.constants.RedisKeys;
import com.cheeseocean.im.common.core.store.auth.TokenRevocationStore;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 验证 Redis 单槽 IM Token 撤销状态读取与 Lua 原子更新契约。
 *
 * @author xxxcrel
 */
class RedisTokenRevocationStoreTest {

    @Test
    @SuppressWarnings("unchecked")
    void checkShouldParseBannedWatermarksAndActiveJtiViaTargetedHmget() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);
        when(redisTemplate.opsForHash()).thenReturn(hashOps);

        String key = RedisKeys.tokenRevocation("u100");
        long futureExpire = System.currentTimeMillis() + 60_000L;
        when(hashOps.multiGet(eq(key), eq(List.of("banned", "all_before", "dev:ios-1", "jti:jti-active"))))
                .thenReturn(Arrays.asList("1", "1700000000000", "1700000005000", String.valueOf(futureExpire)));
        when(hashOps.multiGet(eq(key), eq(List.of("banned", "all_before", "dev:android-2", "jti:jti-expired"))))
                .thenReturn(Arrays.asList("1", "1700000000000", null, "1000"));

        RedisTokenRevocationStore store = new RedisTokenRevocationStore(redisTemplate, 86_400L);
        TokenRevocationStore.RevocationStatus active = store.check("u100", "ios-1", "jti-active");
        assertTrue(active.banned());
        assertEquals(1700000000000L, active.revokedBeforeMs());
        assertEquals(1700000005000L, active.deviceRevokedBeforeMs());
        assertTrue(active.jtiRevoked());

        TokenRevocationStore.RevocationStatus expired = store.check("u100", "android-2", "jti-expired");
        assertEquals(0L, expired.deviceRevokedBeforeMs());
        assertFalse(expired.jtiRevoked());
    }

    @Test
    @SuppressWarnings("unchecked")
    void mutationsShouldExecuteSingleKeyLuaScripts() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        RedisTokenRevocationStore store = new RedisTokenRevocationStore(redisTemplate, 86_400L);
        String key = RedisKeys.tokenRevocation("u100");

        store.setBanned("u100", true, 12345L);
        verify(redisTemplate).execute(any(RedisScript.class), eq(List.of(key)), eq("1"), eq("12345"), eq("86400"));

        store.revokeAllBefore("u100", 23456L);
        verify(redisTemplate).execute(any(RedisScript.class), eq(List.of(key)), eq("all_before"), eq("23456"), eq("86400"));

        store.revokeDeviceBefore("u100", "dev-1", 34567L);
        verify(redisTemplate).execute(any(RedisScript.class), eq(List.of(key)), eq("dev:dev-1"), eq("34567"), eq("86400"));

        org.mockito.ArgumentCaptor<RedisScript<Long>> scriptCaptor = org.mockito.ArgumentCaptor.forClass(RedisScript.class);
        org.mockito.ArgumentCaptor<Object> expireCaptor = org.mockito.ArgumentCaptor.forClass(Object.class);
        org.mockito.ArgumentCaptor<Object> nowCaptor = org.mockito.ArgumentCaptor.forClass(Object.class);
        store.revokeJti("u100", "jti-99", 3600L);
        verify(redisTemplate).execute(
                scriptCaptor.capture(),
                eq(List.of(key)),
                eq("jti:jti-99"),
                expireCaptor.capture(),
                eq("86400"),
                nowCaptor.capture());
        String script = scriptCaptor.getValue().getScriptAsString();
        assertTrue(script.contains("HLEN") && script.contains("HDEL"),
                "revokeJti Lua 脚本需清理已过期 jti 字段以防 Hash 无限膨胀");
        assertTrue(Long.parseLong(String.valueOf(expireCaptor.getValue()))
                > Long.parseLong(String.valueOf(nowCaptor.getValue())));
    }
}
