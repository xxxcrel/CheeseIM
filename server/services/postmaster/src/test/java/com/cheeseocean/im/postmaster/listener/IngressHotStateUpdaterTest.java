package com.cheeseocean.im.postmaster.listener;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

/**
 * {@link IngressHotStateUpdater} 单元测试：验证仅按会话 O(1) 推进 {@code conv:maxSeq} /
 * {@code conv:pubState}，不再对个人做 {@code user_max_seq} 或未读写扩散。
 */
class IngressHotStateUpdaterTest {

    @Test
    void shouldAdvanceSingleConversationPlainMaxSeqOnly() {
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        IngressHotStateUpdater updater = new IngressHotStateUpdater(stateStore);

        Message m1 = privateMsg("u1", "u2", 10L);
        Message m2 = privateMsg("u1", "u2", 11L);

        updater.advanceHotState(List.of(
                new IngressHotStateUpdater.ConversationMessageBatch("s:u1:u2", 10L, 11L, List.of(m1, m2))),
                false);

        verify(stateStore).setConversationMaxSeq("s:u1:u2", 11L);
        verifyNoMoreInteractions(stateStore);
    }

    @Test
    void shouldUseBatchAndVersionedGroupPublishForMultiConversationBatches() {
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        IngressHotStateUpdater updater = new IngressHotStateUpdater(stateStore);

        Message pm = privateMsg("u1", "u2", 3L);
        Message gm1 = groupMsg("u1", "crew", 8L, 4L);
        Message gm2 = groupMsg("u3", "crew", 9L, 5L);

        updater.advanceHotState(List.of(
                new IngressHotStateUpdater.ConversationMessageBatch("s:u1:u2", 3L, 3L, List.of(pm)),
                new IngressHotStateUpdater.ConversationMessageBatch("g:crew", 8L, 9L, List.of(gm1, gm2))),
                true);

        verify(stateStore).advanceConversationPublishedBatch(Map.of(
                "s:u1:u2", new ConversationStateStore.PublishedProgress(3L, 0L),
                "g:crew", new ConversationStateStore.PublishedProgress(9L, 5L)));
        verifyNoMoreInteractions(stateStore);
    }

    private static Message privateMsg(String senderId, String receiverId, long seq) {
        Message msg = new Message();
        msg.setSenderId(senderId);
        msg.setReceiverId(receiverId);
        msg.setChatType(ChatType.PRIVATE);
        msg.setSeq(seq);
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
