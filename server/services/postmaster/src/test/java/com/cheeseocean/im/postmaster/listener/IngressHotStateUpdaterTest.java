package com.cheeseocean.im.postmaster.listener;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.MessageOptions;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.postmaster.service.UserMaxSeqPersistenceWriter;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

/**
 * {@link IngressHotStateUpdater} 单元测试：覆盖单批/多批热用户水位推进、
 * {@code needUnreadCount=false} 过滤及群成员版本与 {@code maxSeq} 成对推进。
 */
class IngressHotStateUpdaterTest {

    @Test
    void shouldAdvanceSingleConversationUserAndPlainMaxSeq() {
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        UserMaxSeqPersistenceWriter writer = mock(UserMaxSeqPersistenceWriter.class);
        IngressHotStateUpdater updater = new IngressHotStateUpdater(stateStore, writer);

        Message m1 = privateMsg("u1", "u2", 10L, true);
        Message m2 = privateMsg("u1", "u2", 11L, false);

        updater.advanceHotState(List.of(
                new IngressHotStateUpdater.ConversationMessageBatch("s:u1:u2", 10L, 11L, List.of(m1, m2))),
                false);

        verify(stateStore).advanceUserMaxSeq("u1", "s:u1:u2", 11L, 10L, List.of());
        verify(stateStore).advanceUserMaxSeq("u2", "s:u1:u2", 11L, 10L, List.of(10L));
        verify(stateStore).setConversationMaxSeq("s:u1:u2", 11L);
        verify(writer).enqueue("u1", "s:u1:u2", 11L);
        verify(writer).enqueue("u2", "s:u1:u2", 11L);
        verifyNoMoreInteractions(stateStore, writer);
    }

    @Test
    void shouldUseBatchAndVersionedGroupPublishForMultiConversationBatches() {
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        UserMaxSeqPersistenceWriter writer = mock(UserMaxSeqPersistenceWriter.class);
        IngressHotStateUpdater updater = new IngressHotStateUpdater(stateStore, writer);

        Message pm = privateMsg("u1", "u2", 3L, true);
        Message gm1 = groupMsg("u1", "crew", 8L, 4L);
        Message gm2 = groupMsg("u3", "crew", 9L, 5L);

        updater.advanceHotState(List.of(
                new IngressHotStateUpdater.ConversationMessageBatch("s:u1:u2", 3L, 3L, List.of(pm)),
                new IngressHotStateUpdater.ConversationMessageBatch("g:crew", 8L, 9L, List.of(gm1, gm2))),
                true);

        verify(stateStore).advanceUserMaxSeqBatch(List.of(
                new ConversationStateStore.UserMaxSeqAdvance("u1", "s:u1:u2", 3L, 3L, List.of()),
                new ConversationStateStore.UserMaxSeqAdvance("u2", "s:u1:u2", 3L, 3L, List.of(3L))));
        verify(stateStore).advanceConversationPublishedBatch(Map.of(
                "s:u1:u2", new ConversationStateStore.PublishedProgress(3L, 0L),
                "g:crew", new ConversationStateStore.PublishedProgress(9L, 5L)));
        verify(writer).enqueue("u1", "s:u1:u2", 3L);
        verify(writer).enqueue("u2", "s:u1:u2", 3L);
        verifyNoMoreInteractions(stateStore, writer);
    }

    private static Message privateMsg(String senderId, String receiverId, long seq, boolean countUnread) {
        Message msg = new Message();
        msg.setSenderId(senderId);
        msg.setReceiverId(receiverId);
        msg.setChatType(ChatType.PRIVATE);
        msg.setSeq(seq);
        MessageOptions options = new MessageOptions();
        options.setNeedUnreadCount(countUnread);
        msg.setOptions(options);
        return msg;
    }

    private static Message groupMsg(String senderId, String groupId, long seq, long membershipVersion) {
        Message msg = new Message();
        msg.setSenderId(senderId);
        msg.setGroupId(groupId);
        msg.setChatType(ChatType.GROUP);
        msg.setSeq(seq);
        msg.setMembershipVersion(membershipVersion);
        return msg;
    }
}
