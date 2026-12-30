package com.cheeseocean.im.postmaster.history;

import com.cheeseocean.im.common.api.dto.conversation.SeqRangeRequest;
import com.cheeseocean.im.common.api.dto.message.PendingSendStatusItem;
import com.cheeseocean.im.common.api.dto.message.SeqRangePage;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.history.model.MessageIdMapping;
import com.cheeseocean.im.common.core.history.model.MessageSlot;
import com.cheeseocean.im.common.core.store.rejection.SendRejectionStore;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
 * 2. 批量查询在单次仓储调用内完成聚合，消除逐会话串行往返。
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
    void pullMessagesPagesBatchShouldDeferSecondConversationWhenFirstHitsExactBudget() {
        MessageHistoryRepository repo = mock(MessageHistoryRepository.class);
        when(repo.findCommittedMaxSeq("s:u1:c1")).thenReturn(10L);
        when(repo.findRevokedMutations(anyList())).thenReturn(List.of());
        when(repo.findMessagesBySeqRange("s:u1:c1", 1L, 10L, 10))
                .thenReturn(new MessageHistoryRepository.MessageRangeSlice(
                        List.of(slot(1L, 100)), 10L, true, 1));

        MessageHistoryQueryServiceImpl service = new MessageHistoryQueryServiceImpl(repo, mock(MessagePreviewResolver.class));

        // 恰好等于首条估算字节数：256 + 100 = 356。
        Map<String, SeqRangePage> pages = service.pullMessagesPagesBatch(
                List.of(range("s:u1:c1", 1L, 10L), range("s:u1:c2", 5L, 20L)), 10, 500, 356);

        SeqRangePage p1 = pages.get("s:u1:c1");
        assertEquals(1, p1.getMessages().size());
        assertEquals(10L, p1.getCoveredEndSeq());
        assertTrue(p1.isCompleted());

        SeqRangePage p2 = pages.get("s:u1:c2");
        assertTrue(p2.getMessages().isEmpty());
        assertEquals(4L, p2.getCoveredEndSeq());
        assertEquals(5L, p2.getNextBeginSeq());
        assertFalse(p2.isCompleted());
        verify(repo, never()).findMessagesBySeqRange(eq("s:u1:c2"), eq(5L), eq(20L), eq(10));
    }

    @Test
    void pullMessagesPagesBatchShouldAllowOversizedFirstMessageAndLockDuplicateConversationRule() {
        MessageHistoryRepository repo = mock(MessageHistoryRepository.class);
        when(repo.findCommittedMaxSeq("s:u1:c1")).thenReturn(20L);
        when(repo.findRevokedMutations(anyList())).thenReturn(List.of());
        when(repo.findMessagesBySeqRange("s:u1:c1", 1L, 10L, 10))
                .thenReturn(new MessageHistoryRepository.MessageRangeSlice(
                        List.of(slot(1L, 2000), slot(2L, 100)), 10L, true, 1));

        MessageHistoryQueryServiceImpl service = new MessageHistoryQueryServiceImpl(repo, mock(MessagePreviewResolver.class));

        // 重复会话请求：首条超预算仍放行并耗尽预算，第二条同会话请求被延迟并按 Map 语义覆盖首条。
        Map<String, SeqRangePage> pages = service.pullMessagesPagesBatch(
                List.of(range("s:u1:c1", 1L, 10L), range("s:u1:c1", 11L, 20L)), 10, 500, 500);

        SeqRangePage last = pages.get("s:u1:c1");
        assertTrue(last.getMessages().isEmpty());
        assertEquals(10L, last.getCoveredEndSeq());
        assertEquals(11L, last.getNextBeginSeq());
        assertFalse(last.isCompleted());
        verify(repo, times(1)).findMessagesBySeqRange(eq("s:u1:c1"), eq(1L), eq(10L), eq(10));
        verify(repo, never()).findMessagesBySeqRange(eq("s:u1:c1"), eq(11L), eq(20L), eq(10));
    }

    @Test
    void pullMessagesPageBySeqRangeShouldPreserveCoveredEndSeqForSparseAndScanLimitedPages() {
        MessageHistoryRepository repo = mock(MessageHistoryRepository.class);
        when(repo.findCommittedMaxSeq("s:u1:c1")).thenReturn(100L);
        when(repo.findRevokedMutations(anyList())).thenReturn(List.of());
        when(repo.findMessagesBySeqRange("s:u1:c1", 1L, 50L, 10))
                .thenReturn(new MessageHistoryRepository.MessageRangeSlice(
                        List.of(slot(2L, 10)), 40L, false, 8));

        MessageHistoryQueryServiceImpl service = new MessageHistoryQueryServiceImpl(repo, mock(MessagePreviewResolver.class));
        SeqRangePage page = service.pullMessagesPageBySeqRange("s:u1:c1", 1L, 50L, 10);

        assertEquals(1, page.getMessages().size());
        assertEquals(40L, page.getCoveredEndSeq());
        assertEquals(41L, page.getNextBeginSeq());
        assertFalse(page.isCompleted());
        assertEquals(8, page.getScannedBlocks());
    }

    @Test
    void findMaxPersistedSeqBatchShouldChunkWithoutSilentTruncationAndRejectOverCap() {
        MessageHistoryRepository repo = mock(MessageHistoryRepository.class);
        when(repo.findMaxPersistedSeqBatch(anyList())).thenAnswer(inv -> {
            List<SeqRangeRequest> chunk = inv.getArgument(0);
            Map<String, Long> result = new LinkedHashMap<>();
            for (SeqRangeRequest req : chunk) {
                result.put(req.getConversationId(), 42L);
            }
            return result;
        });

        MessageHistoryQueryServiceImpl service = new MessageHistoryQueryServiceImpl(repo, mock(MessagePreviewResolver.class));

        List<SeqRangeRequest> sixty = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            sixty.add(range("s:u1:c" + i, 1L, 100L));
        }
        Map<String, Long> merged = service.findMaxPersistedSeqBatch(sixty);
        assertEquals(60, merged.size());
        assertEquals(42L, merged.get("s:u1:c59"));
        verify(repo, times(2)).findMaxPersistedSeqBatch(anyList());

        List<SeqRangeRequest> tooMany = new ArrayList<>();
        for (int i = 0; i < 501; i++) {
            tooMany.add(range("s:u1:x" + i, 1L, 100L));
        }
        BusinessException ex = assertThrows(BusinessException.class, () -> service.findMaxPersistedSeqBatch(tooMany));
        assertEquals(ErrorCode.INVALID_PARAM, ex.getErrorCode());
    }

    @Test
    void checkPendingSendStatusShouldReturnCommittedRejectedAndPending() {
        MessageHistoryRepository repo = mock(MessageHistoryRepository.class);
        SendRejectionStore rejectionStore = mock(SendRejectionStore.class);

        MessageIdMapping committed = new MessageIdMapping();
        committed.setConversationId("g:crew");
        committed.setSenderId("u1");
        committed.setClientMsgId("c-ok");
        committed.setServerMsgId("s-ok");
        committed.setSeq(15L);
        MessageHistoryRepository.ClientMessageIdentity okId =
                new MessageHistoryRepository.ClientMessageIdentity("g:crew", "u1", "c-ok");
        when(repo.findMappingsByClientIdentities(anyList())).thenReturn(Map.of(okId, committed));

        when(rejectionStore.findRejections(eq("u1"), eq("g:crew"), eq(List.of("c-rej", "c-pend"))))
                .thenReturn(Map.of(
                        "c-rej",
                        new SendRejectionStore.RejectionRecord("s-rej", ErrorCode.GROUP_NOT_MEMBER.getCode(), 999L)));

        MessageHistoryQueryServiceImpl service = new MessageHistoryQueryServiceImpl(
                repo, mock(MessagePreviewResolver.class), rejectionStore);
        List<PendingSendStatusItem> items = service.checkPendingSendStatus(
                "u1", "g:crew", List.of("c-ok", "c-rej", "c-pend"));

        assertEquals(3, items.size());
        assertEquals(PendingSendStatusItem.STATUS_COMMITTED, items.get(0).getStatus());
        assertEquals("s-ok", items.get(0).getServerMsgId());
        assertEquals(15L, items.get(0).getSeq());

        assertEquals(PendingSendStatusItem.STATUS_REJECTED, items.get(1).getStatus());
        assertEquals("s-rej", items.get(1).getServerMsgId());
        assertEquals(ErrorCode.GROUP_NOT_MEMBER.getCode(), items.get(1).getErrorCode());
        assertEquals(999L, items.get(1).getRejectedAt());

        assertEquals(PendingSendStatusItem.STATUS_PENDING, items.get(2).getStatus());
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
