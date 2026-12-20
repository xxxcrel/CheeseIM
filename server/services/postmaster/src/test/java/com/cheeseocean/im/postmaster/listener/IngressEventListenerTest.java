package com.cheeseocean.im.postmaster.listener;

import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.dto.conversation.EnsureSingleConversationRequest;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.MessageOptions;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.GroupSendPermissionCode;
import com.cheeseocean.im.common.api.enums.GroupTypeEnum;
import com.cheeseocean.im.common.api.event.GroupFanoutEvent;
import com.cheeseocean.im.common.api.event.HistoryEvent;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionDecision;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionResult;
import com.cheeseocean.im.common.api.protocol.ProtoHistoryEventMapper;
import com.cheeseocean.im.common.api.protocol.ProtoMessageMapper;
import com.cheeseocean.im.common.api.protocol.proto.ProtoMessage;
import com.cheeseocean.im.common.core.constants.TopicNames;
import com.cheeseocean.im.common.core.queue.KeyedMessage;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.common.core.store.idempotency.ingress.IngressMessageInboxStore;
import com.cheeseocean.im.common.core.store.sequence.SequenceRange;
import com.cheeseocean.im.postmaster.sender.HistoryEventProducer;
import com.cheeseocean.im.postmaster.sender.MessageProducer;
import com.cheeseocean.im.postmaster.service.ConversationSeqService;
import com.cheeseocean.im.postmaster.service.DefaultMessagePolicyEngine;
import com.cheeseocean.im.postmaster.service.GroupFanoutPlanner;
import com.cheeseocean.im.postmaster.service.GroupMembershipFacade;
import com.cheeseocean.im.postmaster.service.UserMaxSeqPersistenceWriter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.LinkedHashMap;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentCaptor.forClass;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * @author xxxcrel
 */
class IngressEventListenerTest {

    private static ConversationSeqService.SeqBatch seqBatch(long start, long end) {
        return new ConversationSeqService.SeqBatch(new SequenceRange(start, end));
    }

    @Test
    void shouldPublishHistoryAndDeliveryForSingleChat() throws Exception {
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        GroupMembershipFacade groupMembershipFacade = mock(GroupMembershipFacade.class);
        ConversationSeqService conversationSeqService = mock(ConversationSeqService.class);
        when(conversationSeqService.allocateBatch("s:userA:userB", 1)).thenReturn(seqBatch(1001L, 1001L));

        IngressEventListener listener = listener(
                queueAdapter, groupMembershipFacade, conversationSeqService);

        listener.handle(List.of(singleMessage()));

        var historyCaptor = forClass(byte[].class);
        verify(queueAdapter).send(eq(TopicNames.HISTORY), eq("s:userA:userB"), historyCaptor.capture());
        List<KeyedMessage<byte[]>> deliveries = captureDeliveryBatch(queueAdapter);

        HistoryEvent history = ProtoHistoryEventMapper.parse(historyCaptor.getValue());
        Message delivery = ProtoMessageMapper.fromProto(
                ProtoMessage.parseFrom(deliveries.get(0).payload()));

        assertEquals(1001L, history.getBeginSeq());
        assertEquals(1001L, history.getEndSeq());
        assertEquals(1000L, history.getLastMaxSeq());
        assertEquals(1001L, history.getMessages().get(0).getSeq());
        assertEquals("userB", delivery.getReceiverId());
        assertEquals(1001L, delivery.getSeq());
    }

