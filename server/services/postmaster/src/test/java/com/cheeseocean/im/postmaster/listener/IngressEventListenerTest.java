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
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionDecision;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionResult;
import com.cheeseocean.im.common.api.protocol.QueueMessageMapper;
import com.cheeseocean.im.common.core.constants.TopicNames;
import com.cheeseocean.im.common.core.history.HistoryCommitInput;
import com.cheeseocean.im.common.core.history.HistoryCommitResult;
import com.cheeseocean.im.common.core.history.HistoryCommitStatus;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.queue.KeyedMessage;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.postmaster.delivery.OnlineDeliveryDispatcher;
import com.cheeseocean.im.postmaster.sender.MessageProducer;
import com.cheeseocean.im.postmaster.service.DefaultMessagePolicyEngine;
import com.cheeseocean.im.postmaster.service.GroupFanoutPlanner;
import com.cheeseocean.im.postmaster.service.GroupMembershipFacade;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentCaptor.forClass;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link IngressEventListener} 单元测试：覆盖原子提交、单聊/群聊/通知路由、视图创建与降级控制。
 *
 * @author xxxcrel
 */
class IngressEventListenerTest {

    @Test
    @SuppressWarnings("unchecked")
    void shouldCommitHistoryAndPublishDeliveryForSingleChat() throws Exception {
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        GroupMembershipFacade groupMembershipFacade = mock(GroupMembershipFacade.class);
        MessageHistoryRepository historyRepository = stubHistoryRepo(Map.of("s:userA:userB", 1000L));

        OnlineDeliveryDispatcher deliveryDispatcher = mock(OnlineDeliveryDispatcher.class);
        IngressEventListener listener = listener(
                queueAdapter, deliveryDispatcher, groupMembershipFacade, historyRepository);

        Message msg = singleMessage();
        listener.handle(List.of(msg));

        ArgumentCaptor<List<HistoryCommitInput>> commitCaptor = ArgumentCaptor.forClass((Class) List.class);
        verify(historyRepository).commitBatch(commitCaptor.capture());
        List<HistoryCommitInput> inputs = commitCaptor.getValue();
        assertEquals(1, inputs.size());
        assertEquals("s:userA:userB", inputs.get(0).conversationId());
        assertEquals(1001L, msg.getSeq());

        List<Message> deliveries = captureDeliveryBatch(deliveryDispatcher);
        Message delivery = deliveries.get(0);
        assertEquals("userB", delivery.getReceiverId());
        assertEquals(1001L, delivery.getSeq());
    }

