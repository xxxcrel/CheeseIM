package com.cheeseocean.im.infra.state.delivery;

import com.cheeseocean.im.common.core.constants.RedisKeys;
import com.cheeseocean.im.common.core.store.delivery.DeliveryStateStore;
import com.cheeseocean.im.infra.state.conversation.RedisConversationStateStore;
import io.lettuce.core.RedisFuture;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.cluster.api.async.RedisClusterAsyncCommands;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisClusterConnection;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisScriptingCommands;
import org.springframework.data.redis.connection.ReturnType;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link RedisDeliveryStateStore} 单槽 HASH 固定字段 {@code d} 与单 RTT 热态推进回归测试。
 *
 * @author xxxcrel
 */
class RedisDeliveryStateStoreTest {

    @Test
    void defaultTtlShouldAlignWithConversationStateStore() {
        assertEquals(RedisConversationStateStore.DEFAULT_TTL_SECONDS, RedisDeliveryStateStore.DEFAULT_TTL_SECONDS);
    }

    @Test
    void advanceIfPresentShouldRemainMonotonicOnFixedFieldWithoutMaxSeqField() {
        InMemoryRedisHashEnv env = new InMemoryRedisHashEnv();
        String key = RedisKeys.userConvState("u2", "s:u1:u2");
        env.putField(key, "r", "10");
        env.putField(key, "d", "10");
        env.setTtl(key, 300_000L);

        RedisDeliveryStateStore store = new RedisDeliveryStateStore(env.redisTemplate(), 604_800L);

        DeliveryStateStore.AdvanceResult first = store.advanceIfPresent("u2", "s:u1:u2", 15L);
        assertNotNull(first);
        assertEquals(15L, first.deliveredSeq());
        assertTrue(first.changed());
        assertEquals("15", env.getField(key, "d"));
        assertEquals(604_800L, env.getTtl(key));

        DeliveryStateStore.AdvanceResult stale = store.advanceIfPresent("u2", "s:u1:u2", 12L);
        assertNotNull(stale);
        assertEquals(15L, stale.deliveredSeq());
        assertFalse(stale.changed());
        assertTrue(stale.stale());

        DeliveryStateStore.AdvanceResult duplicate = store.advanceIfPresent("u2", "s:u1:u2", 15L);
        assertNotNull(duplicate);
        assertEquals(15L, duplicate.deliveredSeq());
        assertFalse(duplicate.changed());
        assertFalse(duplicate.stale());

        DeliveryStateStore.AdvanceResult nonPositive = store.advanceIfPresent("u2", "s:u1:u2", 0L);
        assertNotNull(nonPositive);
        assertEquals(15L, nonPositive.deliveredSeq());
        assertFalse(nonPositive.changed());
        assertTrue(nonPositive.stale());
        assertEquals("15", env.getField(key, "d"));
        assertEquals("10", env.getField(key, "r"));
    }

    @Test
    void advanceIfPresentShouldReturnNullWhenDeliveredFieldIsMissing() {
        InMemoryRedisHashEnv env = new InMemoryRedisHashEnv();
        RedisDeliveryStateStore store = new RedisDeliveryStateStore(env.redisTemplate(), 604_800L);

        String coldKey = RedisKeys.userConvState("u2", "s:u1:u2");
        assertNull(store.advanceIfPresent("u2", "s:u1:u2", 8L));
        assertFalse(env.hasKey(coldKey));

        env.putField(coldKey, "r", "5");
        assertNull(store.advanceIfPresent("u2", "s:u1:u2", 8L));
        assertNull(env.getField(coldKey, "d"));
    }

