package com.cheeseocean.im.common.core.store.sequence.conversation;

import com.cheeseocean.im.common.core.business.repository.ConversationSequenceRepository;
import com.cheeseocean.im.common.core.store.sequence.SequenceRange;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 验证 {@link ConversationSeqAllocator#allocateBatch(Map)} 对热命中与冷回源的混合批分配语义。
 *
 * @author xxxcrel
 */
class ConversationSeqAllocatorBatchTest {

    @Test
    void shouldAllocateHotConversationsInSingleBatchAndFallbackOnlyColdOnes() {
        ConversationSeqCacheStore cacheStore = mock(ConversationSeqCacheStore.class);
        ConversationSequenceRepository sequenceRepo = mock(ConversationSequenceRepository.class);
        ConversationSeqAllocator allocator = new ConversationSeqAllocator(cacheStore, sequenceRepo, 50, 100, 3);

        Map<String, Integer> sizes = new LinkedHashMap<>();
        sizes.put("s:a:b", 2);
        sizes.put("s:c:d", 1);
        sizes.put("s:e:f", 1);

        Map<String, ConversationSeqCacheResult> cacheResults = new LinkedHashMap<>();
        cacheResults.put("s:a:b", new ConversationSeqCacheResult(
                ConversationSeqRangeState.ALLOCATED, 10L, 50L, null, 1_000L));
        cacheResults.put("s:c:d", new ConversationSeqCacheResult(
                ConversationSeqRangeState.MISS, 0L, 0L, "owner-cd", 1_000L));
        cacheResults.put("s:e:f", new ConversationSeqCacheResult(
                ConversationSeqRangeState.LOCKED, 0L, 0L, null, 1_000L));

        when(cacheStore.allocateBatch(anyMap(), anyLong())).thenReturn(cacheResults);
        when(sequenceRepo.allocate("s:c:d", 51L)).thenReturn(0L);
        when(cacheStore.allocate(eq("s:e:f"), eq(1), anyLong()))
                .thenReturn(new ConversationSeqCacheResult(
                        ConversationSeqRangeState.ALLOCATED, 5L, 50L, null, 1_000L));

        Map<String, SequenceRange> allocated = allocator.allocateBatch(sizes, 1_000L);

        assertEquals(new SequenceRange(11L, 12L), allocated.get("s:a:b"));
        assertEquals(new SequenceRange(1L, 1L), allocated.get("s:c:d"));
        assertEquals(new SequenceRange(6L, 6L), allocated.get("s:e:f"));
        verify(sequenceRepo, never()).allocate(eq("s:a:b"), anyLong());
        verify(sequenceRepo).allocate("s:c:d", 51L);
        verify(cacheStore).install("s:c:d", "owner-cd", 1L, 51L, 1_000L);
        verify(cacheStore, never()).allocate(eq("s:a:b"), anyInt(), anyLong());
    }
}