    @Test
    void shouldAdvanceConversationMaxSeqOncePerDirectBatch() {
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        MessageHistoryRepository historyRepository = stubHistoryRepo(Map.of("s:userA:userB", 1000L));
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        IngressEventListener listener = new IngressEventListener(
                new IngressPostCommitFanoutCoordinator(
                        new MessageProducer(queueAdapter, new ObjectMapper(), mock(OnlineDeliveryDispatcher.class), 786432),
                        new GroupFanoutPlanner(500, 10, 524288)),
                mock(GroupMembershipFacade.class),
                new DefaultMessagePolicyEngine(),
                stateStore,
                historyRepository,
                false);
        ReflectionTestUtils.setField(listener, "conversationService", mock(ConversationService.class));

        listener.handle(List.of(singleMessage()));

        verify(stateStore).setConversationMaxSeq("s:userA:userB", 1001L);
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldBatchCommitMultipleMessagesInSingleTransaction() throws Exception {
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        GroupMembershipFacade groupMembershipFacade = mock(GroupMembershipFacade.class);
        MessageHistoryRepository historyRepository = stubHistoryRepo(Map.of("s:userA:userB", 9L));

        OnlineDeliveryDispatcher deliveryDispatcher = mock(OnlineDeliveryDispatcher.class);
        IngressEventListener listener = listener(
                queueAdapter, deliveryDispatcher, groupMembershipFacade, historyRepository);

        Message first = singleMessage();
        Message second = singleMessage();
        second.setClientMsgId("client-single-2");
        second.setServerMsgId("msg-single-2");
        listener.handle(List.of(first, second));

        ArgumentCaptor<List<HistoryCommitInput>> commitCaptor = ArgumentCaptor.forClass((Class) List.class);
        verify(historyRepository).commitBatch(commitCaptor.capture());
        assertEquals(2, commitCaptor.getValue().size());
        assertEquals(10L, first.getSeq());
        assertEquals(11L, second.getSeq());

        List<Message> deliveries = captureDeliveryBatch(deliveryDispatcher);
        assertEquals(2, deliveries.size());
        assertEquals("s:userA:userB", deliveries.get(0).getConversationId());
        assertEquals("s:userA:userB", deliveries.get(1).getConversationId());
        assertEquals(10L, deliveries.get(0).getSeq());
        assertEquals(11L, deliveries.get(1).getSeq());
    }

    @Test
    void shouldPublishCompactGroupFanoutJobForNormalGroup() throws Exception {
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        GroupMembershipFacade groupMembershipFacade = mock(GroupMembershipFacade.class);
        MessageHistoryRepository historyRepository = stubHistoryRepo(Map.of("g:crew", 2001L));
        when(groupMembershipFacade.loadGroupType("crew")).thenReturn(GroupTypeEnum.NORMAL_GROUP);

        IngressEventListener listener = listener(
                queueAdapter, groupMembershipFacade, historyRepository);

        Message msg = groupMessage();
        listener.handle(List.of(msg));

        verify(historyRepository).commitBatch(anyList());
        ArgumentCaptor<byte[]> fanout = forClass(byte[].class);
        verify(queueAdapter).send(eq(TopicNames.GROUP_FANOUT), eq("g:crew"), fanout.capture());
        GroupFanoutEvent event = new ObjectMapper().readValue(fanout.getValue(), GroupFanoutEvent.class);
        assertEquals("crew", event.getGroupId());
        assertEquals(2002L, event.getMessages().get(0).getSeq());
        assertEquals(1L, event.getMembershipVersion());
        verify(groupMembershipFacade, never()).loadGroupMembers("crew");
    }

    @Test
    void shouldCommitGroupHistoryButSkipDeliveryForSuperGroup() {
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        GroupMembershipFacade groupMembershipFacade = mock(GroupMembershipFacade.class);
        MessageHistoryRepository historyRepository = stubHistoryRepo(Map.of("g:crew", 2001L));
        when(groupMembershipFacade.loadGroupType("crew")).thenReturn(GroupTypeEnum.SUPER_GROUP);

        OnlineDeliveryDispatcher deliveryDispatcher = mock(OnlineDeliveryDispatcher.class);
        IngressEventListener listener = listener(
                queueAdapter, deliveryDispatcher, groupMembershipFacade, historyRepository);

        Message msg = groupMessage();
        listener.handle(List.of(msg));

        verify(historyRepository).commitBatch(anyList());
        assertEquals(2002L, msg.getSeq());
        verify(deliveryDispatcher, never()).deliverBatchAsync(anyList());
        verify(queueAdapter, never()).send(eq(TopicNames.GROUP_FANOUT), anyString(), any());
        verify(groupMembershipFacade, never()).loadGroupMembers("crew");
    }

    @Test
    void shouldFailClosedWhenGroupTypeUnknown() {
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        GroupMembershipFacade groupMembershipFacade = mock(GroupMembershipFacade.class);
        MessageHistoryRepository historyRepository = stubHistoryRepo(Map.of("g:crew", 2001L));
        when(groupMembershipFacade.loadGroupType("crew")).thenReturn(null);
        when(groupMembershipFacade.loadGroupMembers("crew")).thenReturn(List.of("u1", "u2"));

        IngressEventListener listener = listener(
                queueAdapter, groupMembershipFacade, historyRepository);

        assertThrows(IllegalStateException.class, () -> listener.handle(List.of(groupMessage())));
        verify(historyRepository, never()).commitBatch(anyList());
    }

    @Test
    void shouldSkipDeliveryWhenOnlinePushIsDisabled() {
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        GroupMembershipFacade groupMembershipFacade = mock(GroupMembershipFacade.class);
        MessageHistoryRepository historyRepository = stubHistoryRepo(Map.of("s:userA:userB", 1000L));

        OnlineDeliveryDispatcher deliveryDispatcher = mock(OnlineDeliveryDispatcher.class);
        IngressEventListener listener = listener(
                queueAdapter, deliveryDispatcher, groupMembershipFacade, historyRepository);

        Message message = singleMessage();
        message.getOptions().setNeedOnlinePush(false);

        listener.handle(List.of(message));

        verify(historyRepository).commitBatch(anyList());
        assertEquals(1001L, message.getSeq());
        verify(deliveryDispatcher, never()).deliverBatchAsync(anyList());
    }

    @Test
    void shouldCreateSingleConversationWhenFirstMessageArrives() {
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        GroupMembershipFacade groupMembershipFacade = mock(GroupMembershipFacade.class);
        MessageHistoryRepository historyRepository = stubHistoryRepo(Map.of());
        ConversationService conversationService = mock(ConversationService.class);

        IngressEventListener listener = listener(
                queueAdapter, groupMembershipFacade, historyRepository, conversationService);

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
        MessageHistoryRepository historyRepository = stubHistoryRepo(Map.of());
        ConversationService conversationService = mock(ConversationService.class);
        when(groupMembershipFacade.loadGroupType("crew")).thenReturn(GroupTypeEnum.NORMAL_GROUP);
        when(groupMembershipFacade.loadGroupMembers("crew")).thenReturn(List.of("u1", "u2", "u3"));

        IngressEventListener listener = listener(
                queueAdapter, groupMembershipFacade, historyRepository, conversationService);

        listener.handle(List.of(groupMessage()));

        ArgumentCaptor<byte[]> fanout = forClass(byte[].class);
        verify(queueAdapter).send(eq(TopicNames.GROUP_FANOUT), eq("g:crew"), fanout.capture());
        GroupFanoutEvent event = new ObjectMapper().readValue(fanout.getValue(), GroupFanoutEvent.class);
        Assertions.assertEquals("g:crew", event.getConversationId());
        verify(groupMembershipFacade, never()).loadGroupMembers("crew");
        verifyNoInteractions(conversationService);
    }

    @Test
    void shouldUseNotificationConversationForNotificationMessages() throws Exception {
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        GroupMembershipFacade groupMembershipFacade = mock(GroupMembershipFacade.class);
        MessageHistoryRepository historyRepository = stubHistoryRepo(Map.of());

        OnlineDeliveryDispatcher deliveryDispatcher = mock(OnlineDeliveryDispatcher.class);
        IngressEventListener listener = listener(
                queueAdapter, deliveryDispatcher, groupMembershipFacade, historyRepository);

        Message msg = notificationMessage();
        listener.handle(List.of(msg));

        verify(historyRepository).commitBatch(anyList());
        assertEquals("n:userB", msg.getConversationId());
        assertEquals(1L, msg.getSeq());
        List<Message> deliveries = captureDeliveryBatch(deliveryDispatcher);
        assertEquals("n:userB", deliveries.get(0).getConversationId());
    }

    @Test
    void shouldEncodeOriginalContentInDeliveryPayload() throws Exception {
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        GroupMembershipFacade groupMembershipFacade = mock(GroupMembershipFacade.class);
        MessageHistoryRepository historyRepository = stubHistoryRepo(Map.of("s:userA:userB", 76L));

        OnlineDeliveryDispatcher deliveryDispatcher = mock(OnlineDeliveryDispatcher.class);
        IngressEventListener listener = listener(
                queueAdapter, deliveryDispatcher, groupMembershipFacade, historyRepository);

        Message message = singleMessage();
        listener.handle(List.of(message));

        List<Message> deliveries = captureDeliveryBatch(deliveryDispatcher);
        Message actual = deliveries.get(0);

        assertArrayEquals("hello".getBytes(), actual.getContent());
        assertEquals(77L, actual.getSeq());
    }

    @Test
    void shouldPropagateIngressFailureToQueueContainer() {
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        GroupMembershipFacade groupMembershipFacade = mock(GroupMembershipFacade.class);
        MessageHistoryRepository historyRepository = mock(MessageHistoryRepository.class);
        when(historyRepository.commitBatch(anyList()))
                .thenThrow(new IllegalStateException("sequence unavailable"));

        IngressEventListener listener = listener(
                queueAdapter, groupMembershipFacade, historyRepository);

        assertThrows(IllegalStateException.class, () -> listener.onMessage(List.of(singleMessage())));
    }

    @Test
    void shouldNotQueryGroupMembersOnIngressThread() {
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        GroupMembershipFacade groupMembershipFacade = mock(GroupMembershipFacade.class);
        MessageHistoryRepository historyRepository = stubHistoryRepo(Map.of("g:crew", 2001L));
        when(groupMembershipFacade.loadGroupType("crew"))
                .thenReturn(GroupTypeEnum.NORMAL_GROUP);
        when(groupMembershipFacade.loadGroupMembers("crew"))
                .thenThrow(new IllegalStateException("membership unavailable"));

        IngressEventListener listener = listener(
                queueAdapter, groupMembershipFacade, historyRepository);

        listener.onMessage(List.of(groupMessage()));
        verify(queueAdapter).send(eq(TopicNames.GROUP_FANOUT), eq("g:crew"), any(byte[].class));
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static List<Message> captureDeliveryBatch(OnlineDeliveryDispatcher deliveryDispatcher) {
        ArgumentCaptor<List<Message>> captor = ArgumentCaptor.forClass((Class) List.class);
        verify(deliveryDispatcher).deliverBatchAsync(captor.capture());
        return captor.getValue();
    }

    private static IngressEventListener listener(
            QueueAdapter queueAdapter,
            GroupMembershipFacade groupMembershipFacade,
            MessageHistoryRepository historyRepository) {
        return listener(queueAdapter, mock(OnlineDeliveryDispatcher.class), groupMembershipFacade, historyRepository,
                mock(ConversationService.class));
    }

    private static IngressEventListener listener(
            QueueAdapter queueAdapter,
            OnlineDeliveryDispatcher deliveryDispatcher,
            GroupMembershipFacade groupMembershipFacade,
            MessageHistoryRepository historyRepository) {
        return listener(queueAdapter, deliveryDispatcher, groupMembershipFacade, historyRepository,
                mock(ConversationService.class));
    }

    private static IngressEventListener listener(
            QueueAdapter queueAdapter,
            GroupMembershipFacade groupMembershipFacade,
            MessageHistoryRepository historyRepository,
            ConversationService conversationService) {
        return listener(queueAdapter, mock(OnlineDeliveryDispatcher.class), groupMembershipFacade, historyRepository,
                conversationService);
    }

    private static IngressEventListener listener(
            QueueAdapter queueAdapter,
            OnlineDeliveryDispatcher deliveryDispatcher,
            GroupMembershipFacade groupMembershipFacade,
            MessageHistoryRepository historyRepository,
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
                new IngressPostCommitFanoutCoordinator(
                        new MessageProducer(queueAdapter, new ObjectMapper(), deliveryDispatcher, 786432),
                        new GroupFanoutPlanner(500, 10, 524288)),
                groupMembershipFacade,
                new DefaultMessagePolicyEngine(),
                historyRepository,
                conversationService);
    }

    private static MessageHistoryRepository stubHistoryRepo(Map<String, Long> initialMaxSeq) {
        MessageHistoryRepository repo = mock(MessageHistoryRepository.class);
        Map<String, AtomicLong> counters = new LinkedHashMap<>();
        initialMaxSeq.forEach((convId, seq) -> counters.put(convId, new AtomicLong(seq)));
        when(repo.commitBatch(anyList())).thenAnswer(invocation -> {
            List<HistoryCommitInput> inputs = invocation.getArgument(0);
            List<HistoryCommitResult> results = new ArrayList<>(inputs.size());
            for (HistoryCommitInput input : inputs) {
                long seq = counters.computeIfAbsent(input.conversationId(), ignored -> new AtomicLong(0L))
                        .incrementAndGet();
                Message msg = input.message();
                long sendTime = msg.getSendTime() == null ? 0L : msg.getSendTime();
                results.add(new HistoryCommitResult(
                        input.originalIndex(),
                        input.conversationId(),
                        msg.getSenderId(),
                        msg.getClientMsgId(),
                        msg.getServerMsgId(),
                        seq,
                        sendTime,
                        input.candidateMembershipVersion(),
                        input.payloadFingerprint(),
                        HistoryCommitStatus.NEWLY_COMMITTED,
                        null));
            }
            return results;
        });
        return repo;
    }

    private static Message singleMessage() {
        MessageOptions options = new MessageOptions();
        options.setNeedHistory(true);
        options.setNeedOnlinePush(true);
        options.setNeedOfflinePush(true);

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
}
