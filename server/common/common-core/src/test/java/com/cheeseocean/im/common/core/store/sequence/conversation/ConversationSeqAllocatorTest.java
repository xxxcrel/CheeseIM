package com.cheeseocean.im.common.core.store.sequence.conversation;

import com.cheeseocean.im.common.core.store.sequence.SequenceRange;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 验证 {@link ConversationSeqAllocator#allocateLocked(String, long, int)} 的单会话区间计算、边界与异常校验。
 *
 * @author xxxcrel
 */
class ConversationSeqAllocatorTest {

    private final ConversationSeqAllocator allocator = new ConversationSeqAllocator();

    @Test
    void allocateLockedShouldComputeSingleAndMultiSeqRangesFromCommittedMaxSeq() {
        SequenceRange firstSingle = allocator.allocateLocked("s:u100:u200", 0L, 1);
        assertEquals(new SequenceRange(1L, 1L), firstSingle);
        assertEquals(1L, firstSingle.size());

        SequenceRange firstBatch = allocator.allocateLocked("s:u100:u200", 0L, 5);
        assertEquals(new SequenceRange(1L, 5L), firstBatch);
        assertEquals(5L, firstBatch.size());

        SequenceRange nextSingle = allocator.allocateLocked("g:g100", 100L, 1);
        assertEquals(new SequenceRange(101L, 101L), nextSingle);

        SequenceRange nextBatch = allocator.allocateLocked("g:g100", 100L, 5);
        assertEquals(new SequenceRange(101L, 105L), nextBatch);
    }

    @Test
    void allocateLockedShouldEnforceLongMaxOverflowBoundary() {
        assertThrows(ArithmeticException.class,
                () -> allocator.allocateLocked("g:max", Long.MAX_VALUE, 1));
        assertThrows(ArithmeticException.class,
                () -> allocator.allocateLocked("g:max", Long.MAX_VALUE - 1L, 2));

        SequenceRange exactLimit = allocator.allocateLocked("g:max", Long.MAX_VALUE - 2L, 2);
        assertEquals(new SequenceRange(Long.MAX_VALUE - 1L, Long.MAX_VALUE), exactLimit);
    }

    @Test
    void allocateLockedShouldRejectInvalidArguments() {
        assertThrows(IllegalArgumentException.class,
                () -> allocator.allocateLocked(null, 0L, 1));
        assertThrows(IllegalArgumentException.class,
                () -> allocator.allocateLocked("   ", 0L, 1));
        assertThrows(IllegalArgumentException.class,
                () -> allocator.allocateLocked("s:u1:u2", -1L, 1));
        assertThrows(IllegalArgumentException.class,
                () -> allocator.allocateLocked("s:u1:u2", 0L, 0));
        assertThrows(IllegalArgumentException.class,
                () -> allocator.allocateLocked("s:u1:u2", 0L, -3));
    }
}
