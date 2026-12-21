package com.cheeseocean.im.postmaster.listener;

import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.MessageOptions;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.GroupSendPermissionCode;
import com.cheeseocean.im.common.api.enums.GroupTypeEnum;
import com.cheeseocean.im.common.api.event.GroupFanoutEvent;
import com.cheeseocean.im.common.api.group.GroupMemberPage;
import com.cheeseocean.im.common.api.permission.ConversationPermissionService;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionDecision;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionResult;
import com.cheeseocean.im.common.api.permission.PermissionCheckResult;
import com.cheeseocean.im.common.api.protocol.ProtoMessageMapper;
import com.cheeseocean.im.common.api.protocol.QueueMessageMapper;
import com.cheeseocean.im.common.core.business.repository.ConversationControlEventRepository;
import com.cheeseocean.im.common.core.constants.TopicNames;
import com.cheeseocean.im.common.core.history.HistoryCommitInput;
import com.cheeseocean.im.common.core.history.HistoryCommitResult;
import com.cheeseocean.im.common.core.history.HistoryCommitStatus;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.history.model.MessageIdMapping;
import com.cheeseocean.im.common.core.history.model.MessageMutation;
import com.cheeseocean.im.common.core.history.model.MessageSlot;
import com.cheeseocean.im.common.core.queue.KeyedMessage;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.common.core.store.fanout.GroupFanoutJobStore;
import com.cheeseocean.im.common.core.store.idempotency.ingress.IngressMessageInboxStore;
import com.cheeseocean.im.postmaster.mutation.MessageMutationServiceImpl;
import com.cheeseocean.im.postmaster.sender.MessageProducer;
import com.cheeseocean.im.postmaster.service.DefaultMessagePolicyEngine;
import com.cheeseocean.im.postmaster.service.GroupFanoutPlanner;
import com.cheeseocean.im.postmaster.service.GroupMembershipFacade;
import com.cheeseocean.im.postmaster.service.UserMaxSeqPersistenceWriter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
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
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 覆盖历史原子提交失败不暴露水位/投递、崩溃重放快照恢复、已撤回/过期重放抑制投递与未读语义。
 *
 * @author xxxcrel
 */
class IngressDurabilityAndUnreadTest {

    @Test
    void historyCommitFailureShouldNotExposeUserStateOrDelivery() {
        QueueAdapter queue = mock(QueueAdapter.class);
        MessageHistoryRepository historyRepository = mock(MessageHistoryRepository.class);
        when(historyRepository.commitBatch(anyList()))
                .thenThrow(new IllegalStateException("history store down"));
        ConversationStateStore state = mock(ConversationStateStore.class);
        UserMaxSeqPersistenceWriter writer = mock(UserMaxSeqPersistenceWriter.class);
        IngressMessageInboxStore inbox = acquiredInbox();
        IngressEventListener listener = new IngressEventListener(
                new IngressPostCommitFanoutCoordinator(
                        new MessageProducer(queue, new ObjectMapper(), 786432),
                        new GroupFanoutPlanner(200, 10, 524288)),
                mock(GroupMembershipFacade.class),
                new DefaultMessagePolicyEngine(),
                state,
                writer,
                inbox,
                historyRepository,
                false);

        assertThrows(IllegalStateException.class,
                () -> listener.onMessage(List.of(privateMessage("srv-1", "A", "B", true))));

        verifyNoInteractions(state, writer);
        verify(queue, never()).sendBatch(eq(TopicNames.DELIVERY), anyList());
        verify(inbox).releaseBatch(anyList(), anyString());
    }

