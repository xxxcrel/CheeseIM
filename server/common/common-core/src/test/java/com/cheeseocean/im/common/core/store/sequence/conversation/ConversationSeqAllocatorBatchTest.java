package com.cheeseocean.im.common.core.store.sequence.conversation;

import com.cheeseocean.im.common.core.store.sequence.SequenceRange;
import com.cheeseocean.im.common.core.store.sequence.conversation.ConversationSeqAllocator.BatchAllocationItem;
import com.cheeseocean.im.common.core.store.sequence.conversation.ConversationSeqAllocator.BatchAllocationPlan;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 验证 {@link ConversationSeqAllocator} 在事务锁内的多会话批分配、零新增跳过、批内去重与输入序保持语义。
 *
 * @author xxxcrel
 */
class ConversationSeqAllocatorBatchTest {

    private final ConversationSeqAllocator allocator = new ConversationSeqAllocator();

    @Test
    void allocateLockedBatchShouldPreserveOrderAndSkipZeroCountConversations() {
        Map<String, Long> lockedMax = new LinkedHashMap<>();
        lockedMax.put("s:a:b", 10L);
        lockedMax.put("s:e:f", 5L);

        Map<String, Integer> counts = new LinkedHashMap<>();
        counts.put("s:a:b", 2);
        counts.put("s:c:d", 0);
        counts.put("s:e:f", 3);

        Map<String, SequenceRange> allocated = allocator.allocateLockedBatch(lockedMax, counts);

        assertEquals(List.of("s:a:b", "s:e:f"), new ArrayList<>(allocated.keySet()));
        assertEquals(new SequenceRange(11L, 12L), allocated.get("s:a:b"));
        assertEquals(new SequenceRange(6L, 8L), allocated.get("s:e:f"));
    }

    @Test
    void allocateLockedBatchAndAssignBatchSeqsShouldHandleEmptyAndZeroOnlyBatches() {
        assertTrue(allocator.allocateLockedBatch(Map.of(), null).isEmpty());
        assertTrue(allocator.allocateLockedBatch(Map.of(), Map.of()).isEmpty());
        assertTrue(allocator.allocateLockedBatch(Map.of(), Map.of("s:a:b", 0)).isEmpty());

        BatchAllocationPlan emptyPlan = allocator.assignBatchSeqs(Map.of(), List.of());
        assertTrue(emptyPlan.rangesByConversation().isEmpty());
        assertTrue(emptyPlan.newMaxSeqByConversation().isEmpty());
        assertTrue(emptyPlan.assignedSeqByItem().isEmpty());
    }

    @Test
    void assignBatchSeqsShouldDeduplicateInFirstSeenOrderPerConversation() {
        BatchAllocationItem a1 = new BatchAllocationItem("s:a:b", "u1:c1");
        BatchAllocationItem b1 = new BatchAllocationItem("g:g1", "u2:c1");
        BatchAllocationItem a1Dup = new BatchAllocationItem("s:a:b", "u1:c1");
        BatchAllocationItem a2 = new BatchAllocationItem("s:a:b", "u1:c2");
        BatchAllocationItem b2 = new BatchAllocationItem("g:g1", "u3:c1");

        BatchAllocationPlan plan = allocator.assignBatchSeqs(
                Map.of("s:a:b", 100L, "g:g1", 0L),
                List.of(a1, b1, a1Dup, a2, b2));

        assertEquals(new SequenceRange(101L, 102L), plan.rangesByConversation().get("s:a:b"));
        assertEquals(new SequenceRange(1L, 2L), plan.rangesByConversation().get("g:g1"));
        assertEquals(102L, plan.newMaxSeqByConversation().get("s:a:b"));
        assertEquals(2L, plan.newMaxSeqByConversation().get("g:g1"));
        assertEquals(101L, plan.assignedSeqByItem().get(a1));
        assertEquals(101L, plan.assignedSeqByItem().get(a1Dup));
        assertEquals(102L, plan.assignedSeqByItem().get(a2));
        assertEquals(1L, plan.assignedSeqByItem().get(b1));
        assertEquals(2L, plan.assignedSeqByItem().get(b2));
        assertEquals(4, plan.assignedSeqByItem().size());
    }

    @Test
    void allocateLockedBatchShouldRejectInvalidCountsOrMissingLockedMaxSeq() {
        assertThrows(IllegalArgumentException.class,
                () -> allocator.allocateLockedBatch(Map.of("s:a:b", 0L), Map.of("s:a:b", -1)));
        assertThrows(IllegalArgumentException.class,
                () -> allocator.allocateLockedBatch(
                        Map.of("s:a:b", 0L),
                        Collections.singletonMap("s:a:b", null)));
        assertThrows(IllegalArgumentException.class,
                () -> allocator.allocateLockedBatch(Map.of(), Map.of("s:a:b", 1)));
        assertThrows(IllegalArgumentException.class,
                () -> allocator.allocateLockedBatch(Map.of("s:a:b", -1L), Map.of("s:a:b", 1)));
        assertThrows(IllegalArgumentException.class,
                () -> allocator.assignBatchSeqs(Map.of("s:a:b", 0L), Collections.singletonList(null)));
    }
}
