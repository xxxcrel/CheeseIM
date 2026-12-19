package com.cheeseocean.im.infra.state.sequence;

import com.cheeseocean.im.common.core.store.sequence.conversation.ConversationSeqCacheResult;
import com.cheeseocean.im.common.core.store.sequence.conversation.ConversationSeqLockLostException;
import com.cheeseocean.im.common.core.store.sequence.conversation.ConversationSeqRangeState;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisScriptingCommands;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * @author xxxcrel
 */
class RedisConversationSeqCacheStoreScriptTest {

    @Test
    void allocateShouldMapMissState() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        when(redisTemplate.execute(any(), anyList(), anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn(List.of(1L, "owner-1", 100L));

        RedisConversationSeqCacheStore store = new RedisConversationSeqCacheStore(redisTemplate, 3L, 60L);

        ConversationSeqCacheResult result = store.allocate("s:u100:u200", 2, 100L);

        assertEquals(ConversationSeqRangeState.MISS, result.state());
        assertEquals("owner-1", result.ownerToken());
        assertEquals(100L, result.timestampMillis());
    }

    @Test
    void allocateShouldMapAllocatedState() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        when(redisTemplate.execute(any(), anyList(), anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn(List.of(0L, 10L, 50L, 100L));

        RedisConversationSeqCacheStore store = new RedisConversationSeqCacheStore(redisTemplate, 3L, 60L);

        ConversationSeqCacheResult result = store.allocate("s:u100:u200", 2, 100L);

        assertEquals(ConversationSeqRangeState.ALLOCATED, result.state());
        assertEquals(10L, result.currentSeq());
        assertEquals(50L, result.lastSeq());
    }

    @Test
    @SuppressWarnings("unchecked")
    void allocateBatchShouldDecodeRawUtf8ByteArraysFromEvalSha() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        RedisConnection connection = mock(RedisConnection.class);
        RedisScriptingCommands scripting = mock(RedisScriptingCommands.class);
        when(connection.scriptingCommands()).thenReturn(scripting);
        when(redisTemplate.execute(any(RedisCallback.class))).thenAnswer(inv -> {
            RedisCallback<?> callback = inv.getArgument(0);
            return callback.doInRedis(connection);
        });
        when(connection.closePipeline()).thenReturn(List.of(
                List.of(1L, "owner-miss".getBytes(StandardCharsets.UTF_8), 100L),
                List.of(3L, 50L, 50L, "owner-exhausted".getBytes(StandardCharsets.UTF_8), "200".getBytes(StandardCharsets.UTF_8))));

        RedisConversationSeqCacheStore store = new RedisConversationSeqCacheStore(redisTemplate, 3L, 60L);
        Map<String, Integer> req = new LinkedHashMap<>();
        req.put("s:u1:u2", 1);
        req.put("s:u3:u4", 2);

        Map<String, ConversationSeqCacheResult> results = store.allocateBatch(req, 100L);

        assertEquals(ConversationSeqRangeState.MISS, results.get("s:u1:u2").state());
        assertEquals("owner-miss", results.get("s:u1:u2").ownerToken());
        assertEquals(ConversationSeqRangeState.EXHAUSTED, results.get("s:u3:u4").state());
        assertEquals("owner-exhausted", results.get("s:u3:u4").ownerToken());
        assertEquals(200L, results.get("s:u3:u4").timestampMillis());
    }

    @Test
    void installShouldThrowLockLostExceptionWhenLuaReturnsConflict() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        when(redisTemplate.execute(any(), anyList(), anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn(2L);

        RedisConversationSeqCacheStore store = new RedisConversationSeqCacheStore(redisTemplate, 3L, 60L);

        Assertions.assertThrows(
                ConversationSeqLockLostException.class,
                () -> store.install("g:hot", "owner-stale", 105L, 210L, 100L));
    }
}
