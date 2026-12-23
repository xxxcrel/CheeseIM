package com.cheeseocean.im.postmaster.history;

import com.cheeseocean.im.common.api.dto.conversation.SeqRangeRequest;
import com.cheeseocean.im.common.api.dto.message.SeqRangePage;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.history.model.MessageSlot;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P1-03 历史批量查询治理测试：
 * 1. pullMessagesPagesBatch 叠加字节预算，超预算截断并返回精确可续拉位点；
 * 2. countUnreadMessagesBatch 委托仓储单次批量范围聚合查询，消除逐会话串行往返。
 */
class P103BatchHistoryQueryTest {

    @Test
    void pullMessagesPagesBatchShouldRespectByteBudgetAndDeferTailConversations() {
        MessageHistoryRepository repo = mock(MessageHistoryRepository.class);
        when(repo.findCommittedMaxSeq("s:u1:c1")).thenReturn(10L);
        when(repo.findRevokedMutations(anyList())).thenReturn(List.of());
        when(repo.findMessagesBySeqRange("s:u1:c1", 1L, 10L, 10))
                .thenReturn(new MessageHistoryRepository.MessageRangeSlice(
                        List.of(slot(1L, 1200), slot(2L, 1200)), 10L, true, 1));

        MessageHistoryQueryServiceImpl service = new MessageHistoryQueryServiceImpl(repo, mock(MessagePreviewResolver.class));

        SeqRangeRequest r1 = range("s:u1:c1", 1L, 10L);
        SeqRangeRequest r2 = range("s:u1:c2", 5L, 20L);
        Map<String, SeqRangePage> pages = service.pullMessagesPagesBatch(List.of(r1, r2), 10, 500, 1800);

        SeqRangePage p1 = pages.get("s:u1:c1");
        assertEquals(1, p1.getMessages().size());
        assertEquals(1L, p1.getCoveredEndSeq());
        assertEquals(2L, p1.getNextBeginSeq());
        assertFalse(p1.isCompleted());

        SeqRangePage p2 = pages.get("s:u1:c2");
        assertTrue(p2.getMessages().isEmpty());
        assertEquals(4L, p2.getCoveredEndSeq());
        assertEquals(5L, p2.getNextBeginSeq());
        assertFalse(p2.isCompleted());
        // 超预算后的会话不应再击穿历史库。
        verify(repo, never()).findMessagesBySeqRange(eq("s:u1:c2"), eq(5L), eq(20L), eq(10));
    }

    @Test
    void countUnreadMessagesBatchShouldDelegateToSingleRepositoryBatchQuery() {
        MessageHistoryRepository repo = mock(MessageHistoryRepository.class);
        when(repo.countUnreadMessagesBatch(eq("u1"), anyList()))
                .thenReturn(Map.of("s:u1:c1", 3L, "s:u1:c2", 0L));

        MessageHistoryQueryServiceImpl service = new MessageHistoryQueryServiceImpl(repo, mock(MessagePreviewResolver.class));

        SeqRangeRequest r1 = range("s:u1:c1", 2L, 10L);
        SeqRangeRequest r2 = range("s:u1:c2", 5L, 8L);
        SeqRangeRequest rEmpty = range("s:u1:c3", 10L, 10L);
        Map<String, Long> result = service.countUnreadMessagesBatch("u1", List.of(r1, r2, rEmpty));

        assertEquals(3L, result.get("s:u1:c1"));
        assertEquals(0L, result.get("s:u1:c2"));
        assertEquals(0L, result.get("s:u1:c3"));
        verify(repo, times(1)).countUnreadMessagesBatch(eq("u1"), anyList());
        verify(repo, never()).countUnreadMessages(eq("s:u1:c1"), eq("u1"), eq(2L), eq(10L));
    }

    private static SeqRangeRequest range(String cid, long begin, long end) {
        SeqRangeRequest r = new SeqRangeRequest();
        r.setConversationId(cid);
        r.setBeginSeq(begin);
        r.setEndSeq(end);
        return r;
    }

    private static MessageSlot slot(long seq, int payloadBytes) {
        MessageSlot s = new MessageSlot();
        s.setSeq(seq);
        s.setServerMsgId("srv-" + seq);
        s.setContent(new byte[payloadBytes]);
        return s;
    }
}