    @Test
    void advanceFromPersistedShouldRestoreTheFloorAndRetainAConcurrentAdvance() {
        InMemoryRedisHashEnv env = new InMemoryRedisHashEnv();
        String key = RedisKeys.userConvState("u2", "s:u1:u2");
        env.putField(key, "r", "18");
        env.setTtl(key, 2_592_000L);

        RedisDeliveryStateStore shorterTtlStore = new RedisDeliveryStateStore(env.redisTemplate(), 604_800L);

        DeliveryStateStore.AdvanceResult restored =
                shorterTtlStore.advanceFromPersisted("u2", "s:u1:u2", 12L, 15L);
        assertEquals(new DeliveryStateStore.AdvanceResult(15L, false, true), restored);
        assertEquals("15", env.getField(key, "d"));
        assertEquals(2_592_000L, env.getTtl(key));

        env.putField(key, "d", "18");
        DeliveryStateStore.AdvanceResult stale =
                shorterTtlStore.advanceFromPersisted("u2", "s:u1:u2", 16L, 15L);
        assertEquals(new DeliveryStateStore.AdvanceResult(18L, false, true), stale);
        assertEquals("18", env.getField(key, "d"));
        assertEquals(new DeliveryStateStore.AdvanceResult(18L, false, false),
                shorterTtlStore.advanceFromPersisted("u2", "s:u1:u2", 18L, 15L));

        DeliveryStateStore.AdvanceResult next =
                shorterTtlStore.advanceFromPersisted("u2", "s:u1:u2", 19L, 15L);
        assertEquals(19L, next.deliveredSeq());
        assertTrue(next.changed());
        assertEquals("19", env.getField(key, "d"));

        assertEquals("18", env.getField(key, "r"));
        assertEquals(2_592_000L, env.getTtl(key));

        String coldKey = RedisKeys.userConvState("u3", "s:u1:u3");
        DeliveryStateStore.AdvanceResult coldAdvance =
                shorterTtlStore.advanceFromPersisted("u3", "s:u1:u3", 6L, 0L);
        assertEquals(6L, coldAdvance.deliveredSeq());
        assertTrue(coldAdvance.changed());
        assertEquals("6", env.getField(coldKey, "d"));
        assertEquals(604_800L, env.getTtl(coldKey));
    }

    @Test
    void sharedHashShouldNeverShortenLongerTtl() {
        InMemoryRedisHashEnv env = new InMemoryRedisHashEnv();
        String key = RedisKeys.userConvState("u2", "s:u1:u2");
        env.putField(key, "r", "12");
        env.putField(key, "d", "15");
        env.setTtl(key, 2_592_000L);

        RedisDeliveryStateStore shorterTtlStore = new RedisDeliveryStateStore(env.redisTemplate(), 604_800L);

        DeliveryStateStore.AdvanceResult hot = shorterTtlStore.advanceIfPresent("u2", "s:u1:u2", 20L);
        assertNotNull(hot);
        assertEquals(20L, hot.deliveredSeq());
        assertTrue(hot.changed());
        assertEquals(2_592_000L, env.getTtl(key));

        DeliveryStateStore.AdvanceResult fallback =
                shorterTtlStore.advanceFromPersisted("u2", "s:u1:u2", 22L, 0L);
        assertEquals(22L, fallback.deliveredSeq());
        assertTrue(fallback.changed());
        assertEquals(2_592_000L, env.getTtl(key));
        assertEquals("22", env.getField(key, "d"));
        assertEquals("12", env.getField(key, "r"));
    }

    @Test
    void hotAndColdDeliveryShouldPreserveExistingHashWithoutExpiry() {
        InMemoryRedisHashEnv env = new InMemoryRedisHashEnv();
        String key = RedisKeys.userConvState("u2", "s:u1:u2");
        env.putField(key, "d", "10");
        RedisDeliveryStateStore store = new RedisDeliveryStateStore(env.redisTemplate(), 604_800L);

        assertTrue(store.advanceIfPresent("u2", "s:u1:u2", 12L).changed());
        assertEquals(-1L, env.getTtl(key));
        assertTrue(store.advanceFromPersisted("u2", "s:u1:u2", 14L, 8L).changed());
        assertEquals(-1L, env.getTtl(key));
    }

    @Test
    void shouldPassSingleSlotUserConvStateKeyAndSevenDayTtlToRedisTemplate() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        List<String> expectedKeys = List.of(RedisKeys.userConvState("u2", "s:u1:u2"));
        when(redis.execute(any(), eq(expectedKeys), eq("8"), eq("10"), eq("604800")))
                .thenReturn(List.of(10L, 0L, 1L));

