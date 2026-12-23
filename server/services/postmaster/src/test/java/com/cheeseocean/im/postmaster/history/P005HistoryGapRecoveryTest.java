package com.cheeseocean.im.postmaster.history;

import com.cheeseocean.im.common.api.dto.conversation.MemberVersionRange;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.SeqRangePage;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.MessageStatus;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.history.model.MessageMutation;
import com.cheeseocean.im.common.core.history.model.MessageSlot;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * P0-05 回归与反例测试：验证 S2/S3 已提交一致读视图、慢从库钳制、空可见页游标推进、截断边界与 fail-closed 授权语义。
 *
 * @author xxxcrel
 */
class P005HistoryGapRecoveryTest {

    @Test
    void uncommittedTailShouldStayInvisibleWhileCommittedUnusedHoleShouldCompleteNormally() {
        MessageHistoryRepository historyRepo = mock(MessageHistoryRepository.class);
        when(historyRepo.findRevokedMutations(any())).thenReturn(List.of());

        MessageHistoryQueryServiceImpl queryService = new MessageHistoryQueryServiceImpl(historyRepo, mock(MessagePreviewResolver.class));

        // 慢从库/未提交保护：客户端请求 [101, 104]，但同源历史存储 committedMaxSeq=101
        when(historyRepo.findCommittedMaxSeq("s:u1:u2")).thenReturn(101L);
        when(historyRepo.findMessagesBySeqRange("s:u1:u2", 101L, 101L, 100))
                .thenReturn(new MessageHistoryRepository.MessageRangeSlice(List.of(slot(101L)), 101L, true, 1));

        SeqRangePage clampedPage = queryService.pullMessagesPageBySeqRange("s:u1:u2", 101L, 104L, 100);
        assertEquals(List.of(101L), clampedPage.getMessages().stream().map(Message::getSeq).toList());
        assertEquals(101L, clampedPage.getCoveredEndSeq());
        assertEquals(102L, clampedPage.getNextBeginSeq());
        assertFalse(clampedPage.isCompleted(), "committedMaxSeq 小于 endSeq 时禁止跳过未提交/慢从库尾段");

        // 若 beginSeq > committedMaxSeq，不扫描区间且返回空未完成页供后续重试
        SeqRangePage aheadPage = queryService.pullMessagesPageBySeqRange("s:u1:u2", 102L, 104L, 100);
        assertTrue(aheadPage.getMessages().isEmpty());
        assertEquals(101L, aheadPage.getCoveredEndSeq());
        assertEquals(102L, aheadPage.getNextBeginSeq());
        assertFalse(aheadPage.isCompleted());
        assertEquals(0, aheadPage.getScannedBlocks());
        verify(historyRepo, never()).findMessagesBySeqRange("s:u1:u2", 102L, 104L, 100);

        // 单点事务提交后 committedMaxSeq=104（102 为未使用空号，且不存在低于 committedMaxSeq 的迟到补写）
        when(historyRepo.findCommittedMaxSeq("s:u1:u2")).thenReturn(104L);
        when(historyRepo.findMessagesBySeqRange("s:u1:u2", 101L, 104L, 100))
                .thenReturn(new MessageHistoryRepository.MessageRangeSlice(
                        List.of(slot(101L), slot(103L), slot(104L)), 104L, true, 1));

        SeqRangePage committedPage = queryService.pullMessagesPageBySeqRange("s:u1:u2", 101L, 104L, 100);
        assertEquals(List.of(101L, 103L, 104L),
                committedPage.getMessages().stream().map(Message::getSeq).toList());
        assertEquals(104L, committedPage.getCoveredEndSeq());
        assertEquals(105L, committedPage.getNextBeginSeq());
        assertTrue(committedPage.isCompleted(), "已提交且无后续未提交区间时未使用空号 102 正常完成");
    }

