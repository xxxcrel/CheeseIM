package com.cheeseocean.im.postmaster.history;

import com.cheeseocean.im.common.api.dto.message.SeqRangePage;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.history.model.MessageSlot;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 验证历史异步落库滞后于 Redis maxSeq 时的 durableSeq 读后写一致性守卫。
 *
 * @author xxxcrel
 */
class HistoryQueryServiceDurableSeqTest {

    @Test
    @SuppressWarnings("unchecked")
    void pullShouldClampToDurableSeqAndMarkIncompleteWhenHistoryLags() {
        MessageHistoryRepository historyRepo = mock(MessageHistoryRepository.class);
        MessagePreviewResolver previewResolver = mock(MessagePreviewResolver.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        ObjectProvider<ConversationStateStore> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(stateStore);
        when(stateStore.getConversationDurableSeq("s:u1:u2")).thenReturn(5L);

        MessageSlot slot5 = new MessageSlot();
        slot5.setSeq(5L);
        slot5.setServerMsgId("msg-5");
        when(historyRepo.findMessagesBySeqRange("s:u1:u2", 1L, 5L, 100))
                .thenReturn(new MessageHistoryRepository.MessageRangeSlice(List.of(slot5), 5L, true, 1));
        when(historyRepo.findRevokedMutations(List.of("msg-5"))).thenReturn(List.of());

        HistoryQueryService service = new HistoryQueryService(historyRepo, previewResolver, provider);
        SeqRangePage page = service.pullMessagesPageBySeqRange("s:u1:u2", 1L, 10L, 100);

        assertEquals(5L, page.getCoveredEndSeq());
        assertEquals(6L, page.getNextBeginSeq());
        assertFalse(page.isCompleted());
        assertEquals(1, page.getMessages().size());
        verify(historyRepo).findMessagesBySeqRange("s:u1:u2", 1L, 5L, 100);
    }

    @Test
    @SuppressWarnings("unchecked")
    void pullShouldReturnEmptyIncompletePageWhenBeginSeqExceedsDurableSeq() {
        MessageHistoryRepository historyRepo = mock(MessageHistoryRepository.class);
        MessagePreviewResolver previewResolver = mock(MessagePreviewResolver.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        ObjectProvider<ConversationStateStore> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(stateStore);
        when(stateStore.getConversationDurableSeq("s:u1:u2")).thenReturn(5L);

        HistoryQueryService service = new HistoryQueryService(historyRepo, previewResolver, provider);
        SeqRangePage page = service.pullMessagesPageBySeqRange("s:u1:u2", 6L, 10L, 100);

        assertEquals(5L, page.getCoveredEndSeq());
        assertEquals(6L, page.getNextBeginSeq());
        assertFalse(page.isCompleted());
        assertTrue(page.getMessages().isEmpty());
        verifyNoInteractions(historyRepo);
    }
}
