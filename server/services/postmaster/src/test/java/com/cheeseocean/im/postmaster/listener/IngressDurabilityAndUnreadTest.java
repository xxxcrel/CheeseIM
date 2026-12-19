package com.cheeseocean.im.postmaster.listener;

import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.MessageOptions;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.event.GroupFanoutEvent;
import com.cheeseocean.im.common.api.event.HistoryEvent;
import com.cheeseocean.im.common.api.group.GroupMemberPage;
import com.cheeseocean.im.common.api.permission.ConversationPermissionService;
import com.cheeseocean.im.common.api.permission.PermissionCheckResult;
import com.cheeseocean.im.common.api.protocol.ProtoHistoryEventMapper;
import com.cheeseocean.im.common.api.protocol.ProtoMessageMapper;
import com.cheeseocean.im.common.core.business.repository.ConversationControlEventRepository;
import com.cheeseocean.im.common.core.constants.TopicNames;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.history.model.MessageIdMapping;
import com.cheeseocean.im.common.core.history.model.MessageMutation;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.common.core.store.fanout.GroupFanoutJobStore;
import com.cheeseocean.im.common.core.store.idempotency.ingress.IngressMessageInboxStore;
import com.cheeseocean.im.common.core.store.sequence.SequenceRange;
import com.cheeseocean.im.postmaster.history.BlockHistoryPersistenceService;
import com.cheeseocean.im.postmaster.mutation.MessageMutationServiceImpl;
import com.cheeseocean.im.postmaster.sender.HistoryEventProducer;
import com.cheeseocean.im.postmaster.sender.MessageProducer;
import com.cheeseocean.im.postmaster.service.ConversationSeqService;
import com.cheeseocean.im.postmaster.service.DefaultMessagePolicyEngine;
import com.cheeseocean.im.postmaster.service.GroupFanoutPlanner;
import com.cheeseocean.im.postmaster.service.GroupMembershipFacade;
import com.cheeseocean.im.postmaster.service.UserMaxSeqPersistenceWriter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 覆盖 R11 持久化先于状态暴露/过期重放 seq 恢复，以及 R08 双向批/群多发送者/撤回失效未读语义。
 *
 * @author xxxcrel
 */
class IngressDurabilityAndUnreadTest {

    @Test
    void historyPublishFailureShouldNotExposeUserStateOrDelivery() {
        QueueAdapter queue = mock(QueueAdapter.class);
        doThrow(new IllegalStateException("history broker down"))
                .when(queue).send(eq(TopicNames.HISTORY), eq("s:A:B"), any(byte[].class));
        ConversationSeqService seqs = mock(ConversationSeqService.class);
        when(seqs.allocateBatch("s:A:B", 1))
                .thenReturn(new ConversationSeqService.SeqBatch(new SequenceRange(1L, 1L)));
        ConversationStateStore state = mock(ConversationStateStore.class);
        UserMaxSeqPersistenceWriter writer = mock(UserMaxSeqPersistenceWriter.class);
        IngressEventListener listener = new IngressEventListener(
                new MessageProducer(queue), new HistoryEventProducer(queue),
                mock(GroupMembershipFacade.class), seqs, new DefaultMessagePolicyEngine(),
                new GroupFanoutPlanner(200, 10, 524288), state, writer, acquiredInbox(),
                mock(MessageHistoryRepository.class));

        assertThrows(IllegalStateException.class,
                () -> listener.onMessage(List.of(privateMessage("srv-1", "A", "B", true))));

        verifyNoInteractions(state, writer);
        verify(queue, never()).sendBatch(eq(TopicNames.DELIVERY), anyList());
    }

    @Test
    void expiredIngressInboxReplayShouldRecoverPersistedSeqFromMongoWithoutAllocatingNewSeq() {
        QueueAdapter queue = mock(QueueAdapter.class);
        ConversationSeqService seqs = mock(ConversationSeqService.class);
        ConversationStateStore state = mock(ConversationStateStore.class);
        UserMaxSeqPersistenceWriter writer = mock(UserMaxSeqPersistenceWriter.class);
        MessageHistoryRepository historyRepository = mock(MessageHistoryRepository.class);
        MessageIdMapping existing = new MessageIdMapping();
        existing.setServerMsgId("srv-42");
        existing.setConversationId("s:A:B");
        existing.setSeq(42L);
        when(historyRepository.findMappingsByServerMessageIds(List.of("srv-42")))
                .thenReturn(Map.of("srv-42", existing));

        IngressEventListener listener = new IngressEventListener(
                new MessageProducer(queue), new HistoryEventProducer(queue),
                mock(GroupMembershipFacade.class), seqs, new DefaultMessagePolicyEngine(),
                new GroupFanoutPlanner(200, 10, 524288), state, writer, acquiredInbox(),
                historyRepository);
        ReflectionTestUtils.setField(listener, "conversationService", mock(ConversationService.class));

        Message replay = privateMessage("srv-42", "A", "B", true);
        listener.onMessage(List.of(replay));

        assertEquals(42L, replay.getSeq());
        verifyNoInteractions(seqs);
        verify(state).advanceUserMaxSeq("A", "s:A:B", 42L, 42L, List.of());
        verify(state).advanceUserMaxSeq("B", "s:A:B", 42L, 42L, List.of(42L));
    }

