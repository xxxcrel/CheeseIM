package com.cheeseocean.im.infra.state.delivery;

import com.cheeseocean.im.common.core.constants.RedisKeys;
import com.cheeseocean.im.common.core.store.delivery.DeliveryStateStore;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link RedisDeliveryStateStore} 单槽 HASH 合并与单 RTT 热态裁剪回归测试。
 *
 * @author xxxcrel
 */
class RedisDeliveryStateStoreTest {

    @Test
    void advanceWithinHotMaxShouldClampToHotMaxRemainMonotonicAndIsolateDevices() {
        InMemoryRedisHashEnv env = new InMemoryRedisHashEnv();
        String key = RedisKeys.userConvState("u2", "s:u1:u2");
        env.putField(key, "m", "15");
        env.putField(key, "r", "10");
        env.putField(key, "u", "5");
        env.putField(key, "d:ios", "10");
        env.putField(key, "d:android", "4");
        env.putField(key, "d:web", "0");
        env.setTtl(key, 604_800L);

        RedisDeliveryStateStore store = new RedisDeliveryStateStore(env.redisTemplate(), 2_592_000L);

        // 1. 请求超过热 m=15 时裁剪到 15，并扩展短于配置值的 TTL。
        DeliveryStateStore.AdvanceResult iosFirst = store.advanceWithinHotMax("u2", "ios", "s:u1:u2", 25L);
        assertNotNull(iosFirst);
        assertEquals(15L, iosFirst.deliveredSeq());
        assertTrue(iosFirst.changed());
        assertEquals("15", env.getField(key, "d:ios"));
        assertEquals(2_592_000L, env.getTtl(key));

        // 2. 同设备重复或乱序旧序号单调不回退。
        DeliveryStateStore.AdvanceResult iosStale = store.advanceWithinHotMax("u2", "ios", "s:u1:u2", 12L);
        assertNotNull(iosStale);
        assertEquals(15L, iosStale.deliveredSeq());
        assertFalse(iosStale.changed());
        assertTrue(iosStale.stale());

        DeliveryStateStore.AdvanceResult iosDuplicate = store.advanceWithinHotMax("u2", "ios", "s:u1:u2", 15L);
        assertNotNull(iosDuplicate);
        assertEquals(15L, iosDuplicate.deliveredSeq());
        assertFalse(iosDuplicate.changed());
        assertFalse(iosDuplicate.stale());

        // 3. 另一设备 d:android 在同一 HASH 内独立推进，不干扰 d:ios 与 r/m/u。
        DeliveryStateStore.AdvanceResult androidFirst = store.advanceWithinHotMax("u2", "android", "s:u1:u2", 9L);
        assertNotNull(androidFirst);
        assertEquals(9L, androidFirst.deliveredSeq());
        assertTrue(androidFirst.changed());
        assertEquals("15", env.getField(key, "d:ios"));
        assertEquals("9", env.getField(key, "d:android"));

        DeliveryStateStore.AdvanceResult androidSecond = store.advanceWithinHotMax("u2", "android", "s:u1:u2", 14L);
        assertNotNull(androidSecond);
        assertEquals(14L, androidSecond.deliveredSeq());
        assertTrue(androidSecond.changed());
        assertEquals("14", env.getField(key, "d:android"));

        // 4. 请求 <= 0 时不写入也不污染状态。
        DeliveryStateStore.AdvanceResult nonPositive = store.advanceWithinHotMax("u2", "web", "s:u1:u2", 0L);
        assertNotNull(nonPositive);
        assertEquals(0L, nonPositive.deliveredSeq());
        assertFalse(nonPositive.changed());
        assertEquals("0", env.getField(key, "d:web"));

        assertEquals("10", env.getField(key, "r"));
        assertEquals("15", env.getField(key, "m"));
        assertEquals("5", env.getField(key, "u"));

        env.putField(key, "m", "11");
        assertEquals(new DeliveryStateStore.AdvanceResult(15L, false, true),
                store.advanceWithinHotMax("u2", "ios", "s:u1:u2", 25L));
    }

