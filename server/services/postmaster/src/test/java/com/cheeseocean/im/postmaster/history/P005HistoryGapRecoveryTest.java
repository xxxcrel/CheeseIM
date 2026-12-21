package com.cheeseocean.im.postmaster.history;

import com.cheeseocean.im.common.api.business.domain.ConversationControlEvent;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.SeqRangePage;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.MessageStatus;
import com.cheeseocean.im.common.api.event.HistoryEvent;
import com.cheeseocean.im.common.core.business.repository.ConversationControlEventRepository;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.history.model.MessageMutation;
import com.cheeseocean.im.common.core.history.model.MessageSlot;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P0-05 回归与反例测试：区分未使用空号与承诺未落盘空洞，验证越过游标后的迟到历史补齐与先撤回后补写。
 *
 * @author xxxcrel
 */
class P005HistoryGapRecoveryTest {

    @Test
    @SuppressWarnings("unchecked")
    void unusedHole102ShouldCompleteNormallyWhileCommittedPending102ShouldHoldSafeFrontierAt101() {
        MessageHistoryRepository historyRepo = mock(MessageHistoryRepository.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        ObjectProvider<ConversationStateStore> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(stateStore);
        when(stateStore.getConversationDurableSeq("s:u1:u2")).thenReturn(104L);

        // 对照组：102 永未使用（无在途待落盘记录），101/103/104 正常拉完且 completed=true
        when(stateStore.getMinPendingHistorySeq("s:u1:u2")).thenReturn(null);
        when(historyRepo.findMessagesBySeqRange("s:u1:u2", 101L, 104L, 100))
                .thenReturn(new MessageHistoryRepository.MessageRangeSlice(
                        List.of(slot(101L), slot(103L), slot(104L)), 104L, true, 1));
        when(historyRepo.findRevokedMutations(any())).thenReturn(List.of());

        HistoryQueryService queryService = new HistoryQueryService(
                historyRepo, mock(MessagePreviewResolver.class), provider);

        SeqRangePage unusedHolePage = queryService.pullMessagesPageBySeqRange("s:u1:u2", 101L, 104L, 100);
        assertEquals(List.of(101L, 103L, 104L),
                unusedHolePage.getMessages().stream().map(Message::getSeq).toList());
        assertEquals(104L, unusedHolePage.getCoveredEndSeq());
        assertTrue(unusedHolePage.isCompleted(), "未使用空号 102 不应阻断同步推进");

        // 反例组：102 已承诺落库但仍在途，103/104 先落库使 durableSeq=104；查询必须停在 101 且 completed=false
        when(stateStore.getMinPendingHistorySeq("s:u1:u2")).thenReturn(102L);
        when(historyRepo.findMessagesBySeqRange("s:u1:u2", 101L, 101L, 100))
                .thenReturn(new MessageHistoryRepository.MessageRangeSlice(List.of(slot(101L)), 101L, true, 1));

        SeqRangePage pendingGapPage = queryService.pullMessagesPageBySeqRange("s:u1:u2", 101L, 104L, 100);
        assertEquals(List.of(101L), pendingGapPage.getMessages().stream().map(Message::getSeq).toList());
        assertEquals(101L, pendingGapPage.getCoveredEndSeq(), "在途 102 未落库前安全上界必须停在 101");
        assertEquals(102L, pendingGapPage.getNextBeginSeq());
        assertFalse(pendingGapPage.isCompleted(), "存在更小未落盘 seq 时禁止返回 completed=true");
    }

    @Test
    void lateHistory102AfterCursor104ShouldEmitIdempotentGapRepairControlEventAndInvalidateReceiverUnread() {
        MessageHistoryRepository historyRepo = mock(MessageHistoryRepository.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        ConversationControlEventRepository controlEventRepo = mock(ConversationControlEventRepository.class);
        // durableSeq 已推进到 104（客户端已推进至 104）
        when(stateStore.getConversationDurableSeqBatch(any())).thenReturn(Map.of("s:u1:u2", 104L));
        when(stateStore.getConversationDurableSeq("s:u1:u2")).thenReturn(104L);

        BlockHistoryPersistenceService service = createPersistenceService(
                historyRepo, stateStore, controlEventRepo);

        HistoryEvent late102 = new HistoryEvent();
        late102.setConversationId("s:u1:u2");
        late102.setBeginSeq(102L);
        late102.setEndSeq(102L);
        late102.setMessages(List.of(privateMsg("u1", "u2", 102L, "srv-102")));

        service.persist(late102);

        ArgumentCaptor<ConversationControlEvent> eventCaptor = ArgumentCaptor.forClass(ConversationControlEvent.class);
        verify(controlEventRepo).append(eventCaptor.capture());
        ConversationControlEvent repairEvent = eventCaptor.getValue();
        assertEquals("s:u1:u2", repairEvent.getConversationId());
        assertEquals("gap:s:u1:u2:102:102", repairEvent.getEventId());
        assertTrue(repairEvent.getTargetUserIds().containsAll(List.of("u1", "u2")));
        assertTrue(repairEvent.getPayload().contains("\"beginSeq\":102"));
        assertTrue(repairEvent.getPayload().contains("\"endSeq\":102"));
        // 非发送方热未读必须失效，避免展示过时未读
        verify(stateStore).invalidateUnreadBatch(List.of("u2"), "s:u1:u2");
    }

    @Test
    @SuppressWarnings("unchecked")
    void revokedBeforeLateWriteShouldStillReturnRevokedOverlayOnPull() {
        MessageHistoryRepository historyRepo = mock(MessageHistoryRepository.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        ObjectProvider<ConversationStateStore> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(stateStore);
        when(stateStore.getConversationDurableSeq("s:u1:u2")).thenReturn(104L);

        when(historyRepo.findMessagesBySeqRange("s:u1:u2", 102L, 102L, 100))
                .thenReturn(new MessageHistoryRepository.MessageRangeSlice(List.of(slot(102L)), 102L, true, 1));
        MessageMutation revoked = new MessageMutation();
        revoked.setServerMsgId("srv-102");
        revoked.setMutationVersion(1L);
        revoked.setOperatorUserId("u1");
        revoked.setCreatedAt(Instant.ofEpochMilli(2_000L));
        when(historyRepo.findRevokedMutations(List.of("srv-102"))).thenReturn(List.of(revoked));

        HistoryQueryService queryService = new HistoryQueryService(
                historyRepo, mock(MessagePreviewResolver.class), provider);
        SeqRangePage page = queryService.pullMessagesPageBySeqRange("s:u1:u2", 102L, 102L, 100);

        assertEquals(1, page.getMessages().size());
        assertEquals(MessageStatus.REVOKED, page.getMessages().get(0).getStatus());
        assertEquals(null, page.getMessages().get(0).getContent());
    }

    private static BlockHistoryPersistenceService createPersistenceService(
            MessageHistoryRepository historyRepo,
            ConversationStateStore stateStore,
            ConversationControlEventRepository controlEventRepo) {
        return new BlockHistoryPersistenceService(historyRepo, stateStore, controlEventRepo);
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

    private static Message privateMsg(String sender, String receiver, long seq, String serverMsgId) {
        Message msg = new Message();
        msg.setSeq(seq);
        msg.setServerMsgId(serverMsgId);
        msg.setClientMsgId("cli-" + seq);
        msg.setSenderId(sender);
        msg.setReceiverId(receiver);
        msg.setChatType(ChatType.PRIVATE);
        msg.setContentType(ContentType.TEXT);
        msg.setContent(("body-" + seq).getBytes(StandardCharsets.UTF_8));
        return msg;
    }
}