    @Test
    void bidirectionalMixedBatchAndNoUnreadOptionShouldTrackExactPerParticipantUnreadSeqs() {
        QueueAdapter queue = mock(QueueAdapter.class);
        ConversationSeqService seqs = mock(ConversationSeqService.class);
        when(seqs.allocateBatch("s:A:B", 3))
                .thenReturn(new ConversationSeqService.SeqBatch(new SequenceRange(1L, 3L)));
        ConversationStateStore state = mock(ConversationStateStore.class);
        UserMaxSeqPersistenceWriter writer = mock(UserMaxSeqPersistenceWriter.class);
        IngressEventListener listener = new IngressEventListener(
                new MessageProducer(queue), new HistoryEventProducer(queue),
                mock(GroupMembershipFacade.class), seqs, new DefaultMessagePolicyEngine(),
                new GroupFanoutPlanner(200, 10, 524288), state, writer, acquiredInbox(),
                mock(MessageHistoryRepository.class));
        ReflectionTestUtils.setField(listener, "conversationService", mock(ConversationService.class));

        Message aToB = privateMessage("m1", "A", "B", true);
        Message bToA = privateMessage("m2", "B", "A", true);
        Message aToBSilent = privateMessage("m3", "A", "B", false);

        listener.onMessage(List.of(aToB, bToA, aToBSilent));

        verify(state).advanceUserMaxSeq("A", "s:A:B", 3L, 1L, List.of(2L));
        verify(state).advanceUserMaxSeq("B", "s:A:B", 3L, 1L, List.of(1L));
    }

    @Test
    void groupMultiSenderBatchShouldExcludeOwnMessagesAndNoUnreadFlagPerMember() {
        QueueAdapter queue = mock(QueueAdapter.class);
        GroupMembershipFacade membership = mock(GroupMembershipFacade.class);
        ConversationStateStore state = mock(ConversationStateStore.class);
        UserMaxSeqPersistenceWriter writer = mock(UserMaxSeqPersistenceWriter.class);
        GroupMemberPage page = new GroupMemberPage();
        page.setUserIds(List.of("A", "B", "C", "D"));
        when(membership.loadGroupMembersPage(eq("crew"), eq(1L), anyLong(), anyString(), anyString(), anyInt()))
                .thenReturn(page);

        GroupFanoutEventListener worker = new GroupFanoutEventListener(
                new ObjectMapper(), membership, new GroupFanoutPlanner(200, 10, 524288),
                new MessageProducer(queue), state, writer, mock(GroupFanoutJobStore.class), 200, 60);
        GroupFanoutEvent event = new GroupFanoutEvent();
        event.setJobId("job-1");
        event.setGroupId("crew");
        event.setConversationId("g:crew");
        event.setMembershipVersion(1L);
        event.setMessages(List.of(
                groupMessage("m10", "A", 10L, true),
                groupMessage("m11", "B", 11L, true),
                groupMessage("m12", "C", 12L, false)));

        worker.handle(event);

        verify(state).advanceUserMaxSeqBatch(List.of(
                new ConversationStateStore.UserMaxSeqAdvance("A", "g:crew", 12L, 1, 10L, List.of(11L)),
                new ConversationStateStore.UserMaxSeqAdvance("B", "g:crew", 12L, 1, 10L, List.of(10L)),
                new ConversationStateStore.UserMaxSeqAdvance("C", "g:crew", 12L, 2, 10L, List.of(10L, 11L)),
                new ConversationStateStore.UserMaxSeqAdvance("D", "g:crew", 12L, 2, 10L, List.of(10L, 11L))));
    }

    @Test
    void historyEventListenerShouldDistinguishParseErrorFromPersistenceFailure() {
        MessageHistoryRepository repository = mock(MessageHistoryRepository.class);
        HistoryEventListener listener = new HistoryEventListener(
                new BlockHistoryPersistenceService(repository));

        assertThrows(IllegalArgumentException.class, () -> listener.onMessage(new byte[]{1, 2, 3}));

        HistoryEvent valid = new HistoryEvent();
        valid.setConversationId("s:A:B");
        valid.setBeginSeq(1L);
        valid.setEndSeq(1L);
        Message msg = privateMessage("m1", "A", "B", true);
        msg.setSeq(1L);
        valid.setMessages(List.of(msg));
        doThrow(new IllegalStateException("mongo write timeout")).when(repository).persist(any(HistoryEvent.class));

        assertThrows(IllegalStateException.class,
                () -> listener.onMessage(ProtoHistoryEventMapper.toProto(valid).toByteArray()));
    }