    @Test
    void advanceWithinHotMaxShouldReturnNullWhenHotMaxOrRequestedDeviceIsMissing() {
        InMemoryRedisHashEnv env = new InMemoryRedisHashEnv();
        RedisDeliveryStateStore store = new RedisDeliveryStateStore(env.redisTemplate(), 604_800L);

        // 1. 完全冷缓存（key 不存在）返回 null 且不创建 HASH。
        String coldKey = RedisKeys.userConvState("u2", "s:u1:u2");
        assertNull(store.advanceWithinHotMax("u2", "ios", "s:u1:u2", 8L));
        assertFalse(env.hasKey(coldKey));

        env.putField(coldKey, "m", "20");
        env.putField(coldKey, "d:android", "17");
        assertNull(store.advanceWithinHotMax("u2", "ios", "s:u1:u2", 8L));
        assertNull(env.getField(coldKey, "d:ios"));
        assertEquals("17", env.getField(coldKey, "d:android"));

        // HASH 存在但无 m 字段，保留已存在的设备水位。
        String superGroupKey = RedisKeys.userConvState("u2", "ng:club");
        env.putField(superGroupKey, "r", "90");
        env.putField(superGroupKey, "d:ios", "88");
        assertNull(store.advanceWithinHotMax("u2", "ios", "ng:club", 100L));
        assertEquals("90", env.getField(superGroupKey, "r"));
        assertEquals("88", env.getField(superGroupKey, "d:ios"));
        assertNull(env.getField(superGroupKey, "m"));
    }

    @Test
    void advanceFromPersistedShouldRestoreTheFloorAndRetainAConcurrentAdvance() {
        InMemoryRedisHashEnv env = new InMemoryRedisHashEnv();
        String key = RedisKeys.userConvState("u2", "s:u1:u2");
        env.putField(key, "r", "18");
        env.putField(key, "m", "20");
        env.putField(key, "u", "2");
        env.setTtl(key, 2_592_000L);

        // 配置较短 TTL（7 天）推进时，不得缩短既有更长 TTL（30 天），且不得破坏同 HASH 的 r/m/u。
        RedisDeliveryStateStore shorterTtlStore = new RedisDeliveryStateStore(env.redisTemplate(), 604_800L);

        DeliveryStateStore.AdvanceResult restored =
                shorterTtlStore.advanceFromPersisted("u2", "ios-1", "s:u1:u2", 12L, 15L);
        assertEquals(new DeliveryStateStore.AdvanceResult(15L, false, true), restored);
        assertEquals("15", env.getField(key, "d:ios-1"));
        assertEquals(2_592_000L, env.getTtl(key));

        env.putField(key, "d:ios-1", "18");
        DeliveryStateStore.AdvanceResult stale =
                shorterTtlStore.advanceFromPersisted("u2", "ios-1", "s:u1:u2", 16L, 15L);
        assertEquals(new DeliveryStateStore.AdvanceResult(18L, false, true), stale);
        assertEquals("18", env.getField(key, "d:ios-1"));
        assertEquals(new DeliveryStateStore.AdvanceResult(18L, false, false),
                shorterTtlStore.advanceFromPersisted("u2", "ios-1", "s:u1:u2", 18L, 15L));

        DeliveryStateStore.AdvanceResult next =
                shorterTtlStore.advanceFromPersisted("u2", "ios-1", "s:u1:u2", 19L, 15L);
        assertEquals(19L, next.deliveredSeq());
        assertTrue(next.changed());
        assertEquals("19", env.getField(key, "d:ios-1"));

        assertEquals("18", env.getField(key, "r"));
        assertEquals("20", env.getField(key, "m"));
        assertEquals("2", env.getField(key, "u"));
        assertEquals(2_592_000L, env.getTtl(key));

        // 冷 key 新建时写入 d:<deviceId> 并设置 TTL。
        String coldKey = RedisKeys.userConvState("u3", "s:u1:u3");
        DeliveryStateStore.AdvanceResult coldAdvance =
                shorterTtlStore.advanceFromPersisted("u3", "android-1", "s:u1:u3", 6L, 0L);
        assertEquals(6L, coldAdvance.deliveredSeq());
        assertTrue(coldAdvance.changed());
        assertEquals("6", env.getField(coldKey, "d:android-1"));
        assertEquals(604_800L, env.getTtl(coldKey));
    }

