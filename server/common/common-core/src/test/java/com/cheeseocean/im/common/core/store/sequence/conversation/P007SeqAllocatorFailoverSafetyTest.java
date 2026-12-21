package com.cheeseocean.im.common.core.store.sequence.conversation;

import com.cheeseocean.im.common.core.business.repository.ConversationSequenceRepository;
import com.cheeseocean.im.common.core.store.sequence.SequenceRange;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P0-07 序号安全故障测试：覆盖 Redis 切主旧 CURR 回退、全丢键与扩段锁丢失场景，
 * 确保同一会话中不同消息永不取得重复或回退序号。
 *
 * @author xxxcrel
 */
class P007SeqAllocatorFailoverSafetyTest {

    @Test
    void staleReplicaRollbackAfterRedisFailoverMustDiscardUntrustedSegmentAndAllocateFreshRange() {
        ConversationSeqCacheStore cacheStore = mock(ConversationSeqCacheStore.class);
        ConversationSequenceRepository rangeRepo = mock(ConversationSequenceRepository.class);

        // 1. 首次从正常主节点获得 [1..5]（段 [1..55]）
        // 2. Redis 切主到异步复制落后的从节点：回退返回 ALLOCATED(curr=2, last=55)，企图重发 seq=3！
        // 3. Allocator 识别回退并废弃不可信旧段后，下次调用 MISS，向 DB 预留新段 [56..156]
        when(cacheStore.allocate("g:failover", 5, 100L))
                .thenReturn(new ConversationSeqCacheResult(ConversationSeqRangeState.ALLOCATED, 0L, 55L, null, 100L));
        when(cacheStore.allocate("g:failover", 1, 200L)).thenReturn(
                new ConversationSeqCacheResult(ConversationSeqRangeState.ALLOCATED, 2L, 55L, null, 200L),
                new ConversationSeqCacheResult(ConversationSeqRangeState.MISS, 0L, 0L, "owner-failover", 200L));
        when(rangeRepo.allocate("g:failover", 101L)).thenReturn(55L);

        ConversationSeqAllocator allocator = new ConversationSeqAllocator(cacheStore, rangeRepo, 50, 100, 10);

        SequenceRange first = allocator.allocate("g:failover", 5, 100L);
        assertEquals(1L, first.startInclusive());
        assertEquals(5L, first.endInclusive());

        SequenceRange afterFailover = allocator.allocate("g:failover", 1, 200L);
        assertEquals(56L, afterFailover.startInclusive(),
                "切主后 Redis 返回回退 CURR=2 必须废弃不可信旧段并向存储层预留新号段，严禁重发 seq=3");
        assertEquals(56L, afterFailover.endInclusive());
        verify(cacheStore).discardUntrustedSegment("g:failover", 55L);
        verify(cacheStore).install("g:failover", "owner-failover", 56L, 156L, 200L);
    }

    @Test
    void fullKeyEvictionAndRepeatedFailoversShouldProduceStrictlyIncreasingUniqueSequences() {
        AtomicLong dbMaxSeq = new AtomicLong(0L);
        ConversationSequenceRepository rangeRepo = mock(ConversationSequenceRepository.class);
        when(rangeRepo.allocate(eq("s:u1:u2"), anyLong())).thenAnswer(inv -> {
            long reserve = inv.getArgument(1);
            return dbMaxSeq.getAndAdd(reserve);
        });

        // 可注入全丢键与回退的可控内存缓存替身
        FaultInjectableSeqCacheStore cacheStore = new FaultInjectableSeqCacheStore();
        ConversationSeqAllocator allocator = new ConversationSeqAllocator(cacheStore, rangeRepo, 10, 20, 10);

        Set<Long> seen = new HashSet<>();
        long lastIssued = 0L;
        for (int round = 0; round < 30; round++) {
            if (round == 7 || round == 19) {
                cacheStore.evictAll(); // 注入全丢键
            } else if (round == 12 || round == 24) {
                cacheStore.rollbackCurrBy(3); // 注入异步主从切主 CURR 回退 3
            }
            SequenceRange r = allocator.allocate("s:u1:u2", 2, 1_000L + round);
            for (long seq = r.startInclusive(); seq <= r.endInclusive(); seq++) {
                assertTrue(seq > lastIssued, "序号必须严格递增，禁止回退: prev=" + lastIssued + ", cur=" + seq);
                assertTrue(seen.add(seq), "禁止重复序号: " + seq);
                lastIssued = seq;
            }
        }
        assertEquals(60, seen.size());
    }

    private static final class FaultInjectableSeqCacheStore implements ConversationSeqCacheStore {
        private Long curr;
        private Long last;
        private String lockOwner;

        void evictAll() {
            curr = null;
            last = null;
            lockOwner = null;
        }

        void rollbackCurrBy(long delta) {
            if (curr != null) {
                curr = Math.max(0L, curr - delta);
            }
        }

        @Override
        public ConversationSeqCacheResult allocate(String conversationId, int size, long nowMillis) {
            if (curr == null || last == null) {
                lockOwner = "owner-" + nowMillis + "-" + Math.random();
                return new ConversationSeqCacheResult(ConversationSeqRangeState.MISS, 0L, 0L, lockOwner, nowMillis);
            }
            if (curr + size > last) {
                lockOwner = "owner-" + nowMillis + "-" + Math.random();
                return new ConversationSeqCacheResult(ConversationSeqRangeState.EXHAUSTED, curr, last, lockOwner, nowMillis);
            }
            long before = curr;
            curr = before + size;
            return new ConversationSeqCacheResult(ConversationSeqRangeState.ALLOCATED, before, last, null, nowMillis);
        }

        @Override
        public void install(String conversationId, String ownerToken, long currentSeq, long lastSeq, long timestampMillis) {
            if (lockOwner == null || !lockOwner.equals(ownerToken)) {
                throw new ConversationSeqLockLostException(conversationId);
            }
            curr = currentSeq;
            last = lastSeq;
            lockOwner = null;
        }

        @Override
        public void discardUntrustedSegment(String conversationId, long maxLastSeqToDiscard) {
            if (last != null && last <= maxLastSeqToDiscard) {
                evictAll();
            }
        }

        @Override
        public long getCachedMaxSeq(String conversationId) {
            return curr == null ? 0L : curr;
        }

        @Override
        public void clear(String conversationId) {
            evictAll();
        }
    }
}