    @Test
    void historyEventListenerOnBatchShouldPersistAllDecodedEventsInSingleBatchCall() {
        MessageHistoryRepository repository = mock(MessageHistoryRepository.class);
        HistoryEventListener listener = new HistoryEventListener(
                new BlockHistoryPersistenceService(repository));

        HistoryEvent first = new HistoryEvent();
        first.setConversationId("s:A:B");
        first.setBeginSeq(1L);
        first.setEndSeq(1L);
        Message m1 = privateMessage("m1", "A", "B", true);
        m1.setSeq(1L);
        first.setMessages(List.of(m1));

        HistoryEvent second = new HistoryEvent();
        second.setConversationId("s:C:D");
        second.setBeginSeq(1L);
        second.setEndSeq(1L);
        Message m2 = privateMessage("m2", "C", "D", true);
        m2.setSeq(1L);
        second.setMessages(List.of(m2));

        listener.onBatch(List.of(
                ProtoHistoryEventMapper.toProto(first).toByteArray(),
                ProtoHistoryEventMapper.toProto(second).toByteArray()));

        verify(repository).persistBatch(ArgumentMatchers.argThat(events -> events != null && events.size() == 2));
    }

    @Test
    void revokeShouldInvalidateRecipientHotUnreadCache() {
        MessageHistoryRepository historyRepository = mock(MessageHistoryRepository.class);
        GroupMembershipFacade membership = mock(GroupMembershipFacade.class);
        ConversationControlEventRepository outbox = mock(ConversationControlEventRepository.class);
        ConversationStateStore stateStore = mock(ConversationStateStore.class);
        MessageIdMapping mapping = new MessageIdMapping();
        mapping.setServerMsgId("srv-1");
        mapping.setConversationId("s:A:B");
        mapping.setSenderId("A");
        mapping.setSeq(5L);
        mapping.setSendTime(System.currentTimeMillis());
        when(historyRepository.findMappingByServerMessageId("srv-1")).thenReturn(mapping);
        when(historyRepository.upsertMutation(any(MessageMutation.class))).thenAnswer(inv -> {
            MessageMutation m = inv.getArgument(0);
            m.setMutationVersion(1L);
            return m;
        });
        when(outbox.appendPartitioned(any())).thenReturn(List.of());

        MessageMutationServiceImpl service = new MessageMutationServiceImpl(
                historyRepository, 120L, membership, outbox, new ObjectMapper(), stateStore);
        ConversationPermissionService permissionService =
                mock(ConversationPermissionService.class);
        when(permissionService.check(any()))
                .thenReturn(PermissionCheckResult.allow());
        ReflectionTestUtils.setField(service, "conversationPermissionService", permissionService);
        var result = service.revoke("A", "s:A:B", "srv-1", "typo");

        assertTrue(result.isSuccess());
        verify(stateStore).invalidateUnread("B", "s:A:B");
        verify(stateStore, never()).invalidateUnread("A", "s:A:B");
    }

    private static IngressMessageInboxStore acquiredInbox() {
        IngressMessageInboxStore store = mock(IngressMessageInboxStore.class);
        when(store.claimBatch(anyList(), anyString(), anyLong())).thenAnswer(inv -> {
            List<IngressMessageInboxStore.ClaimRequest> requests = inv.getArgument(0);
            long leaseUntil = inv.<Long>getArgument(2) + 30_000L;
            return requests.stream()
                    .map(req -> new IngressMessageInboxStore.Claim(
                            req.key(), IngressMessageInboxStore.ClaimStatus.ACQUIRED, 0L, leaseUntil))
                    .toList();
        });
        when(store.bindSequences(anyList(), anyString())).thenAnswer(inv -> {
            List<IngressMessageInboxStore.SequenceBinding> bindings = inv.getArgument(0);
            Map<String, Long> result = new LinkedHashMap<>();
            bindings.forEach(b -> result.put(b.key(), b.proposedSeq()));
            return result;
        });
        return store;
    }

    private static Message privateMessage(String id, String sender, String receiver, boolean needUnread) {
        Message message = new Message();
        message.setServerMsgId(id);
        message.setClientMsgId("c-" + id);
        message.setSenderId(sender);
        message.setReceiverId(receiver);
        message.setChatType(ChatType.PRIVATE);
        message.setContentType(ContentType.TEXT);
        message.setContent(id.getBytes());
        MessageOptions options = new MessageOptions();
        options.setNeedHistory(true);
        options.setNeedOnlinePush(true);
        options.setNeedUnreadCount(needUnread);
        message.setOptions(options);
        return ProtoMessageMapper.fromProto(ProtoMessageMapper.toProto(message));
    }

    private static Message groupMessage(String id, String sender, long seq, boolean needUnread) {
        Message message = new Message();
        message.setServerMsgId(id);
        message.setClientMsgId("c-" + id);
        message.setSenderId(sender);
        message.setGroupId("crew");
        message.setSeq(seq);
        message.setChatType(ChatType.GROUP);
        message.setContentType(ContentType.TEXT);
        message.setContent(id.getBytes());
        MessageOptions options = new MessageOptions();
        options.setNeedHistory(true);
        options.setNeedOnlinePush(true);
        options.setNeedUnreadCount(needUnread);
        message.setOptions(options);
        return message;
    }
}