    @Test
    void sharedHashShouldNeverShortenLongerTtlAndShouldIsolateMultiDeviceFields() {
        InMemoryRedisHashEnv env = new InMemoryRedisHashEnv();
        String key = RedisKeys.userConvState("u2", "s:u1:u2");
        env.putField(key, "m", "30");
        env.putField(key, "r", "12");
        env.putField(key, "u", "18");
        env.putField(key, "d:dev1", "15");
        env.setTtl(key, 2_592_000L);

        RedisDeliveryStateStore shorterTtlStore = new RedisDeliveryStateStore(env.redisTemplate(), 604_800L);

        // 1. 热态路径推进 d:dev1：既有 TTL（30 天）> 新配置 TTL（7 天）时不得缩短，且保留 m/r/u 与其他设备字段。
        DeliveryStateStore.AdvanceResult dev1Hot = shorterTtlStore.advanceWithinHotMax("u2", "dev1", "s:u1:u2", 20L);
        assertNotNull(dev1Hot);
        assertEquals(20L, dev1Hot.deliveredSeq());
        assertTrue(dev1Hot.changed());
        assertEquals(2_592_000L, env.getTtl(key));

        // 2. 冷态回退路径推进 d:dev2：同样不缩短既有更长 TTL，且不覆盖 d:dev1 或 m/r/u。
        DeliveryStateStore.AdvanceResult dev2Fallback =
                shorterTtlStore.advanceFromPersisted("u2", "dev2", "s:u1:u2", 14L, 0L);
        assertEquals(14L, dev2Fallback.deliveredSeq());
        assertTrue(dev2Fallback.changed());
        assertEquals(2_592_000L, env.getTtl(key));
        assertEquals("20", env.getField(key, "d:dev1"));
        assertEquals("14", env.getField(key, "d:dev2"));
        assertEquals("30", env.getField(key, "m"));
        assertEquals("12", env.getField(key, "r"));
        assertEquals("18", env.getField(key, "u"));
    }

    @Test
    void hotAndColdDeliveryShouldPreserveExistingHashWithoutExpiry() {
        InMemoryRedisHashEnv env = new InMemoryRedisHashEnv();
        String key = RedisKeys.userConvState("u2", "s:u1:u2");
        env.putField(key, "m", "20");
        env.putField(key, "d:ios", "10");
        RedisDeliveryStateStore store = new RedisDeliveryStateStore(env.redisTemplate(), 604_800L);

        assertTrue(store.advanceWithinHotMax("u2", "ios", "s:u1:u2", 12L).changed());
        assertEquals(-1L, env.getTtl(key));
        assertTrue(store.advanceFromPersisted("u2", "web", "s:u1:u2", 11L, 8L).changed());
        assertEquals(-1L, env.getTtl(key));
    }

    @Test
    void shouldPassSingleSlotUserConvStateKeyAndDeviceFieldToRedisTemplate() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        List<String> expectedKeys = List.of(RedisKeys.userConvState("u2", "s:u1:u2"));
        when(redis.execute(any(), eq(expectedKeys), eq("d:ios-1"), eq("8"), eq("10"), eq("2592000")))
                .thenReturn(List.of(10L, 0L, 1L));

