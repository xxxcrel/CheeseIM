package com.cheeseocean.im.postbox.state;

import com.cheeseocean.im.common.api.enums.DeliveryState;
import com.cheeseocean.im.common.api.enums.PushAttemptState;
import com.cheeseocean.im.postbox.entity.PushAttempt;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 验证 {@link RedisPushStateStore} 的单 key Lua 租约状态机、ownerToken 围栏、模糊结果保留去重与旧格式兼容。
 *
 * @author xxxcrel
 */
class RedisPushStateStoreTest {

    private static final Instant FIXED_TIME = Instant.ofEpochMilli(1_700_000_000_000L);

    @Test
    @SuppressWarnings("unchecked")
    void claimPushShouldExecuteSingleKeyLeaseLuaAndReturnOwnerTokenAndDeadline() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        RedisPushStateStore store = new RedisPushStateStore(
                redisTemplate, 86400L, 30_000L, 3,
                Clock.fixed(FIXED_TIME, ZoneOffset.UTC), () -> "owner-1");

        long expectedLeaseUntil = FIXED_TIME.toEpochMilli() + 30_000L;
        when(redisTemplate.execute(any(RedisScript.class), anyList(),
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(List.of(1L, "INBOXED", "CLAIMED", 1L, "owner-1", expectedLeaseUntil,
                        Long.toString(FIXED_TIME.toEpochMilli())));

        PushStateStore.PushClaim claim = store.claimPush("msg-1", "user-1");

        assertTrue(claim.claimed());
        assertEquals(PushStateStore.ClaimStatus.CLAIMED, claim.status());
        assertNotNull(claim.claimedAttempt());
        assertEquals("owner-1", claim.claimedAttempt().getOwnerToken());
        assertEquals(1, claim.claimedAttempt().getAttemptCount());
        assertEquals(expectedLeaseUntil, claim.claimedAttempt().getLeaseUntilMillis());
        assertEquals(PushAttemptState.CLAIMED, claim.claimedAttempt().getState());

        ArgumentCaptor<RedisScript<List<?>>> scriptCaptor = ArgumentCaptor.captor();
        verify(redisTemplate).execute(scriptCaptor.capture(), eq(List.of("cheese_im:push_state:msg-1")),
                eq("attempt:user-1"), eq("state:user-1"),
                eq(Long.toString(FIXED_TIME.toEpochMilli())), eq("86400"),
                eq("INBOXED"), eq("ONLINE_CONFIRMED"), eq("READ"),
                eq(Long.toString(expectedLeaseUntil)), eq("owner-1"), eq("3"), eq("FAILED_FINAL"));

        String lua = scriptCaptor.getValue().getScriptAsString();
        assertFalse(lua.contains("HDEL"), "claimPush Lua 不得删除去重 attempt 字段");
        assertTrue(lua.contains("AMBIGUOUS_ACTIVE"), "模糊结果在租约期内必须受保护");
        assertTrue(lua.contains("IN_FLIGHT"), "在途租约期内必须拒绝并发重复推送");
        assertTrue(lua.contains("EXHAUSTED"), "超过最大重试次数必须明确收敛为终态");
    }

    @Test
    @SuppressWarnings("unchecked")
    void completeAttemptShouldFenceByOwnerTokenAndNeverDeleteDedupOnAmbiguous() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        RedisPushStateStore store = new RedisPushStateStore(
                redisTemplate, 86400L, 30_000L, 3,
                Clock.fixed(FIXED_TIME, ZoneOffset.UTC), () -> "owner-1");

        when(redisTemplate.execute(any(RedisScript.class), anyList(),
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(List.of(1L, "AMBIGUOUS"))
                .thenReturn(List.of(0L, "OWNER_MISMATCH"))
                .thenReturn(List.of(1L, "TERMINAL_FAILED"));

        assertTrue(store.completeAmbiguous("msg-1", "user-1", "owner-1", "timeout|raw"));
        assertFalse(store.completeSuccess("msg-1", "user-1", "stale-owner"));
        assertEquals(PushAttemptState.TERMINAL_FAILED,
                store.completeRetryableFailure("msg-1", "user-1", "owner-1", "503"));

        ArgumentCaptor<RedisScript<List<?>>> scriptCaptor = ArgumentCaptor.captor();
        verify(redisTemplate).execute(scriptCaptor.capture(), eq(List.of("cheese_im:push_state:msg-1")),
                eq("attempt:user-1"), eq("state:user-1"), eq("owner-1"),
                eq("AMBIGUOUS"), eq("FAILED_RECOVERABLE"), eq("timeout_raw"),
                eq("86400"), eq("3"), eq("ONLINE_CONFIRMED"), eq("READ"), eq("FAILED_FINAL"),
                eq(Long.toString(FIXED_TIME.toEpochMilli() + 30_000L)));

        String lua = scriptCaptor.getValue().getScriptAsString();
        assertFalse(lua.contains("HDEL"), "模糊结果或失败提交不得无条件删除去重记录");
        assertTrue(lua.contains("OWNER_MISMATCH"), "提交必须校验 ownerToken 防止旧 worker 覆盖新租约");
        assertTrue(lua.contains("finalState == 'AMBIGUOUS'") && lua.contains("leaseUntilStr"),
                "AMBIGUOUS 状态必须保留原租约到期时间");
    }

    @Test
    @SuppressWarnings("unchecked")
    void claimPushShouldMapRejectedStatusesCleanly() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        RedisPushStateStore store = new RedisPushStateStore(
                redisTemplate, 86400L, 30_000L, 3,
                Clock.fixed(FIXED_TIME, ZoneOffset.UTC), () -> "owner-1");

        when(redisTemplate.execute(any(RedisScript.class), anyList(),
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(List.of(0L, "ONLINE_CONFIRMED", "ALREADY_CONFIRMED", 0L, "", 0L, ""))
                .thenReturn(List.of(0L, "INBOXED", "AMBIGUOUS_ACTIVE", 1L, "owner-1", 1_700_000_030_000L, "1700000000000"))
                .thenReturn(List.of(0L, "FAILED_FINAL", "EXHAUSTED", 3L, "owner-3", 0L, "1700000000000"));

        PushStateStore.PushClaim confirmed = store.claimPush("msg-1", "user-1");
        assertFalse(confirmed.claimed());
        assertEquals(DeliveryState.ONLINE_CONFIRMED, confirmed.deliveryState());
        assertEquals(PushStateStore.ClaimStatus.ALREADY_CONFIRMED, confirmed.status());
        assertFalse(confirmed.duplicateAttempt());

        PushStateStore.PushClaim ambiguous = store.claimPush("msg-1", "user-1");
        assertFalse(ambiguous.claimed());
        assertEquals(PushStateStore.ClaimStatus.AMBIGUOUS_ACTIVE, ambiguous.status());
        assertTrue(ambiguous.duplicateAttempt());

        PushStateStore.PushClaim exhausted = store.claimPush("msg-1", "user-1");
        assertFalse(exhausted.claimed());
        assertEquals(DeliveryState.FAILED_FINAL, exhausted.deliveryState());
        assertEquals(PushStateStore.ClaimStatus.EXHAUSTED, exhausted.status());
    }

    @Test
    void parseAttemptShouldSupportBothV2AndLegacyFormat() {
        RedisPushStateStore store = new RedisPushStateStore(
                mock(StringRedisTemplate.class), 86400L, 30_000L, 3,
                Clock.fixed(FIXED_TIME, ZoneOffset.UTC), () -> "owner-1");

        Optional<PushAttempt> v2 = store.parseAttempt("msg-1", "user-1",
                "v2|1700000000000|AMBIGUOUS|2|1700000030000|tok-2|vendor timeout");
        assertTrue(v2.isPresent());
        assertEquals(PushAttemptState.AMBIGUOUS, v2.get().getState());
        assertEquals(2, v2.get().getAttemptCount());
        assertEquals(1_700_000_030_000L, v2.get().getLeaseUntilMillis());
        assertEquals("tok-2", v2.get().getOwnerToken());
        assertEquals("vendor timeout", v2.get().getLastError());
        assertFalse(v2.get().isCancelled());

        Optional<PushAttempt> legacyActive = store.parseAttempt("msg-1", "user-1", "1700000000000|0");
        assertTrue(legacyActive.isPresent());
        assertFalse(legacyActive.get().isCancelled());
        assertNull(legacyActive.get().getLastError());

        Optional<PushAttempt> legacyCancelled = store.parseAttempt("msg-1", "user-1", "1700000000000|1");
        assertTrue(legacyCancelled.isPresent());
        assertTrue(legacyCancelled.get().isCancelled());
    }
}