    @Test
    @SuppressWarnings("unchecked")
    void crashAfterCommitBeforeDeliveryShouldRecoverSnapshotAndFinishSideEffectsWithoutDoubleUnread()
            throws Exception {
        QueueAdapter queue = mock(QueueAdapter.class);
        ConversationStateStore state = mock(ConversationStateStore.class);
        UserMaxSeqPersistenceWriter writer = mock(UserMaxSeqPersistenceWriter.class);
        ConversationService conversationService = mock(ConversationService.class);
        MessageHistoryRepository historyRepository = mock(MessageHistoryRepository.class);
        IngressMessageInboxStore inbox = acquiredInbox();

        MessageSlot originalSlot = new MessageSlot();
        originalSlot.setSeq(42L);
        originalSlot.setServerMsgId("srv-42");
        originalSlot.setClientMsgId("c-srv-42");
        originalSlot.setSenderId("A");
        originalSlot.setReceiverId("B");
        originalSlot.setSessionType(ChatType.PRIVATE.getCode());
        originalSlot.setContentType(ContentType.TEXT.getCode());
        originalSlot.setContent("original-committed-body".getBytes(StandardCharsets.UTF_8));
        originalSlot.setSendTime(1_000_000L);
        MessageOptions originalOptions = new MessageOptions();
        originalOptions.setNeedHistory(true);
        originalOptions.setNeedOnlinePush(true);
        originalOptions.setNeedUnreadCount(true);
        originalOptions.setNeedOfflinePush(true);
        originalSlot.setOptions(originalOptions);

        when(historyRepository.commitBatch(anyList())).thenAnswer(inv -> {
            List<HistoryCommitInput> inputs = inv.getArgument(0);
            HistoryCommitInput input = inputs.get(0);
            return List.of(new HistoryCommitResult(
                    input.originalIndex(),
                    input.conversationId(),
                    "A",
                    "c-srv-42",
                    "srv-42",
                    42L,
                    1_000_000L,
                    0L,
                    input.payloadFingerprint(),
                    HistoryCommitStatus.REPLAYED_EXISTING,
                    originalSlot));
        });

        IngressEventListener listener = new IngressEventListener(
                new IngressPostCommitFanoutCoordinator(
                        new MessageProducer(queue, new ObjectMapper(), 786432),
                        new GroupFanoutPlanner(200, 10, 524288)),
                mock(GroupMembershipFacade.class),
                new DefaultMessagePolicyEngine(),
                state,
                writer,
                inbox,
                historyRepository,
                false);
        ReflectionTestUtils.setField(listener, "conversationService", conversationService);

        Message replay = privateMessage("srv-42", "A", "B", true);
        replay.setSendTime(System.currentTimeMillis());
        replay.getOptions().setNeedOfflinePush(false);
        listener.onMessage(List.of(replay));

        assertEquals(42L, replay.getSeq());
        assertEquals(1_000_000L, replay.getSendTime());
        assertTrue(replay.getOptions().getNeedOfflinePush());
        verify(conversationService).ensureSingleChatConversations(anyList());
        // 传入精确 seq 集合（42）供 Redis Lua 按当前 maxSeq 去重，不会重复累加未读。
        verify(state).advanceUserMaxSeq("A", "s:A:B", 42L, 42L, List.of());
        verify(state).advanceUserMaxSeq("B", "s:A:B", 42L, 42L, List.of(42L));

        ArgumentCaptor<List<KeyedMessage<byte[]>>> deliveryCaptor = ArgumentCaptor.forClass((Class) List.class);
        verify(queue, times(1)).sendBatch(eq(TopicNames.DELIVERY), deliveryCaptor.capture());
        Message delivered = QueueMessageMapper.parse(deliveryCaptor.getValue().get(0).payload());
        assertArrayEquals("original-committed-body".getBytes(StandardCharsets.UTF_8), delivered.getContent());
        assertEquals(42L, delivered.getSeq());
        verify(inbox).completeBatch(anyList(), anyString());
    }

    @Test
    void replayedRevokedAndExpiredShouldSkipDeliveryViewAndUnreadButCompleteInbox() {
        QueueAdapter queue = mock(QueueAdapter.class);
        ConversationStateStore state = mock(ConversationStateStore.class);
        UserMaxSeqPersistenceWriter writer = mock(UserMaxSeqPersistenceWriter.class);
        ConversationService conversationService = mock(ConversationService.class);
        MessageHistoryRepository historyRepository = mock(MessageHistoryRepository.class);
        IngressMessageInboxStore inbox = acquiredInbox();

        when(historyRepository.commitBatch(anyList())).thenAnswer(inv -> {
            List<HistoryCommitInput> inputs = inv.getArgument(0);
            List<HistoryCommitResult> results = new ArrayList<>(inputs.size());
            for (HistoryCommitInput input : inputs) {
                boolean revoked = input.originalIndex() == 0;
                results.add(new HistoryCommitResult(
                        input.originalIndex(),
                        input.conversationId(),
                        input.message().getSenderId(),
                        input.message().getClientMsgId(),
                        input.message().getServerMsgId(),
                        revoked ? 10L : 11L,
                        1_000_000L,
                        0L,
                        input.payloadFingerprint(),
                        revoked ? HistoryCommitStatus.REPLAYED_REVOKED : HistoryCommitStatus.REPLAYED_EXPIRED,
                        null));
            }
            return results;
        });

        IngressEventListener listener = new IngressEventListener(
                new IngressPostCommitFanoutCoordinator(
                        new MessageProducer(queue, new ObjectMapper(), 786432),
                        new GroupFanoutPlanner(200, 10, 524288)),
                mock(GroupMembershipFacade.class),
                new DefaultMessagePolicyEngine(),
                state,
                writer,
                inbox,
                historyRepository,
                false);
        ReflectionTestUtils.setField(listener, "conversationService", conversationService);

        Message revokedMsg = privateMessage("srv-revoked", "A", "B", true);
        Message expiredMsg = privateMessage("srv-expired", "A", "B", true);
        listener.onMessage(List.of(revokedMsg, expiredMsg));

        verifyNoInteractions(conversationService, state, writer);
        verify(queue, never()).sendBatch(eq(TopicNames.DELIVERY), anyList());
        verify(inbox).completeBatch(anyList(), anyString());
    }

