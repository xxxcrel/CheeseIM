package com.cheeseocean.im.infra.state.rejection;

import com.cheeseocean.im.common.core.constants.RedisKeys;
import com.cheeseocean.im.common.core.store.rejection.SendRejectionStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link RedisSendRejectionStore} 原子写入、TTL、隔离与单发送者上限回归测试。
 *
 * @author xxxcrel
 */
class RedisSendRejectionStoreTest {

    @Test
    void shouldRecordAndFindRejectionsAtomicallyWithTtlAndIsolation() {
        InMemoryEnv env = new InMemoryEnv();
        RedisSendRejectionStore store = new RedisSendRejectionStore(env.redisTemplate(), new ObjectMapper());

        store.recordRejection("u1", "g:1", "c1", "s1", 7004, 1_000L);
        store.recordRejection("u1", "g:2", "c1", "s2", 7005, 2_000L);
        store.recordRejection("u2", "g:1", "c1", "s3", 7006, 3_000L);

        Map<String, SendRejectionStore.RejectionRecord> u1g1 =
                store.findRejections("u1", "g:1", List.of("c1", "missing"));
        assertEquals(1, u1g1.size());
        assertEquals(new SendRejectionStore.RejectionRecord("s1", 7004, 1_000L), u1g1.get("c1"));
        assertEquals(RedisSendRejectionStore.KEY_TTL_SECONDS, env.getTtl(RedisKeys.sendRejection("u1")));
        assertEquals(RedisSendRejectionStore.KEY_TTL_SECONDS, env.getTtl(RedisKeys.sendRejection("u2")));

        Map<String, SendRejectionStore.RejectionRecord> u2g1 =
                store.findRejections("u2", "g:1", List.of("c1"));
        assertEquals(new SendRejectionStore.RejectionRecord("s3", 7006, 3_000L), u2g1.get("c1"));
    }

    @Test
    void shouldEnforcePerSenderCapAndAllowOverwriteExistingField() {
        InMemoryEnv env = new InMemoryEnv();
        RedisSendRejectionStore store = new RedisSendRejectionStore(env.redisTemplate(), new ObjectMapper());

        for (int i = 0; i < RedisSendRejectionStore.MAX_ENTRIES_PER_SENDER; i++) {
            store.recordRejection("spammer", "g:1", "c" + i, "s" + i, 7004, i);
        }
        // 超出上限的新 field 被丢弃
        store.recordRejection("spammer", "g:1", "c-overflow", "s-overflow", 7004, 9_999L);
        assertFalse(store.findRejections("spammer", "g:1", List.of("c-overflow")).containsKey("c-overflow"));
        assertEquals(RedisSendRejectionStore.MAX_ENTRIES_PER_SENDER,
                env.size(RedisKeys.sendRejection("spammer")));

        // 覆盖已存在 field 仍允许
        store.recordRejection("spammer", "g:1", "c0", "s0-updated", 7005, 10_000L);
        assertEquals(new SendRejectionStore.RejectionRecord("s0-updated", 7005, 10_000L),
                store.findRejections("spammer", "g:1", List.of("c0")).get("c0"));
    }

    @Test
    void shouldIgnoreBlankInputsAndMalformedJson() {
        InMemoryEnv env = new InMemoryEnv();
        RedisSendRejectionStore store = new RedisSendRejectionStore(env.redisTemplate(), new ObjectMapper());

        store.recordRejection(" ", "g:1", "c1", "s1", 7004, 1L);
        store.recordRejection("u1", " ", "c1", "s1", 7004, 1L);
        store.recordRejection("u1", "g:1", " ", "s1", 7004, 1L);
        assertTrue(store.findRejections("u1", "g:1", List.of("c1")).isEmpty());
        assertTrue(store.findRejections("", "g:1", List.of("c1")).isEmpty());
        assertTrue(store.findRejections("u1", "g:1", List.of()).isEmpty());

        env.putRaw(RedisKeys.sendRejection("u1"), "g:1|bad", "{not-json");
        assertTrue(store.findRejections("u1", "g:1", List.of("bad")).isEmpty());
    }

    private static final class InMemoryEnv {

        private final Map<String, Map<String, String>> hashes = new HashMap<>();
        private final Map<String, Long> ttls = new HashMap<>();
        private final StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);

        @SuppressWarnings("unchecked")
        InMemoryEnv() {
            HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);
            when(redisTemplate.opsForHash()).thenReturn(hashOps);
            when(hashOps.multiGet(anyString(), anyList())).thenAnswer(inv -> {
                String key = inv.getArgument(0);
                List<Object> fields = inv.getArgument(1);
                Map<String, String> hash = hashes.getOrDefault(key, Map.of());
                List<Object> out = new ArrayList<>(fields.size());
                for (Object f : fields) {
                    out.add(hash.get(String.valueOf(f)));
                }
                return out;
            });
            when(redisTemplate.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                    .thenAnswer(inv -> {
                        List<String> keys = inv.getArgument(1);
                        String key = keys.get(0);
                        String field = inv.getArgument(2);
                        String value = inv.getArgument(3);
                        long ttl = Long.parseLong(inv.getArgument(4));
                        int maxEntries = Integer.parseInt(inv.getArgument(5));
                        Map<String, String> hash = hashes.computeIfAbsent(key, k -> new LinkedHashMap<>());
                        if (maxEntries > 0 && !hash.containsKey(field) && hash.size() >= maxEntries) {
                            return 0L;
                        }
                        hash.put(field, value);
                        long curTtl = ttls.getOrDefault(key, -2L);
                        if (ttl > 0L && (curTtl == -2L || curTtl == -1L || curTtl < ttl)) {
                            ttls.put(key, ttl);
                        }
                        return 1L;
                    });
        }

        StringRedisTemplate redisTemplate() {
            return redisTemplate;
        }

        void putRaw(String key, String field, String value) {
            hashes.computeIfAbsent(key, k -> new LinkedHashMap<>()).put(field, value);
        }

        long getTtl(String key) {
            return ttls.getOrDefault(key, -2L);
        }

        int size(String key) {
            return hashes.getOrDefault(key, Map.of()).size();
        }
    }
}
