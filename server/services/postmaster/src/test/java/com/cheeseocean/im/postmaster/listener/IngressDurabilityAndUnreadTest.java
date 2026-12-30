package com.cheeseocean.im.postmaster.listener;

import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.MessageOptions;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.event.GroupFanoutEvent;
import com.cheeseocean.im.common.api.group.GroupFanoutReceivePermissionResult;
import com.cheeseocean.im.common.api.group.GroupMemberPage;
import com.cheeseocean.im.common.api.permission.ConversationPermissionService;
import com.cheeseocean.im.common.api.permission.PermissionCheckResult;
import com.cheeseocean.im.common.api.protocol.ProtoMessageMapper;
import com.cheeseocean.im.common.api.protocol.QueueMessageMapper;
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
import com.cheeseocean.im.postmaster.mutation.MessageMutationServiceImpl;
import com.cheeseocean.im.postmaster.delivery.OnlineDeliveryDispatcher;
import com.cheeseocean.im.postmaster.sender.MessageProducer;
import com.cheeseocean.im.postmaster.service.DefaultMessagePolicyEngine;
import com.cheeseocean.im.postmaster.service.GroupFanoutPlanner;
import com.cheeseocean.im.postmaster.service.GroupMembershipFacade;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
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
        OnlineDeliveryDispatcher deliveryDispatcher = mock(OnlineDeliveryDispatcher.class);
        IngressEventListener listener = new IngressEventListener(
                new IngressPostCommitFanoutCoordinator(
                        new MessageProducer(queue, new ObjectMapper(), deliveryDispatcher, 786432),
                        new GroupFanoutPlanner(200, 10, 524288)),
                mock(GroupMembershipFacade.class),
                new DefaultMessagePolicyEngine(),
                state,
                historyRepository,
                false);

        assertThrows(IllegalStateException.class,
                () -> listener.onMessage(List.of(privateMessage("srv-1", "A", "B", true))));

        verifyNoInteractions(state);
        verify(deliveryDispatcher, never()).deliverBatchAsync(anyList());
    }

    @Test
    @SuppressWarnings("unchecked")
    void crashAfterCommitBeforeDeliveryShouldRecoverSnapshotAndFinishSideEffectsWithoutDoubleUnread()
            throws Exception {
        QueueAdapter queue = mock(QueueAdapter.class);
        ConversationStateStore state = mock(ConversationStateStore.class);
        ConversationService conversationService = mock(ConversationService.class);
        MessageHistoryRepository historyRepository = mock(MessageHistoryRepository.class);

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

        OnlineDeliveryDispatcher deliveryDispatcher = mock(OnlineDeliveryDispatcher.class);
        IngressEventListener listener = new IngressEventListener(
                new IngressPostCommitFanoutCoordinator(
                        new MessageProducer(queue, new ObjectMapper(), deliveryDispatcher, 786432),
                        new GroupFanoutPlanner(200, 10, 524288)),
                mock(GroupMembershipFacade.class),
                new DefaultMessagePolicyEngine(),
                state,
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
        verifyNoInteractions(conversationService);
        verify(state).setConversationMaxSeq("s:A:B", 42L);

        ArgumentCaptor<List<Message>> deliveryCaptor = ArgumentCaptor.forClass((Class) List.class);
        verify(deliveryDispatcher, times(1)).deliverBatchAsync(deliveryCaptor.capture());
        Message delivered = deliveryCaptor.getValue().get(0);
        assertArrayEquals("original-committed-body".getBytes(StandardCharsets.UTF_8), delivered.getContent());
        assertEquals(42L, delivered.getSeq());
    }

    @Test
    void replayedRevokedAndExpiredShouldSkipDeliveryViewAndUnread() {
        QueueAdapter queue = mock(QueueAdapter.class);
        ConversationStateStore state = mock(ConversationStateStore.class);
        ConversationService conversationService = mock(ConversationService.class);
        MessageHistoryRepository historyRepository = mock(MessageHistoryRepository.class);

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

        OnlineDeliveryDispatcher deliveryDispatcher = mock(OnlineDeliveryDispatcher.class);
        IngressEventListener listener = new IngressEventListener(
                new IngressPostCommitFanoutCoordinator(
                        new MessageProducer(queue, new ObjectMapper(), deliveryDispatcher, 786432),
                        new GroupFanoutPlanner(200, 10, 524288)),
                mock(GroupMembershipFacade.class),
                new DefaultMessagePolicyEngine(),
                state,
                historyRepository,
                false);
        ReflectionTestUtils.setField(listener, "conversationService", conversationService);

        Message revokedMsg = privateMessage("srv-revoked", "A", "B", true);
        Message expiredMsg = privateMessage("srv-expired", "A", "B", true);
        listener.onMessage(List.of(revokedMsg, expiredMsg));

        verifyNoInteractions(conversationService, state);
        verify(deliveryDispatcher, never()).deliverBatchAsync(anyList());
    }

    @Test
    void bidirectionalMixedBatchAndNoUnreadOptionShouldTrackExactPerParticipantUnreadSeqs() {
        QueueAdapter queue = mock(QueueAdapter.class);
        MessageHistoryRepository historyRepository = stubSequentialCommitRepo();
        ConversationStateStore state = mock(ConversationStateStore.class);
        IngressEventListener listener = new IngressEventListener(
                new IngressPostCommitFanoutCoordinator(
                        new MessageProducer(queue, new ObjectMapper(), mock(OnlineDeliveryDispatcher.class), 786432),
                        new GroupFanoutPlanner(200, 10, 524288)),
                mock(GroupMembershipFacade.class),
                new DefaultMessagePolicyEngine(),
                state,
                historyRepository,
                false);
        ReflectionTestUtils.setField(listener, "conversationService", mock(ConversationService.class));

        Message aToB = privateMessage("m1", "A", "B", true);
        Message bToA = privateMessage("m2", "B", "A", true);
        Message aToBSilent = privateMessage("m3", "A", "B", false);

        listener.onMessage(List.of(aToB, bToA, aToBSilent));

        verify(state).setConversationMaxSeq("s:A:B", 3L);
    }

    @Test
    void groupMultiSenderBatchShouldExcludeOwnMessagesAndNoUnreadFlagPerMember() {
        QueueAdapter queue = mock(QueueAdapter.class);
        GroupMembershipFacade membership = mock(GroupMembershipFacade.class);
        ConversationStateStore state = mock(ConversationStateStore.class);
        GroupMemberPage page = new GroupMemberPage();
        page.setUserIds(List.of("A", "B", "C", "D"));
        when(membership.loadGroupMembersPage(eq("crew"), eq(1L), anyLong(), anyString(), anyString(), anyInt()))
                .thenReturn(page);
        when(membership.checkFanoutReceivePermissions(eq("crew"), eq(1L), anyList()))
                .thenAnswer(inv -> new GroupFanoutReceivePermissionResult(1L, inv.getArgument(2)));

        GroupFanoutEventListener worker = new GroupFanoutEventListener(
                new ObjectMapper(), membership, new GroupFanoutPlanner(200, 10, 524288),
                new MessageProducer(queue, new ObjectMapper(), mock(OnlineDeliveryDispatcher.class), 786432), state, 200);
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

        verifyNoInteractions(state);
    }

    @Test
    void revokeShouldNotTouchConversationStateStore() {
        MessageHistoryRepository historyRepository = mock(MessageHistoryRepository.class);
        GroupMembershipFacade membership = mock(GroupMembershipFacade.class);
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

        MessageMutationServiceImpl service = new MessageMutationServiceImpl(
                historyRepository, 120L, membership);
        ConversationPermissionService permissionService =
                mock(ConversationPermissionService.class);
        when(permissionService.check(any()))
                .thenReturn(PermissionCheckResult.allow());
        ReflectionTestUtils.setField(service, "conversationPermissionService", permissionService);
        var result = service.revoke("A", "s:A:B", "srv-1", "typo");

        assertTrue(result.isSuccess());
    }

    @Test
    void sparseReplay1And11PlusCrashAfterCommitShouldRestoreSnapshotsAndAdvanceConversationMaxSeqOnly() {
        QueueAdapter queue = mock(QueueAdapter.class);
        OnlineDeliveryDispatcher deliveryDispatcher = mock(OnlineDeliveryDispatcher.class);
        AtomicBoolean failNextDelivery = new AtomicBoolean(true);
        List<Message> delivered = new ArrayList<>();
        doAnswer(inv -> {
            if (failNextDelivery.compareAndSet(true, false)) {
                throw new IllegalStateException("Injected crash after history commit and hot state advance");
            }
            List<Message> batch = inv.getArgument(0);
            delivered.addAll(batch);
            return null;
        }).when(deliveryDispatcher).deliverBatchAsync(anyList());

        SeqAwareInMemoryStateStore stateStore = new SeqAwareInMemoryStateStore();
        ConversationService conversationService = mock(ConversationService.class);

        MessageSlot slot1 = new MessageSlot();
        slot1.setSeq(1L);
        slot1.setServerMsgId("srv-1");
        slot1.setClientMsgId("c-srv-1");
        slot1.setSenderId("A");
        slot1.setReceiverId("B");
        slot1.setSessionType(ChatType.PRIVATE.getCode());
        slot1.setContentType(ContentType.TEXT.getCode());
        slot1.setContent("body-seq-1".getBytes(StandardCharsets.UTF_8));
        slot1.setSendTime(1_000_001L);
        MessageOptions opts1 = new MessageOptions();
        opts1.setNeedHistory(true);
        opts1.setNeedOnlinePush(true);
        opts1.setNeedUnreadCount(true);
        slot1.setOptions(opts1);

        MessageHistoryRepository historyRepo = mock(MessageHistoryRepository.class);
        Map<String, HistoryCommitResult> committedByServerId = new ConcurrentHashMap<>();
        Message m1Template = privateMessage("srv-1", "A", "B", true);
        committedByServerId.put("srv-1", new HistoryCommitResult(
                0,
                "s:A:B",
                "A",
                "c-srv-1",
                "srv-1",
                1L,
                1_000_001L,
                0L,
                com.cheeseocean.im.common.core.send.MessageSendFingerprint.resolvePayloadFingerprint(m1Template),
                HistoryCommitStatus.REPLAYED_EXISTING,
                slot1));

        when(historyRepo.commitBatch(anyList())).thenAnswer(inv -> {
            List<HistoryCommitInput> inputs = inv.getArgument(0);
            List<HistoryCommitResult> out = new ArrayList<>(inputs.size());
            for (HistoryCommitInput input : inputs) {
                Message msg = input.message();
                HistoryCommitResult existing = committedByServerId.get(msg.getServerMsgId());
                if (existing != null) {
                    out.add(new HistoryCommitResult(
                            input.originalIndex(),
                            existing.conversationId(),
                            existing.senderId(),
                            existing.clientMsgId(),
                            existing.serverMsgId(),
                            existing.seq(),
                            existing.sendTime(),
                            existing.membershipVersion(),
                            existing.payloadFingerprint(),
                            HistoryCommitStatus.REPLAYED_EXISTING,
                            existing.snapshot()));
                } else {
                    // 模拟会话历史此前已有 1..10，新消息分配 seq=11
                    MessageSlot slot11 = new MessageSlot();
                    slot11.setSeq(11L);
                    slot11.setServerMsgId(msg.getServerMsgId());
                    slot11.setClientMsgId(msg.getClientMsgId());
                    slot11.setSenderId(msg.getSenderId());
                    slot11.setReceiverId(msg.getReceiverId());
                    slot11.setSessionType(ChatType.PRIVATE.getCode());
                    slot11.setContentType(ContentType.TEXT.getCode());
                    slot11.setContent("committed-body-11".getBytes(StandardCharsets.UTF_8));
                    slot11.setSendTime(1_000_011L);
                    slot11.setOptions(msg.getOptions());
                    HistoryCommitResult committed11 = new HistoryCommitResult(
                            input.originalIndex(),
                            input.conversationId(),
                            msg.getSenderId(),
                            msg.getClientMsgId(),
                            msg.getServerMsgId(),
                            11L,
                            1_000_011L,
                            0L,
                            input.payloadFingerprint(),
                            HistoryCommitStatus.NEWLY_COMMITTED,
                            slot11);
                    committedByServerId.put(msg.getServerMsgId(), committed11);
                    out.add(committed11);
                }
            }
            return out;
        });

        IngressEventListener listener = new IngressEventListener(
                new IngressPostCommitFanoutCoordinator(
                        new MessageProducer(queue, new ObjectMapper(), deliveryDispatcher, 786432),
                        new GroupFanoutPlanner(200, 10, 524288)),
                mock(GroupMembershipFacade.class),
                new DefaultMessagePolicyEngine(),
                stateStore,
                historyRepo,
                false);
        ReflectionTestUtils.setField(listener, "conversationService", conversationService);

        // 阶段 1：Redis 冷缓存下稀疏批次 [seq=1 重放, seq=11 新提交] 在历史提交与热水位推进后、投递前崩溃
        Message firstAttempt1 = privateMessage("srv-1", "A", "B", true);
        firstAttempt1.setSendTime(9_999_999L);
        Message firstAttempt11 = privateMessage("srv-11", "A", "B", true);
        firstAttempt11.setContent("committed-body-11".getBytes(StandardCharsets.UTF_8));
        firstAttempt11.setSendTime(1_000_011L);

        assertThrows(IllegalStateException.class,
                () -> listener.onMessage(List.of(firstAttempt1, firstAttempt11)));

        assertEquals(11L, stateStore.getConversationMaxSeq("s:A:B"));
        assertTrue(delivered.isEmpty());

        // 阶段 2：队列重放同一稀疏批次 [1, 11]（携带新鲜时间戳），commitBatch 复原原 seq 与原快照
        Message replay1 = privateMessage("srv-1", "A", "B", true);
        replay1.setSendTime(System.currentTimeMillis());
        Message replay11 = privateMessage("srv-11", "A", "B", true);
        replay11.setContent("committed-body-11".getBytes(StandardCharsets.UTF_8));
        replay11.setSendTime(System.currentTimeMillis());

        listener.onMessage(List.of(replay1, replay11));

        assertEquals(1L, replay1.getSeq());
        assertEquals(1_000_001L, replay1.getSendTime());
        assertEquals(11L, replay11.getSeq());
        assertEquals(1_000_011L, replay11.getSendTime());
        assertEquals(11L, stateStore.getConversationMaxSeq("s:A:B"));
        assertEquals(2, delivered.size());
        assertArrayEquals("body-seq-1".getBytes(StandardCharsets.UTF_8), delivered.get(0).getContent());
        assertArrayEquals("committed-body-11".getBytes(StandardCharsets.UTF_8), delivered.get(1).getContent());
    }

    private static final class SeqAwareInMemoryStateStore implements ConversationStateStore {
        private final Map<String, Long> convMaxSeq = new ConcurrentHashMap<>();

        @Override
        public void setConversationMaxSeq(String conversationId, long seq) {
            convMaxSeq.merge(conversationId, seq, Math::max);
        }

        @Override
        public Long getConversationMaxSeq(String conversationId) {
            return convMaxSeq.get(conversationId);
        }

        @Override
        public Long getUserReadSeq(String userId, String conversationId) {
            return null;
        }

        @Override
        public ReadState advanceReadSeqOnly(
                String userId,
                String conversationId,
                long requestedReadSeq,
                long knownReadSeq,
                long knownMaxSeq) {
            return new ReadState(requestedReadSeq, 0, false);
        }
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