        RedisDeliveryStateStore store = new RedisDeliveryStateStore(redis);
        DeliveryStateStore.AdvanceResult fallbackResult =
                store.advanceFromPersisted("u2", "s:u1:u2", 8L, 10L);
        assertEquals(10L, fallbackResult.deliveredSeq());
        assertFalse(fallbackResult.changed());
        assertTrue(fallbackResult.stale());
        verify(redis).execute(any(), eq(expectedKeys), eq("8"), eq("10"), eq("604800"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void advanceIfPresentBatchShouldHandleHotHitsColdMissesNullSlotsAndMixedElementTypes() {
        StringRedisTemplate template = mock(StringRedisTemplate.class);
        RedisClusterConnection clusterConn = mock(RedisClusterConnection.class);
        RedisClusterAsyncCommands<byte[], byte[]> async = mock(RedisClusterAsyncCommands.class);
        when(clusterConn.getNativeConnection()).thenReturn(async);
        when(template.execute(any(RedisCallback.class))).thenAnswer(inv -> {
            RedisCallback<?> callback = inv.getArgument(0);
            return callback.doInRedis(clusterConn);
        });

        RedisFuture<Object> hotLong = wrapFuture(CompletableFuture.completedFuture(List.of(15L, 1L, 0L)));
        RedisFuture<Object> coldMiss = wrapFuture(CompletableFuture.completedFuture(List.of(-1L, 0L, 0L)));
        RedisFuture<Object> hotBytes = wrapFuture(CompletableFuture.completedFuture(List.of(
                "22".getBytes(StandardCharsets.UTF_8),
                "0".getBytes(StandardCharsets.UTF_8),
                "1".getBytes(StandardCharsets.UTF_8))));
        when(async.evalsha(anyString(), eq(ScriptOutputType.MULTI), any(byte[][].class), any(byte[][].class)))
                .thenReturn(hotLong, coldMiss, hotBytes);

        RedisDeliveryStateStore store = new RedisDeliveryStateStore(template, 604_800L);
        List<DeliveryStateStore.AdvanceResult> results = store.advanceIfPresentBatch(Arrays.asList(
                new DeliveryStateStore.DeliveryAdvanceInput("u1", "s:u1:u2", 15L),
                null,
                new DeliveryStateStore.DeliveryAdvanceInput("u2", "s:u1:u2", 8L),
                new DeliveryStateStore.DeliveryAdvanceInput("u3", "s:u1:u3", 20L)));

        assertEquals(4, results.size());
        assertEquals(new DeliveryStateStore.AdvanceResult(15L, true, false), results.get(0));
        assertNull(results.get(1));
        assertNull(results.get(2));
        assertEquals(new DeliveryStateStore.AdvanceResult(22L, false, true), results.get(3));
        verify(template, times(1)).execute(any(RedisCallback.class));
        verify(async, times(3)).evalsha(anyString(), eq(ScriptOutputType.MULTI), any(byte[][].class), any(byte[][].class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void advanceBatchSingleItemShouldDelegateToSingleFastPath() {
        StringRedisTemplate template = mock(StringRedisTemplate.class);
        List<String> keys = List.of(RedisKeys.userConvState("u1", "s:u1:u2"));
        when(template.execute(any(), eq(keys), eq("11"), eq("604800")))
                .thenReturn(List.of(-1L, 0L, 0L));
        when(template.execute(any(), eq(keys), eq("11"), eq("5"), eq("604800")))
                .thenReturn(List.of("11", "1", "0"));

        RedisDeliveryStateStore store = new RedisDeliveryStateStore(template, 604_800L);
        List<DeliveryStateStore.AdvanceResult> singleCold = store.advanceIfPresentBatch(
                List.of(new DeliveryStateStore.DeliveryAdvanceInput("u1", "s:u1:u2", 11L)));
        assertEquals(1, singleCold.size());
        assertNull(singleCold.get(0));

        List<DeliveryStateStore.AdvanceResult> singlePersisted = store.advanceFromPersistedBatch(
                List.of(new DeliveryStateStore.DeliveryPersistedAdvanceInput("u1", "s:u1:u2", 11L, 5L)));
        assertEquals(List.of(new DeliveryStateStore.AdvanceResult(11L, true, false)), singlePersisted);
        verify(template, never()).execute(any(RedisCallback.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void advanceFromPersistedBatchShouldUseStandalonePipelineAndChunkOverFiveHundred() {
        StringRedisTemplate template = mock(StringRedisTemplate.class);
        RedisConnection standaloneConn = mock(RedisConnection.class);
        RedisScriptingCommands scripting = mock(RedisScriptingCommands.class);
        when(standaloneConn.scriptingCommands()).thenReturn(scripting);
        when(template.execute(any(RedisCallback.class))).thenAnswer(inv -> {
            RedisCallback<?> callback = inv.getArgument(0);
            return callback.doInRedis(standaloneConn);
        });

        List<Object> firstChunkResults = new ArrayList<>(500);
        for (int i = 0; i < 500; i++) {
            firstChunkResults.add(List.of((long) (i + 1), 1L, 0L));
        }
        when(standaloneConn.closePipeline()).thenReturn(firstChunkResults);
        when(scripting.evalSha(anyString(), eq(ReturnType.MULTI), anyInt(), any(byte[][].class)))
                .thenReturn(List.of(
                        "501".getBytes(StandardCharsets.UTF_8),
                        "1".getBytes(StandardCharsets.UTF_8),
                        "0".getBytes(StandardCharsets.UTF_8)));

        List<DeliveryStateStore.DeliveryPersistedAdvanceInput> inputs = new ArrayList<>(501);
        for (int i = 0; i < 501; i++) {
            inputs.add(new DeliveryStateStore.DeliveryPersistedAdvanceInput("u" + i, "s:u:c" + i, i + 1L, i));
        }

        RedisDeliveryStateStore store = new RedisDeliveryStateStore(template, 604_800L);
        List<DeliveryStateStore.AdvanceResult> results = store.advanceFromPersistedBatch(inputs);

        assertEquals(501, results.size());
        assertEquals(new DeliveryStateStore.AdvanceResult(1L, true, false), results.get(0));
        assertEquals(new DeliveryStateStore.AdvanceResult(500L, true, false), results.get(499));
        assertEquals(new DeliveryStateStore.AdvanceResult(501L, true, false), results.get(500));
        verify(template, times(2)).execute(any(RedisCallback.class));
        verify(standaloneConn, times(1)).openPipeline();
        verify(scripting, times(501)).evalSha(anyString(), eq(ReturnType.MULTI), eq(1), any(byte[][].class));
    }

    @SuppressWarnings("unchecked")
    private static <T> RedisFuture<T> wrapFuture(CompletableFuture<T> delegate) {
        RedisFuture<T> future = mock(RedisFuture.class);
        try {
            when(future.get(anyLong(), any(TimeUnit.class))).thenAnswer(inv -> {
                try {
                    return delegate.get(inv.getArgument(0), inv.getArgument(1));
                } catch (ExecutionException e) {
                    throw e;
                }
            });
        } catch (Exception exception) {
            throw new AssertionError(exception);
        }
        return future;
    }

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
                        long requested = Long.parseLong(inv.getArgument(2));
                        String lua = script.getScriptAsString();
                        if (inv.getArguments().length == 4) {
                            return executeAdvanceIfPresentLua(lua, key, requested, Long.parseLong(inv.getArgument(3)));
                        }
                        long persisted = Long.parseLong(inv.getArgument(3));
                        long ttl = Long.parseLong(inv.getArgument(4));
                        return executeAdvanceFromPersistedLua(lua, key, requested, persisted, ttl);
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
                String lua, String key, long bounded, long persisted, long ttl) {
            assertTrue(lua.contains("redis.call('HGET', KEYS[1], 'd')"));
            assertTrue(lua.contains("math.max(current, persisted)"));

            long current = parseLongOrZero(getField(key, "d"));
            long previous = Math.max(current, persisted);
            long delivered = Math.max(previous, bounded);
            if (delivered > current) {
                long currentTtl = getTtl(key);
                putField(key, "d", String.valueOf(delivered));
                applyNonShorteningExpire(key, currentTtl, ttl);
            }
            return List.of(delivered, bounded > previous ? 1L : 0L, bounded < previous ? 1L : 0L);
        }

        private List<Long> executeAdvanceIfPresentLua(String lua, String key, long bounded, long ttl) {
            assertTrue(lua.contains("redis.call('HGET', KEYS[1], 'd')"));
            assertFalse(lua.contains("'m'"));

            String deliveredStr = getField(key, "d");
            if (deliveredStr == null) {
                return List.of(-1L, 0L, 0L);
            }
            long current = Long.parseLong(deliveredStr);
            if (bounded <= 0L) {
                return List.of(current, 0L, current > 0L ? 1L : 0L);
            }
            if (bounded <= current) {
                return List.of(current, 0L, bounded < current ? 1L : 0L);
            }
            putField(key, "d", String.valueOf(bounded));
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