    @Test
    void emptyVisiblePageShouldAdvanceOnlyByActualCoveredEndSeqAndLimitTruncatedPageShouldStayIncomplete() {
        MessageHistoryRepository historyRepo = mock(MessageHistoryRepository.class);
        when(historyRepo.findRevokedMutations(any())).thenReturn(List.of());
        MessageHistoryQueryServiceImpl queryService = new MessageHistoryQueryServiceImpl(historyRepo, mock(MessagePreviewResolver.class));

        // 1. 权限过滤导致可见页为空时，仅按 slice.coveredEndSeq() 推进，不得盲目跳到 endSeq=100
        List<MemberVersionRange> ranges = List.of(new MemberVersionRange(5L, Long.MAX_VALUE));
        when(historyRepo.findCommittedMaxSeq("g:sg1")).thenReturn(100L);
        when(historyRepo.findMessagesBySeqRange("g:sg1", 1L, 100L, 50, ranges))
                .thenReturn(new MessageHistoryRepository.MessageRangeSlice(List.of(), 40L, false, 4));

        SeqRangePage emptyVisible = queryService.pullMessagesPageBySeqRange("g:sg1", 1L, 100L, 50, ranges);
        assertTrue(emptyVisible.getMessages().isEmpty());
        assertEquals(40L, emptyVisible.getCoveredEndSeq());
        assertEquals(41L, emptyVisible.getNextBeginSeq());
        assertFalse(emptyVisible.isCompleted());
        assertEquals(4, emptyVisible.getScannedBlocks());

        // 2. 即使 committedMaxSeq >= endSeq，被 effectiveLimit 截断的分页绝不可标记 completed=true
        when(historyRepo.findCommittedMaxSeq("s:u1:u2")).thenReturn(200L);
        when(historyRepo.findMessagesBySeqRange("s:u1:u2", 1L, 5L, 2))
                .thenReturn(new MessageHistoryRepository.MessageRangeSlice(
                        List.of(slot(1L), slot(2L), slot(3L)), 5L, true, 1));

        SeqRangePage truncated = queryService.pullMessagesPageBySeqRange("s:u1:u2", 1L, 5L, 2);
        assertEquals(List.of(1L, 2L), truncated.getMessages().stream().map(Message::getSeq).toList());
        assertEquals(2L, truncated.getCoveredEndSeq());
        assertEquals(3L, truncated.getNextBeginSeq());
        assertFalse(truncated.isCompleted());
    }

    @Test
    void emptyPermissionSetShouldFailClosedWithoutScanAndNullSliceShouldThrow() {
        MessageHistoryRepository historyRepo = mock(MessageHistoryRepository.class);
        MessageHistoryQueryServiceImpl queryService = new MessageHistoryQueryServiceImpl(historyRepo, mock(MessagePreviewResolver.class));

        SeqRangePage denied = queryService.pullMessagesPageBySeqRange("g:sg1", 1L, 50L, 100, List.of());
        assertTrue(denied.getMessages().isEmpty());
        assertEquals(0L, denied.getCoveredEndSeq());
        assertEquals(1L, denied.getNextBeginSeq());
        assertTrue(denied.isCompleted());
        verifyNoInteractions(historyRepo);

        when(historyRepo.findCommittedMaxSeq("s:u1:u2")).thenReturn(10L);
        when(historyRepo.findMessagesBySeqRange("s:u1:u2", 1L, 10L, 100)).thenReturn(null);
        assertThrows(IllegalStateException.class,
                () -> queryService.pullMessagesPageBySeqRange("s:u1:u2", 1L, 10L, 100));
        verify(historyRepo, never()).findMessagesBySeqRange(anyString(), anyLong(), anyLong(), anyInt(), anyList());
    }

    @Test
    void revokedMutationOverlayShouldApplyOnCommittedPull() {
        MessageHistoryRepository historyRepo = mock(MessageHistoryRepository.class);
        when(historyRepo.findCommittedMaxSeq("s:u1:u2")).thenReturn(104L);
        when(historyRepo.findMessagesBySeqRange("s:u1:u2", 102L, 102L, 100))
                .thenReturn(new MessageHistoryRepository.MessageRangeSlice(List.of(slot(102L)), 102L, true, 1));
        MessageMutation revoked = new MessageMutation();
        revoked.setServerMsgId("srv-102");
        revoked.setMutationVersion(1L);
        revoked.setOperatorUserId("u1");
        revoked.setCreatedAt(Instant.ofEpochMilli(2_000L));
        when(historyRepo.findRevokedMutations(List.of("srv-102"))).thenReturn(List.of(revoked));

        MessageHistoryQueryServiceImpl queryService = new MessageHistoryQueryServiceImpl(historyRepo, mock(MessagePreviewResolver.class));
        SeqRangePage page = queryService.pullMessagesPageBySeqRange("s:u1:u2", 102L, 102L, 100);

        assertEquals(1, page.getMessages().size());
        assertEquals(MessageStatus.REVOKED, page.getMessages().get(0).getStatus());
        assertNull(page.getMessages().get(0).getContent());
        assertTrue(page.isCompleted());
    }

    private static MessageSlot slot(long seq) {
        MessageSlot slot = new MessageSlot();
        slot.setSeq(seq);
        slot.setServerMsgId("srv-" + seq);
        slot.setClientMsgId("cli-" + seq);
        slot.setSenderId("u1");
        slot.setReceiverId("u2");
        slot.setSessionType(ChatType.PRIVATE.getCode());
        slot.setContentType(ContentType.TEXT.getCode());
        slot.setContent(("msg-" + seq).getBytes(StandardCharsets.UTF_8));
        slot.setStatus(MessageStatus.ACCEPTED.getCode());
        return slot;
    }
}
