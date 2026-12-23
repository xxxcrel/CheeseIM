package com.cheeseocean.im.postmaster.history;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.SeqRangePage;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.history.model.MessageSlot;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 验证有界 gap repair 分页与精确未读计数委派语义。
 *
 * @author xxxcrel
 */
class HistoryQueryGapRepairTest {

    @Test
    void hugeSeqRangeWithSparseSlicesShouldPaginateMonotonicallyWithoutSkipping() {
        MessageHistoryRepository repository = mock(MessageHistoryRepository.class);
        when(repository.findCommittedMaxSeq("s:u1:u2")).thenReturn(1_000_000L);
        when(repository.findMessagesBySeqRange(eq("s:u1:u2"), anyLong(), anyLong(), anyInt()))
                .thenAnswer(inv -> {
                    long beginSeq = inv.getArgument(1);
                    long endSeq = inv.getArgument(2);
                    if (beginSeq <= 1600L) {
                        return new MessageHistoryRepository.MessageRangeSlice(List.of(), 1600L, false, 16);
                    }
                    if (beginSeq <= 3200L) {
                        return new MessageHistoryRepository.MessageRangeSlice(
                                List.of(slot(2201L), slot(2205L)), 3200L, false, 16);
                    }
                    return new MessageHistoryRepository.MessageRangeSlice(
                            List.of(slot(4501L)), endSeq, true, 1);
                });
        when(repository.findRevokedMutations(ArgumentMatchers.anyList())).thenReturn(List.of());

        MessageHistoryQueryServiceImpl service = new MessageHistoryQueryServiceImpl(repository, mock(MessagePreviewResolver.class));
        List<Long> collectedSeqs = new ArrayList<>();
        long cursor = 1L;
        long targetEnd = 1_000_000L;
        int pages = 0;
        boolean sawEmptyNonCompletedPage = false;

        while (cursor <= targetEnd) {
            SeqRangePage page = service.pullMessagesPageBySeqRange("s:u1:u2", cursor, targetEnd, 50);
            pages++;
            page.getMessages().stream().map(Message::getSeq).forEach(collectedSeqs::add);
            if (page.isCompleted()) {
                assertEquals(targetEnd, page.getCoveredEndSeq());
                break;
            }
            if (page.getMessages().isEmpty()) {
                sawEmptyNonCompletedPage = true;
            }
            assertTrue(page.getCoveredEndSeq() >= cursor, "分页必须单调推进，禁止死循环");
            assertTrue(page.getNextBeginSeq() > page.getCoveredEndSeq());
            cursor = page.getNextBeginSeq();
            assertTrue(pages < 10, "分页应在有界步数内收敛");
        }

        assertTrue(sawEmptyNonCompletedPage);
        assertEquals(List.of(2201L, 2205L, 4501L), collectedSeqs);
    }

    @Test
    void pullMessagesPageShouldCapLimitAtMaxPullLimit() {
        List<MessageSlot> slots = new ArrayList<>();
        for (long seq = 1L; seq <= 250L; seq++) {
            slots.add(slot(seq));
        }

        AtomicInteger capturedLimit = new AtomicInteger();
        MessageHistoryRepository repository = mock(MessageHistoryRepository.class);
        when(repository.findCommittedMaxSeq("s:u1:u2")).thenReturn(250L);
        when(repository.findMessagesBySeqRange(eq("s:u1:u2"), eq(1L), eq(250L), anyInt()))
                .thenAnswer(inv -> {
                    int limit = inv.getArgument(3);
                    capturedLimit.set(limit);
                    return new MessageHistoryRepository.MessageRangeSlice(
                            slots.subList(0, limit), limit, false, 2);
                });
        when(repository.findRevokedMutations(ArgumentMatchers.anyList())).thenReturn(List.of());

        MessageHistoryQueryServiceImpl service = new MessageHistoryQueryServiceImpl(repository, mock(MessagePreviewResolver.class));
        SeqRangePage page = service.pullMessagesPageBySeqRange("s:u1:u2", 1L, 250L, 10_000);

        assertEquals(MessageHistoryQueryServiceImpl.MAX_PULL_LIMIT, capturedLimit.get());
        assertEquals(MessageHistoryQueryServiceImpl.MAX_PULL_LIMIT, page.getMessages().size());
        assertEquals(200L, page.getCoveredEndSeq());
        assertEquals(201L, page.getNextBeginSeq());
        assertFalse(page.isCompleted());
        assertEquals(2, page.getScannedBlocks());
    }

    @Test
    void countUnreadMessagesShouldShortCircuitWhenCaughtUpAndDelegateOtherwise() {
        MessageHistoryRepository repository = mock(MessageHistoryRepository.class);
        when(repository.countUnreadMessages("g:crew", "u1", 5L, 20L)).thenReturn(4L);
        MessageHistoryQueryServiceImpl service = new MessageHistoryQueryServiceImpl(repository, mock(MessagePreviewResolver.class));

        assertEquals(0L, service.countUnreadMessages("g:crew", "u1", 20L, 20L));
        verify(repository, never()).countUnreadMessages("g:crew", "u1", 20L, 20L);
        assertEquals(4L, service.countUnreadMessages("g:crew", "u1", 5L, 20L));
    }

    private static MessageSlot slot(long seq) {
        MessageSlot slot = new MessageSlot();
        slot.setSeq(seq);
        slot.setServerMsgId("srv-" + seq);
        slot.setSenderId("u2");
        slot.setReceiverId("u1");
        slot.setSessionType(ChatType.PRIVATE.getCode());
        slot.setContentType(ContentType.TEXT.getCode());
        slot.setContent(("m-" + seq).getBytes());
        return slot;
    }
}