    @Test
    void shouldAtomicallyAdvanceDirectParticipantMaxSeqAndReceiverUnread() {
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        ConversationSeqService conversationSeqService = mock(ConversationSeqService.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        UserMaxSeqPersistenceWriter writer = mock(UserMaxSeqPersistenceWriter.class);
        when(conversationSeqService.allocateBatch("s:userA:userB", 1)).thenReturn(seqBatch(1001L, 1001L));
        IngressEventListener listener = new IngressEventListener(
                new MessageProducer(queueAdapter), new HistoryEventProducer(queueAdapter),
                mock(GroupMembershipFacade.class), conversationSeqService,
                new DefaultMessagePolicyEngine(), new GroupFanoutPlanner(500, 10, 524288),
                stateStore, writer, inboxStore());
        ReflectionTestUtils.setField(listener, "conversationService", mock(ConversationService.class));

        listener.handle(List.of(singleMessage()));

        verify(stateStore).advanceUserMaxSeq("userA", "s:userA:userB", 1001L, 1001L, List.of());
        verify(stateStore).advanceUserMaxSeq("userB", "s:userA:userB", 1001L, 1001L, List.of(1001L));
        verify(writer).enqueue("userA", "s:userA:userB", 1001L);
        verify(writer).enqueue("userB", "s:userA:userB", 1001L);
        verify(stateStore).setConversationMaxSeq("s:userA:userB", 1001L);
    }

    @Test
    void shouldBatchAllocateSeqsForMultipleMessages() throws Exception {
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        GroupMembershipFacade groupMembershipFacade = mock(GroupMembershipFacade.class);
        ConversationSeqService conversationSeqService = mock(ConversationSeqService.class);
        when(conversationSeqService.allocateBatch("s:userA:userB", 2)).thenReturn(seqBatch(10L, 11L));

        IngressEventListener listener = listener(
                queueAdapter, groupMembershipFacade, conversationSeqService);

        Message first = singleMessage();
        Message second = singleMessage();
        second.setClientMsgId("client-single-2");
        second.setServerMsgId("msg-single-2");
        listener.handle(List.of(first, second));

        var historyCaptor = forClass(byte[].class);
        verify(queueAdapter).send(eq(TopicNames.HISTORY), eq("s:userA:userB"), historyCaptor.capture());
        HistoryEvent history = ProtoHistoryEventMapper.parse(historyCaptor.getValue());

        assertEquals(10L, history.getBeginSeq());
        assertEquals(11L, history.getEndSeq());
        assertEquals(9L, history.getLastMaxSeq());
        assertEquals(2, history.getMessages().size());
        assertEquals(10L, history.getMessages().get(0).getSeq());
        assertEquals(11L, history.getMessages().get(1).getSeq());
        List<KeyedMessage<byte[]>> deliveries = captureDeliveryBatch(queueAdapter);
        assertEquals(2, deliveries.size());
        assertEquals("s:userA:userB", deliveries.get(0).key());
        assertEquals("s:userA:userB", deliveries.get(1).key());
    }

    @Test
    void shouldPublishCompactGroupFanoutJobForNormalGroup() throws Exception {
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        GroupMembershipFacade groupMembershipFacade = mock(GroupMembershipFacade.class);
        ConversationSeqService conversationSeqService = mock(ConversationSeqService.class);
        when(conversationSeqService.allocateBatch("g:crew", 1)).thenReturn(seqBatch(2002L, 2002L));
        when(groupMembershipFacade.loadGroupType("crew")).thenReturn(GroupTypeEnum.NORMAL_GROUP);

        IngressEventListener listener = listener(
                queueAdapter, groupMembershipFacade, conversationSeqService);

        listener.handle(List.of(groupMessage()));

        // history 仍是单条会话级 event
        verify(queueAdapter).send(eq(TopicNames.HISTORY), eq("g:crew"), ArgumentMatchers.any(byte[].class));
        ArgumentCaptor<byte[]> fanout = forClass(byte[].class);
        verify(queueAdapter).send(eq(TopicNames.GROUP_FANOUT), eq("g:crew"), fanout.capture());
        GroupFanoutEvent event = new ObjectMapper().readValue(fanout.getValue(), GroupFanoutEvent.class);
        assertEquals("crew", event.getGroupId());
        assertEquals(2002L, event.getMessages().get(0).getSeq());
        verify(groupMembershipFacade, never()).loadGroupMembers("crew");
    }

    @Test
    void shouldPublishGroupHistoryButSkipDeliveryForSuperGroup() {
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        GroupMembershipFacade groupMembershipFacade = mock(GroupMembershipFacade.class);
        ConversationSeqService conversationSeqService = mock(ConversationSeqService.class);
        when(conversationSeqService.allocateBatch("g:crew", 1)).thenReturn(seqBatch(2002L, 2002L));
        when(groupMembershipFacade.loadGroupType("crew")).thenReturn(GroupTypeEnum.SUPER_GROUP);

        IngressEventListener listener = listener(
                queueAdapter, groupMembershipFacade, conversationSeqService);

        listener.handle(List.of(groupMessage()));

        verify(queueAdapter).send(eq(TopicNames.HISTORY), eq("g:crew"), ArgumentMatchers.any(byte[].class));
        verify(queueAdapter, never()).sendBatch(eq(TopicNames.DELIVERY), anyList());
        verify(groupMembershipFacade, never()).loadGroupMembers("crew");
    }

    @Test
    void shouldFailClosedWhenGroupTypeUnknown() {
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        GroupMembershipFacade groupMembershipFacade = mock(GroupMembershipFacade.class);
        ConversationSeqService conversationSeqService = mock(ConversationSeqService.class);
        when(conversationSeqService.allocateBatch("g:crew", 1)).thenReturn(seqBatch(2002L, 2002L));
        when(groupMembershipFacade.loadGroupType("crew")).thenReturn(null);
        when(groupMembershipFacade.loadGroupMembers("crew")).thenReturn(List.of("u1", "u2"));

        IngressEventListener listener = listener(
                queueAdapter, groupMembershipFacade, conversationSeqService);

        assertThrows(IllegalStateException.class, () -> listener.handle(List.of(groupMessage())));
    }

    @Test
    void shouldSkipDeliveryWhenOnlinePushIsDisabled() {
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        GroupMembershipFacade groupMembershipFacade = mock(GroupMembershipFacade.class);
        ConversationSeqService conversationSeqService = mock(ConversationSeqService.class);
        when(conversationSeqService.allocateBatch("s:userA:userB", 1)).thenReturn(seqBatch(1001L, 1001L));

        IngressEventListener listener = listener(
                queueAdapter, groupMembershipFacade, conversationSeqService);

        Message message = singleMessage();
        message.getOptions().setNeedOnlinePush(false);

        listener.handle(List.of(message));

        verify(queueAdapter).send(eq(TopicNames.HISTORY), eq("s:userA:userB"), ArgumentMatchers.any(byte[].class));
        verify(queueAdapter, never()).sendBatch(eq(TopicNames.DELIVERY), anyList());
    }

    @Test
    void shouldCreateSingleConversationWhenFirstMessageArrives() {
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        GroupMembershipFacade groupMembershipFacade = mock(GroupMembershipFacade.class);
        ConversationSeqService conversationSeqService = mock(ConversationSeqService.class);
        ConversationService conversationService = mock(ConversationService.class);
        when(conversationSeqService.allocateBatch("s:userA:userB", 1)).thenReturn(seqBatch(1L, 1L));

        IngressEventListener listener = listener(
                queueAdapter, groupMembershipFacade, conversationSeqService, conversationService);

        listener.handle(List.of(singleMessage()));

        EnsureSingleConversationRequest expected = new EnsureSingleConversationRequest();
        expected.setSenderId("userA");
        expected.setReceiverId("userB");
        expected.setConversationId("s:userA:userB");
        expected.setConversationType(ChatType.PRIVATE.getCode());
        expected.setTriggerSeq(1L);
        verify(conversationService).ensureSingleChatConversations(List.of(expected));
    }

    @Test
    void shouldCreateGroupConversationWhenFirstGroupMessageArrives() throws Exception {
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        GroupMembershipFacade groupMembershipFacade = mock(GroupMembershipFacade.class);
        ConversationSeqService conversationSeqService = mock(ConversationSeqService.class);
        ConversationService conversationService = mock(ConversationService.class);
        when(groupMembershipFacade.loadGroupType("crew")).thenReturn(GroupTypeEnum.NORMAL_GROUP);
        when(groupMembershipFacade.loadGroupMembers("crew")).thenReturn(List.of("u1", "u2", "u3"));
        when(conversationSeqService.allocateBatch("g:crew", 1)).thenReturn(seqBatch(1L, 1L));

        IngressEventListener listener = listener(
                queueAdapter, groupMembershipFacade, conversationSeqService, conversationService);

        listener.handle(List.of(groupMessage()));

        ArgumentCaptor<byte[]> fanout = forClass(byte[].class);
        verify(queueAdapter).send(eq(TopicNames.GROUP_FANOUT), eq("g:crew"), fanout.capture());
        GroupFanoutEvent event = new ObjectMapper().readValue(fanout.getValue(), GroupFanoutEvent.class);
        Assertions.assertTrue(event.isCreateConversation());
        verify(groupMembershipFacade, never()).loadGroupMembers("crew");
        verify(conversationService, never()).ensureGroupChatConversations(anyString(), anyString(), anyList(), org.mockito.ArgumentMatchers.anyLong());
    }

    @Test
    void shouldUseNotificationConversationForNotificationMessages() throws Exception {
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        GroupMembershipFacade groupMembershipFacade = mock(GroupMembershipFacade.class);
        ConversationSeqService conversationSeqService = mock(ConversationSeqService.class);
        when(conversationSeqService.allocateBatch("n:userB", 1)).thenReturn(seqBatch(1L, 1L));

        IngressEventListener listener = listener(
                queueAdapter, groupMembershipFacade, conversationSeqService);

        listener.handle(List.of(notificationMessage()));

        var historyCaptor = forClass(byte[].class);
        verify(queueAdapter).send(eq(TopicNames.HISTORY), eq("n:userB"), historyCaptor.capture());
        List<KeyedMessage<byte[]>> deliveries = captureDeliveryBatch(queueAdapter);
        assertEquals("n:userB", deliveries.get(0).key());

        HistoryEvent history = ProtoHistoryEventMapper.parse(historyCaptor.getValue());
        assertEquals("n:userB", history.getConversationId());
        assertEquals(1L, history.getMessages().get(0).getSeq());
    }

    @Test
    void shouldDiscardLegacyReadReceiptBecauseChatReadIsTheOnlyReadPath() {
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        GroupMembershipFacade groupMembershipFacade = mock(GroupMembershipFacade.class);
        ConversationSeqService conversationSeqService = mock(ConversationSeqService.class);

        IngressEventListener listener = listener(
                queueAdapter, groupMembershipFacade, conversationSeqService);

        Message message = readReceiptMessage();
        message.getOptions().setNeedHistory(false);
        message.getOptions().setNeedOnlinePush(false);

        listener.handle(List.of(message));

        verify(conversationSeqService, never()).allocateBatch(eq("s:userA:userB"), anyInt());
        verify(queueAdapter, never()).send(eq(TopicNames.HISTORY), eq("s:userA:userB"), ArgumentMatchers.any(byte[].class));
        verify(queueAdapter, never()).sendBatch(eq(TopicNames.DELIVERY), anyList());
    }

    @Test
    void shouldEncodeOriginalContentInDeliveryPayload() throws Exception {
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        GroupMembershipFacade groupMembershipFacade = mock(GroupMembershipFacade.class);
        ConversationSeqService conversationSeqService = mock(ConversationSeqService.class);
        when(conversationSeqService.allocateBatch("s:userA:userB", 1)).thenReturn(seqBatch(77L, 77L));

        IngressEventListener listener = listener(
                queueAdapter, groupMembershipFacade, conversationSeqService);

        Message message = singleMessage();
        listener.handle(List.of(message));

        List<KeyedMessage<byte[]>> deliveries = captureDeliveryBatch(queueAdapter);
        Message actual = ProtoMessageMapper.fromProto(
                ProtoMessage.parseFrom(deliveries.get(0).payload()));

        assertArrayEquals("hello".getBytes(), actual.getContent());
        assertEquals(77L, actual.getSeq());
    }

    @Test
    void shouldPropagateIngressFailureToQueueContainer() {
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        GroupMembershipFacade groupMembershipFacade = mock(GroupMembershipFacade.class);
        ConversationSeqService conversationSeqService = mock(ConversationSeqService.class);
        when(conversationSeqService.allocateBatch("s:userA:userB", 1))
                .thenThrow(new IllegalStateException("sequence unavailable"));

        IngressEventListener listener = listener(
                queueAdapter, groupMembershipFacade, conversationSeqService);

        assertThrows(IllegalStateException.class, () -> listener.onMessage(List.of(singleMessage())));
    }

    @Test
    void shouldNotQueryGroupMembersOnIngressThread() {
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        GroupMembershipFacade groupMembershipFacade = mock(GroupMembershipFacade.class);
        ConversationSeqService conversationSeqService = mock(ConversationSeqService.class);
        when(conversationSeqService.allocateBatch("g:crew", 1)).thenReturn(seqBatch(2002L, 2002L));
        when(groupMembershipFacade.loadGroupType("crew"))
                .thenReturn(GroupTypeEnum.NORMAL_GROUP);
        when(groupMembershipFacade.loadGroupMembers("crew"))
                .thenThrow(new IllegalStateException("membership unavailable"));

        IngressEventListener listener = listener(
                queueAdapter, groupMembershipFacade, conversationSeqService);

        listener.onMessage(List.of(groupMessage()));
        verify(queueAdapter).send(eq(TopicNames.GROUP_FANOUT), eq("g:crew"), ArgumentMatchers.any(byte[].class));
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static List<KeyedMessage<byte[]>> captureDeliveryBatch(QueueAdapter queueAdapter) {
        ArgumentCaptor<List<KeyedMessage<byte[]>>> captor = ArgumentCaptor.forClass((Class) List.class);
        verify(queueAdapter).sendBatch(eq(TopicNames.DELIVERY), captor.capture());
        return captor.getValue();
    }

    private static IngressEventListener listener(
            QueueAdapter queueAdapter,
            GroupMembershipFacade groupMembershipFacade,
            ConversationSeqService conversationSeqService) {
        return listener(queueAdapter, groupMembershipFacade, conversationSeqService,
                mock(ConversationService.class));
    }

    private static IngressEventListener listener(
            QueueAdapter queueAdapter,
            GroupMembershipFacade groupMembershipFacade,
            ConversationSeqService conversationSeqService,
            ConversationService conversationService) {
        when(groupMembershipFacade.checkSendPermissions(anyString(), anyList())).thenAnswer(invocation -> {
            String groupId = invocation.getArgument(0);
            List<String> senderIds = invocation.getArgument(1);
            GroupMessageSendPermissionResult result =
                    new GroupMessageSendPermissionResult();
            result.setGroupId(groupId);
            result.setGroupType(groupMembershipFacade.loadGroupType(groupId));
            result.setMembershipVersion(1L);
            result.setDecisions(senderIds.stream()
                    .map(senderId -> GroupMessageSendPermissionDecision.of(
                            senderId,
                            GroupSendPermissionCode.ALLOWED,
                            0L))
                    .toList());
            return result;
        });
        return new IngressEventListener(
                new MessageProducer(queueAdapter),
                new HistoryEventProducer(queueAdapter),
                groupMembershipFacade,
                conversationSeqService,
                new DefaultMessagePolicyEngine(),
                new GroupFanoutPlanner(500, 10, 524288),
                inboxStore(),
                conversationService
        );
    }

    private static IngressMessageInboxStore inboxStore() {
        IngressMessageInboxStore store = mock(IngressMessageInboxStore.class);
        when(store.claimBatch(anyList(), anyString(), anyLong())).thenAnswer(invocation -> {
            List<IngressMessageInboxStore.ClaimRequest> requests = invocation.getArgument(0);
            long leaseUntil = invocation.<Long>getArgument(2) + 30_000L;
            return requests.stream()
                    .map(request -> new IngressMessageInboxStore.Claim(
                            request.key(),
                            IngressMessageInboxStore.ClaimStatus.ACQUIRED,
                            0L,
                            leaseUntil))
                    .toList();
        });
        when(store.bindSequences(anyList(), anyString())).thenAnswer(invocation -> {
            List<IngressMessageInboxStore.SequenceBinding> bindings = invocation.getArgument(0);
            LinkedHashMap<String, Long> result = new LinkedHashMap<>();
            bindings.forEach(binding -> result.put(binding.key(), binding.proposedSeq()));
            return result;
        });
        return store;
    }

    private static Message singleMessage() {
        MessageOptions options = new MessageOptions();
        options.setNeedHistory(true);
        options.setNeedOnlinePush(true);
        options.setNeedOfflinePush(true);
        options.setSenderSync(false);

        Message message = new Message();
        message.setClientMsgId("client-single");
        message.setServerMsgId("msg-single");
        message.setSenderId("userA");
        message.setReceiverId("userB");
        message.setChatType(ChatType.PRIVATE);
        message.setContentType(ContentType.TEXT);
        message.setContent("hello".getBytes());
        message.setOptions(options);
        return message;
    }

    private static Message groupMessage() {
        MessageOptions options = new MessageOptions();
        options.setNeedHistory(true);
        options.setNeedOnlinePush(true);
        options.setNeedOfflinePush(true);
        options.setSenderSync(true);

        Message message = new Message();
        message.setClientMsgId("client-group");
        message.setServerMsgId("msg-group");
        message.setSenderId("captain");
        message.setGroupId("crew");
        message.setChatType(ChatType.GROUP);
        message.setContentType(ContentType.TEXT);
        message.setContent("assemble".getBytes());
        message.setOptions(options);
        return message;
    }

    private static Message notificationMessage() {
        MessageOptions options = new MessageOptions();
        options.setNeedHistory(true);
        options.setNeedOnlinePush(true);
        options.setNeedOfflinePush(false);
        options.setNeedUnreadCount(false);
        options.setNeedLastMessage(false);
        options.setNotification(true);

        Message message = new Message();
        message.setClientMsgId("client-notify");
        message.setServerMsgId("msg-notify");
        message.setSenderId("system");
        message.setReceiverId("userB");
        message.setChatType(ChatType.NOTIFICATION);
        message.setContentType(ContentType.SYSTEM_NOTIFY);
        message.setContent("{\"text\":\"you have a new follower\"}".getBytes());
        message.setOptions(options);
        return message;
    }

    private static Message readReceiptMessage() {
        MessageOptions options = new MessageOptions();
        options.setNeedConversation(true);

        Message message = new Message();
        message.setClientMsgId("client-read");
        message.setSenderId("userA");
        message.setReceiverId("userB");
        message.setChatType(ChatType.PRIVATE);
        message.setContentType(ContentType.READ_RECEIPT);
        message.setContent("{\"receiptType\":\"READ_CURSOR\",\"seq\":19}".getBytes());
        message.setOptions(options);
        return message;
    }
}
