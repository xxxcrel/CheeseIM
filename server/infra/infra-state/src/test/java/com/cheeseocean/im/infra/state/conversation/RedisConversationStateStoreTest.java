package com.cheeseocean.im.infra.state.conversation;

import com.cheeseocean.im.common.core.constants.RedisKeys;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.infra.state.config.StateStoreProperties;
import io.lettuce.core.RedisFuture;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.cluster.api.async.RedisClusterAsyncCommands;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisClusterConnection;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import org.springframework.data.redis.core.script.RedisScript;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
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
    void advanceUserMaxShouldAtomicallyUpdateSingleHashMaxUnreadAndTtl() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        RedisConversationStateStore store = new RedisConversationStateStore(redisTemplate, 3600L);

        store.advanceUserMaxSeq("u1", "g:crew", 11L, 1L, List.of(11L));

        verify(redisTemplate).execute(any(), eq(List.of(RedisKeys.userConvState("u1", "g:crew"))),
                eq("11"), eq("3600"), eq("1"), eq("11"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void advanceUserMaxSeqBatchShouldExecuteClusterSafeBatchWithoutPipeline() throws Exception {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        RedisClusterConnection clusterConn = mock(RedisClusterConnection.class);
        RedisClusterAsyncCommands<byte[], byte[]> async = mock(RedisClusterAsyncCommands.class);
        RedisFuture<Object> future = mock(RedisFuture.class);
        when(future.get(anyLong(), any(TimeUnit.class))).thenReturn(11L);
        when(clusterConn.getNativeConnection()).thenReturn(async);
        when(async.evalsha(any(String.class), eq(ScriptOutputType.INTEGER), any(byte[][].class), any(byte[][].class)))
                .thenReturn(future);
        when(redisTemplate.execute(any(RedisCallback.class))).thenAnswer(inv -> {
            RedisCallback<?> callback = inv.getArgument(0);
            return callback.doInRedis(clusterConn);
        });

        RedisConversationStateStore store = new RedisConversationStateStore(redisTemplate, 3600L);
        store.advanceUserMaxSeqBatch(List.of(
                new ConversationStateStore.UserMaxSeqAdvance("u1", "g:crew", 11L, 1L, List.of(11L)),
                new ConversationStateStore.UserMaxSeqAdvance("u2", "g:crew", 11L, 1L, List.of(11L))));

        verify(clusterConn, never()).openPipeline();
        verify(async, times(2)).evalsha(any(String.class), eq(ScriptOutputType.INTEGER), any(byte[][].class), any(byte[][].class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void scalarHashWritesAndReadsShouldUseSingleHashFieldsAndConfiguredTtl() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(redisTemplate.opsForHash()).thenReturn(hashOps);
        String stateKey = RedisKeys.userConvState("u1", "g:crew");
        when(hashOps.get(stateKey, "m")).thenReturn("42");
        when(hashOps.get(stateKey, "r")).thenReturn("40");
        when(hashOps.get(stateKey, "u")).thenReturn("2");

        RedisConversationStateStore withTtl = new RedisConversationStateStore(redisTemplate, 604_800L);
        withTtl.setConversationMaxSeq("g:crew", 42L);
        withTtl.setUserMaxSeq("u1", "g:crew", 42L);
        withTtl.setUserReadSeq("u1", "g:crew", 40L);
        withTtl.setUnread("u1", "g:crew", 2);
        withTtl.incrementUnread("u1", "g:crew");

        assertEquals(42L, withTtl.getUserMaxSeq("u1", "g:crew"));
        assertEquals(40L, withTtl.getUserReadSeq("u1", "g:crew"));
        assertEquals(2, withTtl.getUnread("u1", "g:crew"));
        assertEquals(Integer.valueOf(2), withTtl.getUnreadOrNull("u1", "g:crew"));

        verify(redisTemplate).execute(any(), eq(List.of(RedisKeys.convMaxSeq("g:crew"))), eq("42"), eq("604800"));
        verify(redisTemplate).execute(any(), eq(List.of(stateKey)), eq("m"), eq("42"), eq("604800"), eq("0"));
        verify(redisTemplate).execute(any(), eq(List.of(stateKey)), eq("r"), eq("40"), eq("604800"), eq("0"));
        verify(redisTemplate).execute(any(), eq(List.of(stateKey)), eq("u"), eq("2"), eq("604800"), eq("0"));
        verify(redisTemplate).execute(any(), eq(List.of(stateKey)), eq("u"), eq("1"), eq("604800"), eq("1"));

        when(hashOps.get(stateKey, "u")).thenReturn(null);
        assertNull(withTtl.getUnreadOrNull("u1", "g:crew"));
        assertEquals(0, withTtl.getUnread("u1", "g:crew"));

        RedisConversationStateStore noTtl = new RedisConversationStateStore(redisTemplate, 0L);
        noTtl.setConversationMaxSeq("g:crew", 43L);
        noTtl.setUserMaxSeq("u1", "g:crew", 43L);
        verify(redisTemplate).execute(any(), eq(List.of(RedisKeys.convMaxSeq("g:crew"))), eq("43"), eq("0"));
        verify(redisTemplate).execute(any(), eq(List.of(stateKey)), eq("m"), eq("43"), eq("0"), eq("0"));
        verify(redisTemplate, never()).expire(eq(stateKey), any(Duration.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void batchReadsAndBatchUnreadInvalidationShouldUseClusterSafeHashFieldCommands() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        RedisClusterConnection clusterConn = mock(RedisClusterConnection.class);
        RedisClusterAsyncCommands<byte[], byte[]> async = mock(RedisClusterAsyncCommands.class);
        when(clusterConn.getNativeConnection()).thenReturn(async);
        when(redisTemplate.execute(any(RedisCallback.class))).thenAnswer(inv -> {
            RedisCallback<?> callback = inv.getArgument(0);
            return callback.doInRedis(clusterConn);
        });

        RedisFuture<byte[]> m1 = wrapFuture(CompletableFuture.completedFuture("15".getBytes(StandardCharsets.UTF_8)));
        RedisFuture<byte[]> m2 = wrapFuture(CompletableFuture.completedFuture(null));
        RedisFuture<byte[]> r1 = wrapFuture(CompletableFuture.completedFuture("10".getBytes(StandardCharsets.UTF_8)));
        RedisFuture<byte[]> r2 = wrapFuture(CompletableFuture.completedFuture("8".getBytes(StandardCharsets.UTF_8)));
        RedisFuture<byte[]> u1 = wrapFuture(CompletableFuture.completedFuture("5".getBytes(StandardCharsets.UTF_8)));
        RedisFuture<byte[]> u2 = wrapFuture(CompletableFuture.completedFuture(null));
        RedisFuture<Long> delOk = wrapFuture(CompletableFuture.completedFuture(1L));

        when(async.hget(any(byte[].class), any(byte[].class))).thenReturn(m1, m2, r1, r2, u1, u2);
        when(async.hdel(any(byte[].class), any(byte[][].class))).thenReturn(delOk);

        RedisConversationStateStore store = new RedisConversationStateStore(redisTemplate, 3600L);
        List<String> convIds = List.of("s:u1:u2", "g:crew");
        assertEquals(Map.of("s:u1:u2", 15L), store.getUserMaxSeqBatch("u1", convIds));
        assertEquals(Map.of("s:u1:u2", 10L, "g:crew", 8L), store.getUserReadSeqBatch("u1", convIds));
        assertEquals(Map.of("s:u1:u2", 5), store.getUnreadOrNullBatch("u1", convIds));

        store.invalidateUnreadBatch(List.of("u1", "u2"), "g:crew");

        verify(clusterConn, never()).openPipeline();
        verify(async, times(6)).hget(any(byte[].class), any(byte[].class));
        verify(async, times(2)).hdel(any(byte[].class), any(byte[][].class));
        verify(async, never()).del(any(byte[][].class));
    }

    @Test
    void advanceReadStateShouldPassSingleHashKeyAndBootstrapValuesToScript() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        List<String> keys = List.of(RedisKeys.userConvState("u1", "g:crew"));
        when(redisTemplate.execute(any(), eq(keys), eq("9"), eq("4"), eq("8"),
                eq(String.valueOf(RedisConversationStateStore.DEFAULT_TTL_SECONDS))))
                .thenReturn(List.of(8L, 0L, 1L));

        ConversationStateStore.ReadState result = new RedisConversationStateStore(redisTemplate)
                .advanceReadState("u1", "g:crew", 9L, 4L, 8L);

        assertEquals(8L, result.readSeq());
        assertEquals(0, result.unread());
        assertTrue(result.changed());
    }

    @Test
    void advanceReadStateShouldReturnActualUnchangedCursor() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        when(redisTemplate.execute(any(), any(), eq("6"), eq("7"), eq("10"),
                eq(String.valueOf(RedisConversationStateStore.DEFAULT_TTL_SECONDS))))
                .thenReturn(List.of(7L, 3L, 0L));

        ConversationStateStore.ReadState result = new RedisConversationStateStore(redisTemplate)
                .advanceReadState("u1", "g:crew", 6L, 7L, 10L);

        assertEquals(7L, result.readSeq());
        assertEquals(3, result.unread());
        assertFalse(result.changed());
    }

    @Test
    void seqAwareAdvanceShouldPassMinBatchSeqAndUnreadSeqsToLua() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        RedisConversationStateStore store = new RedisConversationStateStore(redisTemplate, 3600L);

        store.advanceUserMaxSeq("u1", "s:u1:u2", 12L, 10L, List.of(10L, 12L));

        verify(redisTemplate).execute(any(), eq(List.of(RedisKeys.userConvState("u1", "s:u1:u2"))),
                eq("12"), eq("3600"), eq("10"), eq("10"), eq("12"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void advanceReadStateWithExactUnreadAndWarmInvalidateShouldUseSingleHashAndHdelUnreadOnly() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);
        when(redisTemplate.opsForHash()).thenReturn(hashOps);
        String stateKey = RedisKeys.userConvState("u1", "g:crew");
        List<String> keys = List.of(stateKey);
        when(redisTemplate.execute(any(), eq(keys), eq("6"), eq("2"), eq("10"), eq("3600"), eq("2")))
                .thenReturn(List.of(6L, 2L, 1L));

        RedisConversationStateStore store = new RedisConversationStateStore(redisTemplate, 3600L);
        ConversationStateStore.ReadState result = store.advanceReadState("u1", "g:crew", 6L, 2L, 10L, 2);
        store.warmUnreadState("u1", "g:crew", 10L, 6L, 2);
        store.invalidateUnread("u1", "g:crew");
        store.invalidateUnreadBatch(List.of("u2"), "g:crew");

        assertEquals(6L, result.readSeq());
        assertEquals(2, result.unread());
        assertTrue(result.changed());
        verify(redisTemplate).execute(any(), eq(keys), eq("6"), eq("10"), eq("2"), eq("3600"));
        verify(hashOps).delete(stateKey, "u");
        verify(hashOps).delete(RedisKeys.userConvState("u2", "g:crew"), "u");
        verify(redisTemplate, never()).delete(any(String.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void conversationViewReadyCasAndInvalidateShouldUseExpectedTokenAndClusterSafeBatch() throws Exception {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.get(RedisKeys.convViewReady("s:u1:u2"))).thenReturn(ConversationStateStore.VIEW_READY_VALUE);
        when(redisTemplate.execute(any(), eq(List.of(RedisKeys.convViewReady("s:u1:u2"))),
                eq("0"), eq(""), eq("R"), eq("600")))
                .thenReturn(1L);
        when(redisTemplate.execute(any(), eq(List.of(RedisKeys.convViewReady("s:u1:u2"))),
                eq("1"), eq("D:stale"), eq("R"), eq("600")))
                .thenReturn(0L);
        when(redisTemplate.execute(any(), eq(List.of(RedisKeys.convViewReady("g:crew"))),
                eq("1"), eq("R:1"), eq("R:2"), eq("600")))
                .thenReturn(1L);

        RedisConversationStateStore store = new RedisConversationStateStore(redisTemplate, 3600L, 600L);
        assertEquals(Map.of("s:u1:u2", "R"), store.getConversationViewReadyTokens(List.of("s:u1:u2")));
        assertTrue(store.markConversationViewReadyIfUnchanged("s:u1:u2", null));
        assertFalse(store.markConversationViewReadyIfUnchanged("s:u1:u2", "D:stale"));
        assertTrue(store.markConversationViewReadyIfUnchanged(
                "g:crew",
                ConversationStateStore.groupViewReadyValue(1L),
                ConversationStateStore.groupViewReadyValue(2L)));

        store.markConversationViewDeletePending("s:u1:u2");
        verify(valueOps).set(
                eq(RedisKeys.convViewReady("s:u1:u2")),
                argThat(val -> val != null && val.startsWith("DEL:") && val.length() > 4),
                eq(Duration.ofSeconds(30L)));

        store.invalidateConversationViewReady("s:u1:u2");
        verify(valueOps).set(
                eq(RedisKeys.convViewReady("s:u1:u2")),
                argThat(val -> val != null && val.startsWith("D:") && val.length() > 2),
                eq(Duration.ofSeconds(600L)));

        // 多会话 CAS 批量标记走 Redis Cluster 异步 EVALSHA，禁止 openPipeline 触发 CROSSSLOT。
        RedisClusterConnection clusterConn = mock(RedisClusterConnection.class);
        RedisClusterAsyncCommands<byte[], byte[]> async = mock(RedisClusterAsyncCommands.class);
        RedisFuture<Object> future = mock(RedisFuture.class);
        when(future.get(anyLong(), any(TimeUnit.class))).thenReturn(1L);
        when(clusterConn.getNativeConnection()).thenReturn(async);
        when(async.evalsha(any(String.class), eq(ScriptOutputType.INTEGER), any(byte[][].class), any(byte[][].class)))
                .thenReturn(future);
        when(redisTemplate.execute(any(RedisCallback.class))).thenAnswer(inv -> {
            RedisCallback<?> callback = inv.getArgument(0);
            return callback.doInRedis(clusterConn);
        });
        List<ConversationStateStore.ViewReadyCasUpdate> updates = List.of(
                new ConversationStateStore.ViewReadyCasUpdate("s:u1:u2", "P:1", ConversationStateStore.VIEW_READY_VALUE),
                new ConversationStateStore.ViewReadyCasUpdate("s:u3:u4", "D:prev", ConversationStateStore.VIEW_READY_VALUE));
        store.markConversationViewsReadyIfUnchanged(updates);

        verify(clusterConn, never()).openPipeline();
        verify(async, times(2)).evalsha(any(String.class), eq(ScriptOutputType.INTEGER), any(byte[][].class), any(byte[][].class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void claimProbeTokensAndIndependentViewReadyTtlShouldProtectAgainstAbaAndDowngrade() throws Exception {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        when(redisTemplate.execute(any(), eq(List.of(RedisKeys.convViewReady("s:u1:u2"))),
                argThat(v -> v instanceof String s && s.startsWith("P:")), eq("60")))
                .thenReturn("P:claimed-1");

        RedisConversationStateStore store = new RedisConversationStateStore(redisTemplate, 604_800L, 600L);
        assertEquals("P:claimed-1", store.claimConversationViewProbeTokenIfAbsent("s:u1:u2"));

        // 批量冷探针同样走 Redis Cluster 安全异步 EVALSHA。
        RedisClusterConnection clusterConn = mock(RedisClusterConnection.class);
        RedisClusterAsyncCommands<byte[], byte[]> async = mock(RedisClusterAsyncCommands.class);
        RedisFuture<Object> future1 = mock(RedisFuture.class);
        RedisFuture<Object> future2 = mock(RedisFuture.class);
        when(future1.get(anyLong(), any(TimeUnit.class)))
                .thenReturn("P:tok-1".getBytes(StandardCharsets.UTF_8));
        when(future2.get(anyLong(), any(TimeUnit.class)))
                .thenReturn("D:existing".getBytes(StandardCharsets.UTF_8));
        when(clusterConn.getNativeConnection()).thenReturn(async);
        when(async.evalsha(any(String.class), eq(ScriptOutputType.VALUE), any(byte[][].class), any(byte[][].class)))
                .thenReturn(future1, future2);
        when(redisTemplate.execute(any(RedisCallback.class))).thenAnswer(inv -> {
            RedisCallback<?> callback = inv.getArgument(0);
            return callback.doInRedis(clusterConn);
        });

        Map<String, String> claimed = store.claimConversationViewProbeTokensIfAbsent(List.of("s:u1:u2", "s:u3:u4"));
        assertEquals(Map.of("s:u1:u2", "P:tok-1", "s:u3:u4", "D:existing"), claimed);
        verify(clusterConn, never()).openPipeline();

        // 验证默认配置中 conv:view_ready 拥有独立于 7 天热水位的 600 秒 TTL，且 Lua 脚本阻断 DEL:* 与群版本降级。
        StateStoreProperties props = new StateStoreProperties();
        assertEquals(604_800L, props.getConversation().getTtlSeconds());
        assertEquals(600L, props.getConversation().getViewReadyTtlSeconds());

        Field casField = RedisConversationStateStore.class.getDeclaredField("MARK_VIEW_READY_CAS_SCRIPT");
        casField.setAccessible(true);
        DefaultRedisScript<?> casScript = (DefaultRedisScript<?>) casField.get(null);
        String lua = casScript.getScriptAsString();
        assertTrue(lua.contains("'DEL:'"), "CAS Lua 必须显式阻断 DEL:* 删除进行中占位");
        assertTrue(lua.contains("curVer > targetVer"), "CAS Lua 必须阻止低版本 R:<v1> 覆写高版本 R:<v2>");
    }

    @Test
    @SuppressWarnings("unchecked")
    void publishedProgressAndSingleHashLuaScriptsShouldPreserveAllInvariants() throws Exception {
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

        RedisConversationStateStore store = new RedisConversationStateStore(redisTemplate, 604_800L, 600L);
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

        Field advanceMaxField = RedisConversationStateStore.class.getDeclaredField("ADVANCE_USER_MAX_SEQ_AWARE_SCRIPT");
        advanceMaxField.setAccessible(true);
        DefaultRedisScript<?> advanceMaxScript = (DefaultRedisScript<?>) advanceMaxField.get(null);
        String advanceMaxLua = advanceMaxScript.getScriptAsString();
        assertTrue(advanceMaxLua.contains("HMGET") && advanceMaxLua.contains("HINCRBY"),
                "advanceUserMaxSeq 必须在单 HASH 上执行 HMGET m u 与 HINCRBY u");
        assertFalse(advanceMaxLua.contains("minBatchSeq == 1"),
                "冷缓存严禁按 minBatchSeq == 1 推断写入 u，必须保持 u 缺失以触发回源精确重算");

        Field readStateField = RedisConversationStateStore.class.getDeclaredField("ADVANCE_READ_STATE_SCRIPT");
        readStateField.setAccessible(true);
        DefaultRedisScript<?> readStateScript = (DefaultRedisScript<?>) readStateField.get(null);
        String readStateLua = readStateScript.getScriptAsString();
        assertTrue(readStateLua.contains("HMGET") && readStateLua.contains("HDEL"),
                "advanceReadState 必须在单 HASH 上执行 HMGET r m u 并按需 HDEL u");

        Field readOnlyField = RedisConversationStateStore.class.getDeclaredField("ADVANCE_READ_SEQ_ONLY_SCRIPT");
        readOnlyField.setAccessible(true);
        DefaultRedisScript<?> readOnlyScript = (DefaultRedisScript<?>) readOnlyField.get(null);
        assertTrue(readOnlyScript.getScriptAsString().contains("redis.call('HDEL', stateKey, 'm', 'u')"),
                "超级群已读推进必须清理遗留字段 m 与 u 且保留 r");
    }

    @Test
    @SuppressWarnings("unchecked")
    void coldSparseReplayWithMinBatchSeqOneShouldOnlyAdvanceMaxAndKeepUnreadMissing() {
        Map<String, Map<String, String>> hashes = new HashMap<>();
        Map<String, Long> ttls = new HashMap<>();
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        when(redisTemplate.execute(any(RedisScript.class), any(List.class), any(Object[].class)))
                .thenAnswer(inv -> {
                    RedisScript<?> script = inv.getArgument(0);
                    List<String> keys = inv.getArgument(1);
                    Object[] varargs = new Object[inv.getArguments().length - 2];
                    System.arraycopy(inv.getArguments(), 2, varargs, 0, varargs.length);
                    return simulateAdvanceUserMaxSeqAwareLua(
                            script.getScriptAsString(), hashes, ttls, keys.get(0), varargs);
                });

        RedisConversationStateStore store = new RedisConversationStateStore(redisTemplate, 3600L);
        String stateKey = RedisKeys.userConvState("u1", "s:u1:u2");

        // 1. 冷缓存下稀疏重放批次 [1, 11]（minBatchSeq=1, maxSeq=11, unreadSeqs=[1, 11]）：只写 m=11，u 必须保持缺失（绝不写 u=2）。
        store.advanceUserMaxSeq("u1", "s:u1:u2", 11L, 1L, List.of(1L, 11L));
        Map<String, String> coldState = hashes.get(stateKey);
        assertEquals("11", coldState.get("m"));
        assertFalse(coldState.containsKey("u"), "冷缓存推进 maxSeq 时不得按 minBatchSeq == 1 推断写入虚假未读数");
        assertEquals(3600L, ttls.get(stateKey));

        // 2. 仍处于未读缺失态时后续消息到达（maxSeq=12, unreadSeqs=[12]）：继续推进 m=12，u 依然保持缺失等待同步回源重算。
        store.advanceUserMaxSeq("u1", "s:u1:u2", 12L, 12L, List.of(12L));
        assertEquals("12", coldState.get("m"));
        assertFalse(coldState.containsKey("u"));

        // 3. 回源预热可信未读基线后（例如历史精确未读 9 条），新批次 [12, 13, 15] 仅对 > 12 的新 seq 增量累加 +2 -> 11。
        coldState.put("u", "9");
        store.advanceUserMaxSeq("u1", "s:u1:u2", 15L, 12L, List.of(12L, 13L, 15L));
        assertEquals("15", coldState.get("m"));
        assertEquals("11", coldState.get("u"));
    }

    @Test
    void advanceReadWithinHotMaxShouldReturnResultOrNullAndPreserveNonShorteningTtl() throws Exception {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        String key = RedisKeys.userConvState("u1", "g:crew");
        when(redisTemplate.execute(any(), eq(List.of(key)), eq("10"), eq("1"), eq("3600")))
                .thenReturn(List.of(10L, 0L, 1L, 10L));
        when(redisTemplate.execute(any(), eq(List.of(key)), eq("6"), eq("1"), eq("3600")))
                .thenReturn(List.of(6L, 4L, 1L, 10L));
        when(redisTemplate.execute(any(), eq(List.of(key)), eq("3"), eq("1"), eq("3600")))
                .thenReturn(List.of(6L, 0L, 0L, 10L));
        when(redisTemplate.execute(any(), eq(List.of(key)), eq("6"), eq("0"), eq("3600")))
                .thenReturn(null);

        RedisConversationStateStore store = new RedisConversationStateStore(redisTemplate, 3600L);

        ConversationStateStore.HotReadAdvanceResult caughtUp =
                store.advanceReadWithinHotMax("u1", "g:crew", 10L, true);
        assertEquals(10L, caughtUp.knownMaxSeq());
        assertEquals(10L, caughtUp.state().readSeq());
        assertEquals(0, caughtUp.state().unread());
        assertTrue(caughtUp.state().changed());

        ConversationStateStore.HotReadAdvanceResult groupPartial =
                store.advanceReadWithinHotMax("u1", "g:crew", 6L, true);
        assertEquals(6L, groupPartial.state().readSeq());
        assertEquals(4, groupPartial.state().unread());
        assertTrue(groupPartial.state().changed());

        ConversationStateStore.HotReadAdvanceResult outOfOrder =
                store.advanceReadWithinHotMax("u1", "g:crew", 3L, true);
        assertEquals(6L, outOfOrder.state().readSeq());
        assertEquals(0, outOfOrder.state().unread());
        assertFalse(outOfOrder.state().changed());

        assertNull(store.advanceReadWithinHotMax("u1", "g:crew", 6L, false));
        assertNull(store.advanceReadWithinHotMax("u1", "g:crew", 0L, true));

        Field scriptField = RedisConversationStateStore.class.getDeclaredField("ADVANCE_READ_WITHIN_HOT_MAX_SCRIPT");
        scriptField.setAccessible(true);
        DefaultRedisScript<?> script = (DefaultRedisScript<?>) scriptField.get(null);
        String lua = script.getScriptAsString();
        assertTrue(lua.contains("if not currentRead or not hotMax"), "缺失已读基线应回源");
        assertTrue(lua.indexOf("if target <= currentRead") < lua.indexOf("redis.call('HSET'"));
        assertTrue(lua.contains("redis.call('HDEL', stateKey, 'u')"), "群部分已读应失效精确未读");
        assertTrue(lua.contains("HMGET") && lua.contains("curTtl < ttlSeconds"),
                "advanceReadWithinHotMax Lua 必须单 HASH 读取且仅在 TTL 不足时续期");
    }

    /**
     * 严格对齐 ADVANCE_USER_MAX_SEQ_AWARE_SCRIPT Lua 语义并校验脚本分支结构，模拟内存 HASH 演进。
     */
    private static Long simulateAdvanceUserMaxSeqAwareLua(
            String lua,
            Map<String, Map<String, String>> hashes,
            Map<String, Long> ttls,
            String stateKey,
            Object[] argv) {
        assertFalse(lua.contains("HSET', stateKey, 'u'"),
                "ADVANCE_USER_MAX_SEQ_AWARE_SCRIPT 不得包含直接 HSET 'u' 的推断分支");
        assertTrue(lua.contains("if rawUnread ~= false and rawUnread ~= nil then"),
                "ADVANCE_USER_MAX_SEQ_AWARE_SCRIPT 必须仅在 rawUnread 存在时更新未读数");

        long requested = Long.parseLong(String.valueOf(argv[0]));
        long ttlSeconds = Long.parseLong(String.valueOf(argv[1]));
        Map<String, String> hash = hashes.get(stateKey);
        String rawMax = hash == null ? null : hash.get("m");
        String rawUnread = hash == null ? null : hash.get("u");
        long current = rawMax == null ? 0L : Long.parseLong(rawMax);
        if (requested <= current) {
            if (ttlSeconds > 0L && hash != null && !hash.isEmpty()) {
                ttls.merge(stateKey, ttlSeconds, Math::max);
            }
            return current;
        }
        Map<String, String> target = hashes.computeIfAbsent(stateKey, k -> new LinkedHashMap<>());
        target.put("m", String.valueOf(requested));
        long delta = 0L;
        for (int i = 3; i < argv.length; i++) {
            long seq = Long.parseLong(String.valueOf(argv[i]));
            if (seq > current) {
                delta++;
            }
        }
        if (rawUnread != null && delta > 0L) {
            long nextUnread = Long.parseLong(rawUnread) + delta;
            target.put("u", String.valueOf(nextUnread));
        }
        if (ttlSeconds > 0L) {
            ttls.merge(stateKey, ttlSeconds, Math::max);
        }
        return requested;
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