    @Test
    void bidirectionalMixedBatchAndNoUnreadOptionShouldTrackExactPerParticipantUnreadSeqs() {
        QueueAdapter queue = mock(QueueAdapter.class);
        MessageHistoryRepository historyRepository = stubSequentialCommitRepo();
        ConversationStateStore state = mock(ConversationStateStore.class);
        UserMaxSeqPersistenceWriter writer = mock(UserMaxSeqPersistenceWriter.class);
        IngressEventListener listener = new IngressEventListener(
                new IngressPostCommitFanoutCoordinator(
                        new MessageProducer(queue, new ObjectMapper(), 786432),
                        new GroupFanoutPlanner(200, 10, 524288)),
                mock(GroupMembershipFacade.class),
                new DefaultMessagePolicyEngine(),
                state,
                writer,
                acquiredInbox(),
                historyRepository,
                false);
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
        when(membership.checkSendPermissions(eq("crew"), anyList())).thenAnswer(inv -> {
            List<String> members = inv.getArgument(1);
            GroupMessageSendPermissionResult res = new GroupMessageSendPermissionResult();
            res.setGroupId("crew");
            res.setGroupType(GroupTypeEnum.NORMAL_GROUP);
            res.setMembershipVersion(1L);
            res.setDecisions(members.stream()
                    .map(m -> GroupMessageSendPermissionDecision.of(m, GroupSendPermissionCode.ALLOWED, 0L))
                    .toList());
            return res;
        });

        GroupFanoutEventListener worker = new GroupFanoutEventListener(
                new ObjectMapper(), membership, new GroupFanoutPlanner(200, 10, 524288),
                new MessageProducer(queue, new ObjectMapper(), 786432), state, writer, mock(GroupFanoutJobStore.class), 200, 60);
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
                new ConversationStateStore.UserMaxSeqAdvance("A", "g:crew", 12L, 10L, List.of(11L)),
                new ConversationStateStore.UserMaxSeqAdvance("B", "g:crew", 12L, 10L, List.of(10L)),
                new ConversationStateStore.UserMaxSeqAdvance("C", "g:crew", 12L, 10L, List.of(10L, 11L)),
                new ConversationStateStore.UserMaxSeqAdvance("D", "g:crew", 12L, 10L, List.of(10L, 11L))));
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

    private static MessageHistoryRepository stubSequentialCommitRepo() {
        MessageHistoryRepository repo = mock(MessageHistoryRepository.class);
        Map<String, AtomicLong> seqByConv = new LinkedHashMap<>();
        when(repo.commitBatch(anyList())).thenAnswer(inv -> {
            List<HistoryCommitInput> inputs = inv.getArgument(0);
            List<HistoryCommitResult> results = new ArrayList<>(inputs.size());
            for (HistoryCommitInput input : inputs) {
                long seq = seqByConv.computeIfAbsent(input.conversationId(), ignored -> new AtomicLong(0L))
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

    private static IngressMessageInboxStore acquiredInbox() {
        IngressMessageInboxStore store = mock(IngressMessageInboxStore.class);
        when(store.claimBatch(anyList(), anyString(), anyLong())).thenAnswer(inv -> {
            List<IngressMessageInboxStore.ClaimRequest> requests = inv.getArgument(0);
            long leaseUntil = inv.<Long>getArgument(2) + 30_000L;
            return requests.stream()
                    .map(req -> new IngressMessageInboxStore.Claim(
                            req.key(), IngressMessageInboxStore.ClaimStatus.ACQUIRED, leaseUntil))
                    .toList();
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
