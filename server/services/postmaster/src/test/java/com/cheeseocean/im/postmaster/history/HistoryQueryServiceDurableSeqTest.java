package com.cheeseocean.im.postmaster.history;

import com.cheeseocean.im.common.api.dto.message.SeqRangePage;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.history.model.MessageSlot;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 验证历史读视图基于 {@code committedMaxSeq} 钳制慢从库或未提交尾段的一致性守卫。
 *
 * @author xxxcrel
 */
class HistoryQueryServiceDurableSeqTest {

    @Test
    void pullShouldClampToCommittedMaxSeqAndMarkIncompleteWhenHistoryLags() {
        MessageHistoryRepository historyRepo = mock(MessageHistoryRepository.class);
        MessagePreviewResolver previewResolver = mock(MessagePreviewResolver.class);
        when(historyRepo.findCommittedMaxSeq("s:u1:u2")).thenReturn(5L);

        MessageSlot slot5 = new MessageSlot();
        slot5.setSeq(5L);
        slot5.setServerMsgId("msg-5");
        when(historyRepo.findMessagesBySeqRange("s:u1:u2", 1L, 5L, 100))
                .thenReturn(new MessageHistoryRepository.MessageRangeSlice(List.of(slot5), 5L, true, 1));
        when(historyRepo.findRevokedMutations(List.of("msg-5"))).thenReturn(List.of());

        MessageHistoryQueryServiceImpl service = new MessageHistoryQueryServiceImpl(historyRepo, previewResolver);
        SeqRangePage page = service.pullMessagesPageBySeqRange("s:u1:u2", 1L, 10L, 100);

        assertEquals(5L, page.getCoveredEndSeq());
        assertEquals(6L, page.getNextBeginSeq());
        assertFalse(page.isCompleted());
        assertEquals(1, page.getMessages().size());
        verify(historyRepo).findMessagesBySeqRange("s:u1:u2", 1L, 5L, 100);
    }

    @Test
    void pullShouldReturnEmptyIncompletePageWhenBeginSeqExceedsCommittedMaxSeq() {
        MessageHistoryRepository historyRepo = mock(MessageHistoryRepository.class);
        MessagePreviewResolver previewResolver = mock(MessagePreviewResolver.class);
        when(historyRepo.findCommittedMaxSeq("s:u1:u2")).thenReturn(5L);

        MessageHistoryQueryServiceImpl service = new MessageHistoryQueryServiceImpl(historyRepo, previewResolver);
        SeqRangePage page = service.pullMessagesPageBySeqRange("s:u1:u2", 6L, 10L, 100);

        assertEquals(5L, page.getCoveredEndSeq());
        assertEquals(6L, page.getNextBeginSeq());
        assertFalse(page.isCompleted());
        assertEquals(0, page.getScannedBlocks());
        assertTrue(page.getMessages().isEmpty());
        verify(historyRepo, never()).findMessagesBySeqRange(anyString(), anyLong(), anyLong(), anyInt());
    }
}
