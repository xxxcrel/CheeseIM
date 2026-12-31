package com.cheeseocean.im.infra.state.conversation;

import com.cheeseocean.im.common.core.constants.RedisKeys;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import io.lettuce.core.RedisFuture;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.cluster.api.async.RedisClusterAsyncCommands;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisClusterConnection;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisScriptingCommands;
import org.springframework.data.redis.connection.ReturnType;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
 * @author xxxcrel
 */
class RedisConversationStateStoreTest {

    @Test
    @SuppressWarnings("unchecked")
    void conversationMaxSeqAndReadSeqShouldUseConfiguredTtl() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);
        when(redisTemplate.opsForHash()).thenReturn(hashOps);
        String stateKey = RedisKeys.userConvState("u1", "g:crew");
        when(hashOps.get(stateKey, "r")).thenReturn("40");

        RedisConversationStateStore withTtl = new RedisConversationStateStore(redisTemplate, 604_800L);
        withTtl.setConversationMaxSeq("g:crew", 42L);
        assertEquals(40L, withTtl.getUserReadSeq("u1", "g:crew"));
        verify(redisTemplate).execute(any(), eq(List.of(RedisKeys.convMaxSeq("g:crew"))), eq("42"), eq("604800"));

        RedisConversationStateStore noTtl = new RedisConversationStateStore(redisTemplate, 0L);
        noTtl.setConversationMaxSeq("g:crew", 43L);
        verify(redisTemplate).execute(any(), eq(List.of(RedisKeys.convMaxSeq("g:crew"))), eq("43"), eq("0"));
        verify(redisTemplate, never()).expire(eq(stateKey), any(Duration.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void batchReadSeqShouldUseClusterSafeHashFieldCommands() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        RedisClusterConnection clusterConn = mock(RedisClusterConnection.class);
        RedisClusterAsyncCommands<byte[], byte[]> async = mock(RedisClusterAsyncCommands.class);
        when(clusterConn.getNativeConnection()).thenReturn(async);
        when(redisTemplate.execute(any(RedisCallback.class))).thenAnswer(inv -> {
            RedisCallback<?> callback = inv.getArgument(0);
            return callback.doInRedis(clusterConn);
        });

        RedisFuture<byte[]> r1 = wrapFuture(CompletableFuture.completedFuture("10".getBytes(StandardCharsets.UTF_8)));
        RedisFuture<byte[]> r2 = wrapFuture(CompletableFuture.completedFuture("8".getBytes(StandardCharsets.UTF_8)));
        when(async.hget(any(byte[].class), any(byte[].class))).thenReturn(r1, r2);

        RedisConversationStateStore store = new RedisConversationStateStore(redisTemplate, 3600L);
        List<String> convIds = List.of("s:u1:u2", "g:crew");
        assertEquals(Map.of("s:u1:u2", 10L, "g:crew", 8L), store.getUserReadSeqBatch("u1", convIds));

        verify(clusterConn, never()).openPipeline();
        verify(async, times(2)).hget(any(byte[].class), any(byte[].class));
        verify(async, never()).del(any(byte[][].class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void publishedProgressAndReadSeqOnlyLuaShouldPreserveInvariants() throws Exception {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.get(RedisKeys.convPublishedState("g:super"))).thenReturn("101:4");
        when(redisTemplate.execute(any(), eq(List.of(RedisKeys.convMaxSeq("g:super"))), eq("101"), eq("604800")))
                .thenReturn(1L);
        when(redisTemplate.execute(any(), eq(List.of(RedisKeys.convPublishedState("g:super"))),
                eq("101"), eq("4"), eq("604800")))
                .thenReturn(1L);
        when(redisTemplate.execute(any(),
                eq(List.of(RedisKeys.userConvState("u1", "g:super"))),
                eq("101"), eq("90"), eq("101"), eq("604800")))
                .thenReturn(List.of(101L, 0L, 1L));

        RedisConversationStateStore store = new RedisConversationStateStore(redisTemplate, 604_800L);
        store.advanceConversationPublished("g:super", 101L, 4L);

        ConversationStateStore.PublishedProgress progress = store.getConversationPublished("g:super");
        assertEquals(new ConversationStateStore.PublishedProgress(101L, 4L), progress);

        ConversationStateStore.ReadState readResult =
                store.advanceReadSeqOnly("u1", "g:super", 101L, 90L, 101L);
        assertEquals(101L, readResult.readSeq());
        assertTrue(readResult.changed());
        assertEquals(0, readResult.unread());

        Field pubField = RedisConversationStateStore.class.getDeclaredField("ADVANCE_PUBLISHED_STATE_SCRIPT");
        pubField.setAccessible(true);
        DefaultRedisScript<?> pubScript = (DefaultRedisScript<?>) pubField.get(null);
        assertTrue(pubScript.getScriptAsString().contains("reqSeq > curSeq"),
                "published state 脚本必须按 seq 单调推进");

        Field readOnlyField = RedisConversationStateStore.class.getDeclaredField("ADVANCE_READ_SEQ_ONLY_SCRIPT");
        readOnlyField.setAccessible(true);
        DefaultRedisScript<?> readOnlyScript = (DefaultRedisScript<?>) readOnlyField.get(null);
        String readOnlyLua = readOnlyScript.getScriptAsString();
        assertTrue(readOnlyLua.contains("redis.call('HSET', stateKey, 'r', nextReadSeq)"),
                "advanceReadSeqOnly 仅单调推进 r 字段");
        assertFalse(readOnlyLua.contains("'m'") || readOnlyLua.contains("'u'"),
                "advanceReadSeqOnly 不应再维护或依赖 m/u 字段");
    }

    @Test
    @SuppressWarnings("unchecked")
    void advanceReadSeqIfPresentShouldReturnReadStateWhenWarmAndNullWhenMissing() throws Exception {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        List<String> keys = List.of(RedisKeys.userConvState("u1", "g:crew"));
        when(redisTemplate.execute(any(), eq(keys), eq("50"), eq("60"), eq("604800")))
                .thenReturn(List.of(50L, 10L, 1L));
        when(redisTemplate.execute(any(), eq(keys), eq("40"), eq("60"), eq("604800")))
                .thenReturn(List.of(-1L, 0L, 0L));

        RedisConversationStateStore store = new RedisConversationStateStore(redisTemplate, 604_800L);
        ConversationStateStore.ReadState warm = store.advanceReadSeqIfPresent("u1", "g:crew", 50L, 60L);
        assertEquals(new ConversationStateStore.ReadState(50L, 10, true), warm);
        assertNull(store.advanceReadSeqIfPresent("u1", "g:crew", 40L, 60L));

        Field ifPresentField = RedisConversationStateStore.class.getDeclaredField("ADVANCE_READ_SEQ_IF_PRESENT_SCRIPT");
        ifPresentField.setAccessible(true);
        DefaultRedisScript<?> script = (DefaultRedisScript<?>) ifPresentField.get(null);
        String lua = script.getScriptAsString();
        assertTrue(lua.contains("if not currentReadSeq then return {-1, 0, 0} end"));
        assertTrue(lua.contains("redis.call('HSET', stateKey, 'r', nextReadSeq)"));
        assertTrue(lua.contains("redis.call('EXPIRE', stateKey, ttlSeconds)"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void getConversationPublishedBatchShouldFetchPubStateAndMaxSeqInSingleRttAndMergeSemantics() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        RedisClusterConnection clusterConn = mock(RedisClusterConnection.class);
        RedisClusterAsyncCommands<byte[], byte[]> async = mock(RedisClusterAsyncCommands.class);
        when(clusterConn.getNativeConnection()).thenReturn(async);
        when(redisTemplate.execute(any(RedisCallback.class))).thenAnswer(inv -> {
            RedisCallback<?> callback = inv.getArgument(0);
            return callback.doInRedis(clusterConn);
        });

        Map<String, String> kv = Map.of(
                RedisKeys.convPublishedState("g:equal"), "100:4",
                RedisKeys.convMaxSeq("g:equal"), "100",
                RedisKeys.convPublishedState("g:stale"), "80:3",
                RedisKeys.convMaxSeq("g:stale"), "95",
                RedisKeys.convMaxSeq("s:u1:u2"), "42",
                RedisKeys.convPublishedState("g:pubOnly"), "55:7"
        );
        when(async.get(any(byte[].class))).thenAnswer(inv -> {
            byte[] keyBytes = inv.getArgument(0);
            String key = new String(keyBytes, StandardCharsets.UTF_8);
            String val = kv.get(key);
            return wrapFuture(CompletableFuture.completedFuture(
                    val == null ? null : val.getBytes(StandardCharsets.UTF_8)));
        });

        RedisConversationStateStore store = new RedisConversationStateStore(redisTemplate, 604_800L);
        Map<String, ConversationStateStore.PublishedProgress> result = store.getConversationPublishedBatch(
                Arrays.asList("g:equal", "g:stale", "s:u1:u2", "g:pubOnly", "g:missing", "g:equal", "  ", null));

        assertEquals(Map.of(
                "g:equal", new ConversationStateStore.PublishedProgress(100L, 4L),
                "g:stale", new ConversationStateStore.PublishedProgress(95L, 0L),
                "s:u1:u2", new ConversationStateStore.PublishedProgress(42L, 0L),
                "g:pubOnly", new ConversationStateStore.PublishedProgress(55L, 7L)
        ), result);
        verify(redisTemplate, times(1)).execute(any(RedisCallback.class));
        verify(async, times(10)).get(any(byte[].class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void advanceReadSeqIfPresentBatchShouldHandleHotHitsColdMissesNullSlotsAndMixedElementTypes() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        RedisClusterConnection clusterConn = mock(RedisClusterConnection.class);
        RedisClusterAsyncCommands<byte[], byte[]> async = mock(RedisClusterAsyncCommands.class);
        when(clusterConn.getNativeConnection()).thenReturn(async);
        when(redisTemplate.execute(any(RedisCallback.class))).thenAnswer(inv -> {
            RedisCallback<?> callback = inv.getArgument(0);
            return callback.doInRedis(clusterConn);
        });

        RedisFuture<Object> hotHit = wrapFuture(CompletableFuture.completedFuture(List.of(50L, 10L, 1L)));
        RedisFuture<Object> coldMiss = wrapFuture(CompletableFuture.completedFuture(List.of(-1L, 0L, 0L)));
        RedisFuture<Object> bytesHit = wrapFuture(CompletableFuture.completedFuture(List.of(
                "30".getBytes(StandardCharsets.UTF_8),
                "0".getBytes(StandardCharsets.UTF_8),
                "0".getBytes(StandardCharsets.UTF_8))));
        when(async.evalsha(anyString(), eq(ScriptOutputType.MULTI), any(byte[][].class), any(byte[][].class)))
                .thenReturn(hotHit, coldMiss, bytesHit);

        RedisConversationStateStore store = new RedisConversationStateStore(redisTemplate, 604_800L);
        List<ConversationStateStore.ReadState> results = store.advanceReadSeqIfPresentBatch(Arrays.asList(
                new ConversationStateStore.ReadAdvanceIfPresentInput("u1", "g:1", 50L, 60L),
                null,
                new ConversationStateStore.ReadAdvanceIfPresentInput("u2", "g:2", 40L, 60L),
                new ConversationStateStore.ReadAdvanceIfPresentInput("u3", "g:3", 30L, 30L)));

        assertEquals(4, results.size());
        assertEquals(new ConversationStateStore.ReadState(50L, 10, true), results.get(0));
        assertNull(results.get(1));
        assertNull(results.get(2));
        assertEquals(new ConversationStateStore.ReadState(30L, 0, false), results.get(3));
        verify(redisTemplate, times(1)).execute(any(RedisCallback.class));
        verify(async, times(3)).evalsha(anyString(), eq(ScriptOutputType.MULTI), any(byte[][].class), any(byte[][].class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void advanceReadSeqBatchSingleItemShouldDelegateToSingleFastPath() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        List<String> keys = List.of(RedisKeys.userConvState("u1", "g:crew"));
        when(redisTemplate.execute(any(), eq(keys), eq("50"), eq("60"), eq("604800")))
                .thenReturn(List.of(-1L, 0L, 0L));
        when(redisTemplate.execute(any(), eq(keys), eq("50"), eq("20"), eq("60"), eq("604800")))
                .thenReturn(List.of("50", "10", "1"));

        RedisConversationStateStore store = new RedisConversationStateStore(redisTemplate, 604_800L);
        List<ConversationStateStore.ReadState> singleMiss = store.advanceReadSeqIfPresentBatch(
                List.of(new ConversationStateStore.ReadAdvanceIfPresentInput("u1", "g:crew", 50L, 60L)));
        assertEquals(1, singleMiss.size());
        assertNull(singleMiss.get(0));

        List<ConversationStateStore.ReadState> singleOnly = store.advanceReadSeqOnlyBatch(
                List.of(new ConversationStateStore.ReadAdvanceOnlyInput("u1", "g:crew", 50L, 20L, 60L)));
        assertEquals(List.of(new ConversationStateStore.ReadState(50L, 10, true)), singleOnly);
        verify(redisTemplate, never()).execute(any(RedisCallback.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void advanceReadSeqOnlyBatchShouldUseStandalonePipelineAndChunkOverFiveHundred() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        RedisConnection standaloneConn = mock(RedisConnection.class);
        RedisScriptingCommands scripting = mock(RedisScriptingCommands.class);
        when(standaloneConn.scriptingCommands()).thenReturn(scripting);
        when(redisTemplate.execute(any(RedisCallback.class))).thenAnswer(inv -> {
            RedisCallback<?> callback = inv.getArgument(0);
            return callback.doInRedis(standaloneConn);
        });

        List<Object> firstChunkResults = new ArrayList<>(500);
        for (int i = 0; i < 500; i++) {
            firstChunkResults.add(List.of((long) (i + 1), 2L, 1L));
        }
        when(standaloneConn.closePipeline()).thenReturn(firstChunkResults);
        when(scripting.evalSha(anyString(), eq(ReturnType.MULTI), anyInt(), any(byte[][].class)))
                .thenReturn(List.of(
                        "501".getBytes(StandardCharsets.UTF_8),
                        "0".getBytes(StandardCharsets.UTF_8),
                        "1".getBytes(StandardCharsets.UTF_8)));

        List<ConversationStateStore.ReadAdvanceOnlyInput> inputs = new ArrayList<>(501);
        for (int i = 0; i < 501; i++) {
            inputs.add(new ConversationStateStore.ReadAdvanceOnlyInput("u" + i, "g:" + i, i + 1L, i, i + 3L));
        }

        RedisConversationStateStore store = new RedisConversationStateStore(redisTemplate, 604_800L);
        List<ConversationStateStore.ReadState> results = store.advanceReadSeqOnlyBatch(inputs);

        assertEquals(501, results.size());
        assertEquals(new ConversationStateStore.ReadState(1L, 2, true), results.get(0));
        assertEquals(new ConversationStateStore.ReadState(500L, 2, true), results.get(499));
        assertEquals(new ConversationStateStore.ReadState(501L, 0, true), results.get(500));
        verify(redisTemplate, times(2)).execute(any(RedisCallback.class));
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
}
