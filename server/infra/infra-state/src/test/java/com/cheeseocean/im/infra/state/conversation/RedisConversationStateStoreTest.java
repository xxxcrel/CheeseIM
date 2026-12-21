package com.cheeseocean.im.infra.state.conversation;

import com.cheeseocean.im.common.core.constants.RedisKeys;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.infra.state.config.StateStoreProperties;
import io.lettuce.core.RedisFuture;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.cluster.api.async.RedisClusterAsyncCommands;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisClusterConnection;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
    void advanceUserMaxShouldAtomicallyUpdateMaxUnreadAndTtl() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        RedisConversationStateStore store = new RedisConversationStateStore(redisTemplate, 3600L);

        store.advanceUserMaxSeq("u1", "g:crew", 11L, 1);

        verify(redisTemplate).execute(any(), eq(List.of(
                        RedisKeys.userMaxSeq("u1", "g:crew"), RedisKeys.userUnread("u1", "g:crew"))),
                eq("11"), eq("1"), eq("3600"));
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
                new ConversationStateStore.UserMaxSeqAdvance("u1", "g:crew", 11L, 1),
                new ConversationStateStore.UserMaxSeqAdvance("u2", "g:crew", 11L, 1)));

        verify(clusterConn, never()).openPipeline();
        verify(async, times(2)).evalsha(any(String.class), eq(ScriptOutputType.INTEGER), any(byte[][].class), any(byte[][].class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void scalarWritesShouldApplyConfiguredTtlAndSkipWhenDisabled() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);

        RedisConversationStateStore withTtl = new RedisConversationStateStore(redisTemplate, 604_800L);
        withTtl.setConversationMaxSeq("g:crew", 42L);
        withTtl.setUserMaxSeq("u1", "g:crew", 42L);
        withTtl.setUserReadSeq("u1", "g:crew", 40L);
        withTtl.setUnread("u1", "g:crew", 2);
        withTtl.incrementUnread("u1", "g:crew");

        verify(redisTemplate).execute(any(), eq(List.of(RedisKeys.convMaxSeq("g:crew"))), eq("42"), eq("604800"));
        verify(valueOps).set(RedisKeys.userMaxSeq("u1", "g:crew"), "42", Duration.ofSeconds(604_800L));
        verify(valueOps).set(RedisKeys.userReadSeq("u1", "g:crew"), "40", Duration.ofSeconds(604_800L));
        verify(valueOps).set(RedisKeys.userUnread("u1", "g:crew"), "2", Duration.ofSeconds(604_800L));
        verify(redisTemplate).expire(RedisKeys.userUnread("u1", "g:crew"), Duration.ofSeconds(604_800L));

        RedisConversationStateStore noTtl = new RedisConversationStateStore(redisTemplate, 0L);
        noTtl.setConversationMaxSeq("g:crew", 43L);
        verify(redisTemplate).execute(any(), eq(List.of(RedisKeys.convMaxSeq("g:crew"))), eq("43"), eq("0"));
    }

    @Test
    void advanceReadStateShouldPassAllKeysAndBootstrapValuesToSingleScript() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        List<String> keys = List.of(
                RedisKeys.userReadSeq("u1", "g:crew"),
                RedisKeys.userMaxSeq("u1", "g:crew"),
                RedisKeys.userUnread("u1", "g:crew"));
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

        verify(redisTemplate).execute(any(), eq(List.of(
                        RedisKeys.userMaxSeq("u1", "s:u1:u2"), RedisKeys.userUnread("u1", "s:u1:u2"))),
                eq("12"), eq("3600"), eq("10"), eq("10"), eq("12"));
    }

    @Test
    void advanceReadStateWithExactUnreadAndWarmInvalidateShouldUseAtomicLuaAndDelete() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        List<String> keys = List.of(
                RedisKeys.userReadSeq("u1", "g:crew"),
                RedisKeys.userMaxSeq("u1", "g:crew"),
                RedisKeys.userUnread("u1", "g:crew"));
        when(redisTemplate.execute(any(), eq(keys), eq("6"), eq("2"), eq("10"), eq("3600"), eq("2")))
                .thenReturn(List.of(6L, 2L, 1L));

        RedisConversationStateStore store = new RedisConversationStateStore(redisTemplate, 3600L);
        ConversationStateStore.ReadState result = store.advanceReadState("u1", "g:crew", 6L, 2L, 10L, 2);
        store.warmUnreadState("u1", "g:crew", 10L, 6L, 2);
        store.invalidateUnread("u1", "g:crew");

        assertEquals(6L, result.readSeq());
        assertEquals(2, result.unread());
        assertTrue(result.changed());
        verify(redisTemplate).execute(any(), eq(keys), eq("6"), eq("10"), eq("2"), eq("3600"));
        verify(redisTemplate).delete(RedisKeys.userUnread("u1", "g:crew"));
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
    void publishedProgressAndReadSeqOnlyShouldUseSingleSlotAtomicScripts() throws Exception {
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
                eq(List.of(RedisKeys.userReadSeq("u1", "g:super"),
                        RedisKeys.userMaxSeq("u1", "g:super"),
                        RedisKeys.userUnread("u1", "g:super"))),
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

        Field readOnlyField = RedisConversationStateStore.class.getDeclaredField("ADVANCE_READ_SEQ_ONLY_SCRIPT");
        readOnlyField.setAccessible(true);
        DefaultRedisScript<?> readOnlyScript = (DefaultRedisScript<?>) readOnlyField.get(null);
        assertTrue(readOnlyScript.getScriptAsString().contains("redis.call('DEL', maxKey)"),
                "超级群已读推进必须清理遗留 uc:max");
        assertTrue(readOnlyScript.getScriptAsString().contains("redis.call('DEL', unreadKey)"),
                "超级群已读推进必须清理遗留 uc:unread");
    }

    @Test
    @SuppressWarnings("unchecked")
    void pendingHistorySeqsShouldRegisterCompleteAndQueryLowestPendingSeq() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        org.springframework.data.redis.core.ZSetOperations<String, String> zsetOps =
                mock(org.springframework.data.redis.core.ZSetOperations.class);
        when(redisTemplate.opsForZSet()).thenReturn(zsetOps);
        when(zsetOps.range(RedisKeys.convPendingHistorySeqs("s:u1:u2"), 0, 0))
                .thenReturn(java.util.Set.of("102"));

        RedisConversationStateStore store = new RedisConversationStateStore(redisTemplate, 604_800L, 600L);
        store.registerPendingHistorySeqsBatch(Map.of("s:u1:u2", List.of(101L, 102L, 103L)));
        assertEquals(102L, store.getMinPendingHistorySeq("s:u1:u2"));

        store.completePendingHistorySeqsBatch(Map.of("s:u1:u2", List.of(101L, 103L)));
        verify(redisTemplate).execute(any(), eq(List.of(RedisKeys.convPendingHistorySeqs("s:u1:u2"))),
                eq("604800"), eq("101"), eq("102"), eq("103"));
        verify(redisTemplate).execute(any(), eq(List.of(RedisKeys.convPendingHistorySeqs("s:u1:u2"))),
                eq("101"), eq("103"));
    }
}

