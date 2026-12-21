package com.cheeseocean.im.common.core.store.sequence.conversation;

import com.cheeseocean.im.common.core.store.sequence.SequenceRange;
import com.cheeseocean.im.common.core.store.sequence.conversation.ConversationSeqAllocator.BatchAllocationItem;
import com.cheeseocean.im.common.core.store.sequence.conversation.ConversationSeqAllocator.BatchAllocationPlan;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 事务锁内 {@link ConversationSeqAllocator} 安全测试：覆盖连续提交、批内重放去重、
 * 跨会话隔离及溢出全批中止语义，确保同一会话永不产生重复或回退序号。
 *
 * @author xxxcrel
 */
class P007SeqAllocatorFailoverSafetyTest {

    private final ConversationSeqAllocator allocator = new ConversationSeqAllocator();

    @Test
    void sequentialLockedCommitsShouldProduceStrictlyMonotonicUniqueSequences() {
        Map<String, Long> committedStore = new HashMap<>();
        committedStore.put("s:u1:u2", 0L);
        committedStore.put("g:hot", 50L);

        Set<Long> seenSingle = new HashSet<>();
        long lastSingle = 0L;
        for (int round = 0; round < 30; round++) {
            List<BatchAllocationItem> items = List.of(
                    new BatchAllocationItem("s:u1:u2", "u1:m" + round + "-a"),
                    new BatchAllocationItem("g:hot", "u2:m" + round),
                    new BatchAllocationItem("s:u1:u2", "u1:m" + round + "-a"),
                    new BatchAllocationItem("s:u1:u2", "u1:m" + round + "-b"));
            BatchAllocationPlan plan = allocator.assignBatchSeqs(committedStore, items);
            committedStore.putAll(plan.newMaxSeqByConversation());

            long seqA = plan.assignedSeqByItem().get(items.get(0));
            long seqB = plan.assignedSeqByItem().get(items.get(3));
            assertEquals(lastSingle + 1L, seqA);
            assertEquals(seqA + 1L, seqB);
            assertTrue(seenSingle.add(seqA));
            assertTrue(seenSingle.add(seqB));
            lastSingle = seqB;
        }

        assertEquals(60, seenSingle.size());
        assertEquals(60L, committedStore.get("s:u1:u2"));
        assertEquals(80L, committedStore.get("g:hot"));
    }

    @Test
    void overflowInAnyConversationShouldAbortBatchWithoutPartialPlan() {
        Map<String, Long> lockedMax = Map.of(
                "s:healthy:1", 10L,
                "g:near-limit", Long.MAX_VALUE - 1L);

        List<BatchAllocationItem> batch = List.of(
                new BatchAllocationItem("s:healthy:1", "u1:ok"),
                new BatchAllocationItem("g:near-limit", "u2:one"),
                new BatchAllocationItem("g:near-limit", "u3:two"));

        assertThrows(ArithmeticException.class, () -> allocator.assignBatchSeqs(lockedMax, batch));
        assertThrows(ArithmeticException.class,
                () -> allocator.allocateLockedBatch(
                        lockedMax,
                        Map.of("s:healthy:1", 1, "g:near-limit", 2)));
        assertEquals(new SequenceRange(11L, 11L), allocator.allocateLocked("s:healthy:1", 10L, 1));
    }
}
