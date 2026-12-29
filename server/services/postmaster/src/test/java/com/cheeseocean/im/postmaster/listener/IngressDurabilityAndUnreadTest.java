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
        UserMaxSeqPersistenceWriter writer = mock(UserMaxSeqPersistenceWriter.class);
        IngressEventListener listener = new IngressEventListener(
                new IngressPostCommitFanoutCoordinator(
                        new MessageProducer(queue, new ObjectMapper(), 786432),
                        new GroupFanoutPlanner(200, 10, 524288)),
                mock(GroupMembershipFacade.class),
                new DefaultMessagePolicyEngine(),
                state,
                writer,
                historyRepository,
                false);

        assertThrows(IllegalStateException.class,
                () -> listener.onMessage(List.of(privateMessage("srv-1", "A", "B", true))));

        verifyNoInteractions(state, writer);
        verify(queue, never()).sendBatch(eq(TopicNames.DELIVERY), anyList());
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
    }

    @Test
    void replayedRevokedAndExpiredShouldSkipDeliveryViewAndUnread() {
        QueueAdapter queue = mock(QueueAdapter.class);
        ConversationStateStore state = mock(ConversationStateStore.class);
        UserMaxSeqPersistenceWriter writer = mock(UserMaxSeqPersistenceWriter.class);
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

        IngressEventListener listener = new IngressEventListener(
                new IngressPostCommitFanoutCoordinator(
                        new MessageProducer(queue, new ObjectMapper(), 786432),
                        new GroupFanoutPlanner(200, 10, 524288)),
                mock(GroupMembershipFacade.class),
                new DefaultMessagePolicyEngine(),
                state,
                writer,
                historyRepository,
                false);
        ReflectionTestUtils.setField(listener, "conversationService", conversationService);

        Message revokedMsg = privateMessage("srv-revoked", "A", "B", true);
        Message expiredMsg = privateMessage("srv-expired", "A", "B", true);
        listener.onMessage(List.of(revokedMsg, expiredMsg));

        verifyNoInteractions(conversationService, state, writer);
        verify(queue, never()).sendBatch(eq(TopicNames.DELIVERY), anyList());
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
        when(membership.checkFanoutReceivePermissions(eq("crew"), eq(1L), anyList())).thenAnswer(inv -> {
            List<String> members = inv.getArgument(2);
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

    @Test
    void sparseReplay1And11PlusCrashAfterCommitShouldRestoreSnapshotsKeepColdUnreadNullAndNeverDoubleCountWarmUnread() {
        QueueAdapter queue = mock(QueueAdapter.class);
        AtomicBoolean failNextDelivery = new AtomicBoolean(true);
        List<Message> delivered = new ArrayList<>();
        doAnswer(inv -> {
            if (failNextDelivery.compareAndSet(true, false)) {
                throw new IllegalStateException("Injected crash after history commit and hot state advance");
            }
            List<KeyedMessage<byte[]>> batch = inv.getArgument(1);
            for (KeyedMessage<byte[]> item : batch) {
                delivered.add(QueueMessageMapper.parse(item.payload()));
            }
            return null;
        }).when(queue).sendBatch(eq(TopicNames.DELIVERY), anyList());

        SeqAwareInMemoryStateStore stateStore = new SeqAwareInMemoryStateStore();
        UserMaxSeqPersistenceWriter writer = mock(UserMaxSeqPersistenceWriter.class);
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
                        new MessageProducer(queue, new ObjectMapper(), 786432),
                        new GroupFanoutPlanner(200, 10, 524288)),
                mock(GroupMembershipFacade.class),
                new DefaultMessagePolicyEngine(),
                stateStore,
                writer,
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

        // 冷缓存下仅推进 maxSeq=11，绝不因 minBatchSeq==1 凭空写入 u=2
        assertEquals(11L, stateStore.getUserMaxSeq("B", "s:A:B"));
        assertNull(stateStore.getUnreadOrNull("B", "s:A:B"),
                "冷缓存稀疏重放 [1, 11] 只推进 maxSeq=11，热未读必须保持 null 交由读路径精确回算");
        assertTrue(delivered.isEmpty());

        // 模拟读路径冷恢复将精确未读回暖为 11
        stateStore.warmUnreadState("B", "s:A:B", 11L, 0L, 11);
        assertEquals(11, stateStore.getUnreadOrNull("B", "s:A:B"));

        // 阶段 2：队列重放同一稀疏批次 [1, 11]（携带新鲜时间戳），commitBatch 复原原 seq 与原快照，不重复累加未读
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
        assertEquals(11L, stateStore.getUserMaxSeq("B", "s:A:B"));
        assertEquals(11, stateStore.getUnreadOrNull("B", "s:A:B"),
                "崩溃重放 [1, 11] 不得重复累加已回暖的未读数");
        assertEquals(2, delivered.size());
        assertArrayEquals("body-seq-1".getBytes(StandardCharsets.UTF_8), delivered.get(0).getContent());
        assertArrayEquals("committed-body-11".getBytes(StandardCharsets.UTF_8), delivered.get(1).getContent());
    }

    private static final class SeqAwareInMemoryStateStore implements ConversationStateStore {
        private final Map<String, Long> convMaxSeq = new ConcurrentHashMap<>();
        private final Map<String, Long> userMaxSeq = new ConcurrentHashMap<>();
        private final Map<String, Integer> userUnread = new ConcurrentHashMap<>();

        @Override
        public void setConversationMaxSeq(String conversationId, long seq) {
            convMaxSeq.merge(conversationId, seq, Math::max);
        }

        @Override
        public Long getConversationMaxSeq(String conversationId) {
            return convMaxSeq.get(conversationId);
        }

        @Override
        public void setUserMaxSeq(String userId, String conversationId, long seq) {
            userMaxSeq.put(userId + "\0" + conversationId, seq);
        }

        @Override
        public synchronized void advanceUserMaxSeq(
                String userId,
                String conversationId,
                long maxSeq,
                long minBatchSeq,
                List<Long> unreadSeqs) {
            String key = userId + "\0" + conversationId;
            long current = userMaxSeq.getOrDefault(key, 0L);
            if (maxSeq <= current) {
                return;
            }
            userMaxSeq.put(key, maxSeq);
            int delta = 0;
            for (Long seq : unreadSeqs) {
                if (seq != null && seq > current) {
                    delta++;
                }
            }
            Integer rawUnread = userUnread.get(key);
            if (rawUnread != null && delta > 0) {
                userUnread.put(key, rawUnread + delta);
            }
        }

        @Override
        public Long getUserMaxSeq(String userId, String conversationId) {
            return userMaxSeq.get(userId + "\0" + conversationId);
        }

        @Override
        public void setUserReadSeq(String userId, String conversationId, long seq) {
        }

        @Override
        public Long getUserReadSeq(String userId, String conversationId) {
            return null;
        }

        @Override
        public ReadState advanceReadState(
                String userId,
                String conversationId,
                long requestedReadSeq,
                long knownReadSeq,
                long knownMaxSeq) {
            return new ReadState(requestedReadSeq, 0, false);
        }

        @Override
        public void incrementUnread(String userId, String conversationId) {
            userUnread.merge(userId + "\0" + conversationId, 1, Integer::sum);
        }

        @Override
        public int getUnread(String userId, String conversationId) {
            return userUnread.getOrDefault(userId + "\0" + conversationId, 0);
        }

        @Override
        public Integer getUnreadOrNull(String userId, String conversationId) {
            return userUnread.get(userId + "\0" + conversationId);
        }

        @Override
        public synchronized void warmUnreadState(
                String userId,
                String conversationId,
                long expectedMaxSeq,
                long expectedReadSeq,
                int exactUnread) {
            String key = userId + "\0" + conversationId;
            long currentMax = userMaxSeq.getOrDefault(key, 0L);
            if (currentMax > expectedMaxSeq) {
                return;
            }
            if (expectedMaxSeq > currentMax) {
                userMaxSeq.put(key, expectedMaxSeq);
            }
            userUnread.put(key, Math.max(0, exactUnread));
        }

        @Override
        public void setUnread(String userId, String conversationId, int unreadCount) {
            userUnread.put(userId + "\0" + conversationId, unreadCount);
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