        RedisDeliveryStateStore store = new RedisDeliveryStateStore(redis);
        DeliveryStateStore.AdvanceResult fallbackResult =
                store.advanceFromPersisted("u2", "ios-1", "s:u1:u2", 8L, 10L);
        assertEquals(10L, fallbackResult.deliveredSeq());
        assertFalse(fallbackResult.changed());
        assertTrue(fallbackResult.stale());
        verify(redis).execute(any(), eq(expectedKeys), eq("d:ios-1"), eq("8"), eq("10"), eq("2592000"));
    }

    /**
     * 内存单槽 HASH + TTL 模拟器，精确校验并执行 {@link RedisDeliveryStateStore} 的两条单 Key Lua 脚本。
     */
    private static final class InMemoryRedisHashEnv {

        private final Map<String, Map<String, String>> hashes = new HashMap<>();
        private final Map<String, Long> ttls = new HashMap<>();
        private final StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);

        @SuppressWarnings("unchecked")
        InMemoryRedisHashEnv() {
            when(redisTemplate.execute(any(RedisScript.class), any(List.class), any(Object[].class)))
                    .thenAnswer(inv -> {
                        RedisScript<?> script = inv.getArgument(0);
                        List<String> keys = inv.getArgument(1);
                        assertEquals(1, keys.size(), "送达状态脚本必须严格单 Key 执行以保证 Redis Cluster 零 CROSSSLOT");
                        String key = keys.get(0);
                        String field = inv.getArgument(2);
                        long requested = Long.parseLong(inv.getArgument(3));
                        String lua = script.getScriptAsString();
                        if (lua.contains("HMGET")) {
                            return executeHotMaxLua(lua, key, field, requested, Long.parseLong(inv.getArgument(4)));
                        }
                        long persisted = Long.parseLong(inv.getArgument(4));
                        long ttl = Long.parseLong(inv.getArgument(5));
                        return executeAdvanceFromPersistedLua(lua, key, field, requested, persisted, ttl);
                    });
        }

        StringRedisTemplate redisTemplate() {
            return redisTemplate;
        }

        void putField(String key, String field, String value) {
            hashes.computeIfAbsent(key, k -> new LinkedHashMap<>()).put(field, value);
            ttls.putIfAbsent(key, -1L);
        }

        String getField(String key, String field) {
            Map<String, String> hash = hashes.get(key);
            return hash == null ? null : hash.get(field);
        }

        boolean hasKey(String key) {
            Map<String, String> hash = hashes.get(key);
            return hash != null && !hash.isEmpty();
        }

        void setTtl(String key, long ttlSeconds) {
            ttls.put(key, ttlSeconds);
        }

        long getTtl(String key) {
            return ttls.getOrDefault(key, -2L);
        }

        private List<Long> executeAdvanceFromPersistedLua(
                String lua, String key, String field, long bounded, long persisted, long ttl) {
            assertTrue(lua.contains("redis.call('HGET', KEYS[1], ARGV[1])"));
            assertTrue(lua.contains("math.max(current, persisted)"));

            long current = parseLongOrZero(getField(key, field));
            long previous = Math.max(current, persisted);
            long delivered = Math.max(previous, bounded);
            if (delivered > current) {
                long currentTtl = getTtl(key);
                putField(key, field, String.valueOf(delivered));
                applyNonShorteningExpire(key, currentTtl, ttl);
            }
            return List.of(delivered, bounded > previous ? 1L : 0L, bounded < previous ? 1L : 0L);
        }

        private List<Long> executeHotMaxLua(String lua, String key, String field, long requested, long ttl) {
            assertTrue(lua.contains("redis.call('HMGET', KEYS[1], 'm', ARGV[1])"));
            assertTrue(lua.contains("if maxSeq <= 0 or not current then return {-1, 0, 0} end"));
            assertTrue(lua.contains("redis.call('HSET', KEYS[1], ARGV[1], bounded)"));

            long maxSeq = parseLongOrZero(getField(key, "m"));
            String deviceSeq = getField(key, field);
            if (maxSeq <= 0L || deviceSeq == null) {
                return List.of(-1L, 0L, 0L);
            }
            long bounded = Math.min(requested, maxSeq);
            if (bounded <= 0L) {
                return List.of(0L, 0L, 0L);
            }
            long current = Long.parseLong(deviceSeq);
            if (bounded <= current) {
                return List.of(current, 0L, bounded < current ? 1L : 0L);
            }
            putField(key, field, String.valueOf(bounded));
            applyNonShorteningExpire(key, getTtl(key), ttl);
            return List.of(bounded, 1L, 0L);
        }

        private void applyNonShorteningExpire(String key, long currentTtl, long ttl) {
            if (ttl > 0L && (currentTtl == -2L || (currentTtl >= 0L && currentTtl < ttl))) {
                setTtl(key, ttl);
            }
        }

        private static long parseLongOrZero(String raw) {
            if (raw == null || raw.isBlank()) {
                return 0L;
            }
            return Long.parseLong(raw);
        }
    }
}
