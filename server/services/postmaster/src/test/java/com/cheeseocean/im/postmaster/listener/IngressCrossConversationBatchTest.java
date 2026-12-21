package com.cheeseocean.im.postmaster.listener;

import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.MessageOptions;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.GroupSendPermissionCode;
import com.cheeseocean.im.common.api.enums.GroupTypeEnum;
import com.cheeseocean.im.common.api.event.GroupFanoutEvent;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionDecision;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionResult;
import com.cheeseocean.im.common.api.protocol.ProtoMessageMapper;
import com.cheeseocean.im.common.api.protocol.QueueMessageMapper;
import com.cheeseocean.im.common.core.constants.RedisKeys;
import com.cheeseocean.im.common.core.constants.TopicNames;
import com.cheeseocean.im.common.core.history.HistoryCommitInput;
import com.cheeseocean.im.common.core.history.HistoryCommitResult;
import com.cheeseocean.im.common.core.history.HistoryCommitStatus;
import com.cheeseocean.im.common.core.history.HistoryIdentityConflictException;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.history.model.AttachmentMetadata;
import com.cheeseocean.im.common.core.history.model.MessageIdMapping;
import com.cheeseocean.im.common.core.history.model.MessageMutation;
import com.cheeseocean.im.common.core.history.model.MessageSlot;
import com.cheeseocean.im.common.core.queue.BatchMessageProcessingException;
import com.cheeseocean.im.common.core.queue.KeyedMessage;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import com.cheeseocean.im.common.core.send.MessageSendFingerprint;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.common.core.store.idempotency.ingress.IngressMessageInboxStore;
import com.cheeseocean.im.postmaster.sender.MessageProducer;
import com.cheeseocean.im.postmaster.service.DefaultMessagePolicyEngine;
import com.cheeseocean.im.postmaster.service.GroupFanoutPlanner;
import com.cheeseocean.im.postmaster.service.GroupMembershipFacade;
import com.cheeseocean.im.postmaster.service.UserMaxSeqPersistenceWriter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 验证 {@link IngressEventListener} 跨会话整批原子提交、冲突前缀回滚重试与投递收口不变量。
 *
 * @author xxxcrel
 */
class IngressCrossConversationBatchTest {

    @Test
    void shouldBatchMultipleConversationsIntoSingleRoundTripPerStageWithoutExtraLookup() {
        Fixture f = new Fixture();
        long now = System.currentTimeMillis();
        Message m1 = message("m1", ChatType.PRIVATE, "u1", "u2", false, now);
        Message m2 = message("m2", ChatType.PRIVATE, "u3", "u4", false, now);
        Message m3 = message("m3", ChatType.PRIVATE, "u5", "u6", false, now);

        f.listener.onMessage(List.of(m1, m2, m3));

        assertEquals(1L, m1.getSeq());
        assertEquals(1L, m2.getSeq());
        assertEquals(1L, m3.getSeq());
        verify(f.historyRepository, never()).findMappingsByServerMessageIds(anyList());
        verify(f.historyRepository, never()).findMappingsByClientIdentities(any());
        verify(f.historyRepository, times(1)).commitBatch(anyList());
        verify(f.state, times(1)).advanceUserMaxSeqBatch(anyList());
        verify(f.state, times(1)).setConversationMaxSeqBatch(Map.of(
                "s:u1:u2", 1L,
                "s:u3:u4", 1L,
                "s:u5:u6", 1L));
        verify(f.queue, times(1)).sendBatch(eq(TopicNames.DELIVERY), anyList());
        verify(f.inbox, times(1)).completeBatch(anyList(), anyString());
        assertEquals(3, f.histories.size());
        assertEquals(3, f.deliveries.size());
    }

    @Test
    void shouldPreserveMonotonicSeqForInterleavedRunsOfSameConversation() {
        Fixture f = new Fixture();
        long now = System.currentTimeMillis();
        Message flagged1 = message("f1", ChatType.PRIVATE, "A", "B", true, now);
        Message notice = message("n1", ChatType.NOTIFICATION, "A", "B", false, now);
        Message flagged2 = message("f2", ChatType.PRIVATE, "A", "B", true, now);

        f.listener.onMessage(List.of(flagged1, notice, flagged2));

        assertEquals(1L, flagged1.getSeq());
        assertEquals(2L, notice.getSeq());
        assertEquals(3L, flagged2.getSeq());
        assertEquals(List.of(1L, 2L, 3L), f.deliveries.stream().map(d -> d.payload().getSeq()).toList());
        verify(f.inbox, times(1)).completeBatch(anyList(), anyString());
    }

    @Test
    void shouldEnforceDurabilityOnCommitFailureAndCommitCleanlyOnReplay() {
        Fixture f = new Fixture();
        long now = System.currentTimeMillis();
        Message m1 = message("m1", ChatType.PRIVATE, "u1", "u2", false, now);
        Message m2 = message("m2", ChatType.PRIVATE, "u3", "u4", false, now);
        f.failHistoryBatch = true;

        assertThrows(IllegalStateException.class, () -> f.listener.onMessage(List.of(m1, m2)));

        verifyNoInteractions(f.state, f.writer);
        verify(f.queue, never()).sendBatch(eq(TopicNames.DELIVERY), anyList());
        f.inbox.assertReleased(m1);
        f.inbox.assertReleased(m2);
        assertTrue(f.histories.isEmpty());

        f.failHistoryBatch = false;
        Message replay1 = message("m1", ChatType.PRIVATE, "u1", "u2", false, now);
        Message replay2 = message("m2", ChatType.PRIVATE, "u3", "u4", false, now);
        f.listener.onMessage(List.of(replay1, replay2));

        assertEquals(1L, replay1.getSeq());
        assertEquals(1L, replay2.getSeq());
        assertEquals(2, f.histories.size());
        f.inbox.assertCompleted(replay1, replay2);
    }

    @Test
    void shouldRecoverPersistedSeqInsideCommitBatchWhenIngressInboxExpired() {
        Fixture f = new Fixture();
        long agedSendTime = System.currentTimeMillis() - 600_000L;
        Message seeded = message("srv-aged", ChatType.PRIVATE, "u1", "u2", false, agedSendTime);
        f.historyRepository.seedPersisted("s:u1:u2", 42L, seeded);

        Message aged = message("srv-aged", ChatType.PRIVATE, "u1", "u2", false, System.currentTimeMillis());
        Message fresh = message("srv-fresh", ChatType.PRIVATE, "u3", "u4", false, System.currentTimeMillis());

        f.listener.onMessage(List.of(aged, fresh));

        assertEquals(42L, aged.getSeq());
        assertEquals(agedSendTime, aged.getSendTime());
        assertEquals(1L, fresh.getSeq());
        verify(f.historyRepository, times(1)).commitBatch(anyList());
    }

    @Test
    void shouldBatchMultipleGroupFanoutJobsInSingleSendBatchCall() {
        Fixture f = new Fixture();
        long now = System.currentTimeMillis();
        Message g1 = groupMessage("gm1", "crew-1", "u1", now);
        Message g2 = groupMessage("gm2", "crew-2", "u2", now);

        f.listener.onMessage(List.of(g1, g2));

        verify(f.queue, times(1)).sendBatch(eq(TopicNames.GROUP_FANOUT), anyList());
        assertEquals(2, f.fanouts.size());
        assertTrue(f.fanouts.stream().allMatch(GroupFanoutEvent::isCreateConversation));
    }

    @Test
    void shouldCompleteMultiConversationPrefixBeforeReportingConflictAndAllowTrailingReplay() {
        Fixture f = new Fixture();
        long now = System.currentTimeMillis();
        Message origB = message("conflict-b", ChatType.PRIVATE, "u5", "u6", false, now);
        f.listener.onMessage(List.of(origB));

        Message m1 = message("m1", ChatType.PRIVATE, "u1", "u2", false, now);
        Message m1Copy = message("m1", ChatType.PRIVATE, "u1", "u2", false, now);
        Message m2 = message("m2", ChatType.PRIVATE, "u3", "u4", false, now);
        Message conflictingB = message("conflict-b", ChatType.PRIVATE, "u5", "u6", false, now);
        conflictingB.setContent("tampered".getBytes());
        Message m3 = message("m3", ChatType.PRIVATE, "u7", "u8", false, now);

        List<Message> batch = Arrays.asList(null, m1, m1Copy, m2, conflictingB, m3);
        BatchMessageProcessingException failure = assertThrows(
                BatchMessageProcessingException.class,
                () -> f.listener.onMessage(batch));

        assertEquals(4, failure.getFailedIndex());
        assertTrue(failure.isNonRetryable());
        assertEquals(1L, m1.getSeq());
        assertEquals(1L, m2.getSeq());
        f.inbox.assertCompleted(origB, m1, m2);
        f.inbox.assertReleased(m3);
        assertEquals(List.of("conflict-b", "m1", "m2"),
                f.deliveries.stream().map(d -> d.payload().getServerMsgId()).toList());

        f.listener.onMessage(List.of(m3));
        f.inbox.assertCompleted(origB, m1, m2, m3);
        assertEquals(List.of("conflict-b", "m1", "m2", "m3"),
                f.deliveries.stream().map(d -> d.payload().getServerMsgId()).toList());
    }

    @Test
    void shouldPropagateSystemExceptionWithoutIndexWhenCrossConversationPrefixHistoryFailsBeforeConflict() {
        Fixture f = new Fixture();
        long now = System.currentTimeMillis();
        Message origB = message("conflict-b", ChatType.PRIVATE, "u5", "u6", false, now);
        f.listener.onMessage(List.of(origB));

        Message m1 = message("m1", ChatType.PRIVATE, "u1", "u2", false, now);
        Message m2 = message("m2", ChatType.PRIVATE, "u3", "u4", false, now);
        Message conflictingB = message("conflict-b", ChatType.PRIVATE, "u5", "u6", false, now);
        conflictingB.setContent("tampered".getBytes());
        Message m3 = message("m3", ChatType.PRIVATE, "u7", "u8", false, now);

        f.failHistoryBatch = true;
        RuntimeException systemFailure = assertThrows(
                IllegalStateException.class,
                () -> f.listener.onMessage(List.of(m1, m2, conflictingB, m3)));

        assertNull(BatchMessageProcessingException.unwrap(systemFailure));
        f.inbox.assertReleased(m1);
        f.inbox.assertReleased(m2);
        f.inbox.assertReleased(m3);
        assertEquals(List.of("conflict-b"),
                f.deliveries.stream().map(d -> d.payload().getServerMsgId()).toList());

        f.failHistoryBatch = false;
        Message replayM1 = message("m1", ChatType.PRIVATE, "u1", "u2", false, now);
        Message replayM2 = message("m2", ChatType.PRIVATE, "u3", "u4", false, now);
        BatchMessageProcessingException conflictFailure = assertThrows(
                BatchMessageProcessingException.class,
                () -> f.listener.onMessage(List.of(replayM1, replayM2, conflictingB, m3)));

        assertEquals(2, conflictFailure.getFailedIndex());
        assertTrue(conflictFailure.isNonRetryable());
        assertEquals(1L, replayM1.getSeq());
        assertEquals(1L, replayM2.getSeq());
        f.inbox.assertCompleted(origB, replayM1, replayM2);
        f.inbox.assertReleased(m3);
        assertEquals(List.of("conflict-b", "m1", "m2"),
                f.deliveries.stream().map(d -> d.payload().getServerMsgId()).toList());

        f.listener.onMessage(List.of(m3));
        f.inbox.assertCompleted(origB, replayM1, replayM2, m3);
    }

    private static Message message(
            String id,
            ChatType type,
            String sender,
            String receiver,
            boolean notification,
            long sendTime) {
        Message message = new Message();
        message.setServerMsgId(id);
        message.setClientMsgId("client-" + id);
        message.setChatType(type);
        message.setSenderId(sender);
        message.setReceiverId(receiver);
        message.setContentType(ContentType.TEXT);
        message.setContent(id.getBytes());
        message.setSendTime(sendTime);
        MessageOptions options = new MessageOptions();
        options.setNotification(notification);
        options.setNeedHistory(true);
        options.setNeedOnlinePush(true);
        message.setOptions(options);
        return ProtoMessageMapper.fromProto(ProtoMessageMapper.toProto(message));
    }

    private static Message groupMessage(String id, String groupId, String sender, long sendTime) {
        Message message = message(id, ChatType.GROUP, sender, null, false, sendTime);
        message.setGroupId(groupId);
        return message;
    }

    private static String inboxKey(Message message) {
        return RedisKeys.ingressMessageInbox(MessageSendFingerprint.serverMessageIdHash(message.getServerMsgId()));
    }

    private static final class Fixture {
        final ObjectMapper mapper = new ObjectMapper();
        final QueueAdapter queue = mock(QueueAdapter.class);
        final GroupMembershipFacade membership = mock(GroupMembershipFacade.class);
        final ConversationService conversations = mock(ConversationService.class);
        final ConversationStateStore state = mock(ConversationStateStore.class);
        final UserMaxSeqPersistenceWriter writer = mock(UserMaxSeqPersistenceWriter.class);
        final InMemoryHistoryRepo historyRepository = spy(new InMemoryHistoryRepo(this));
        final StatefulInbox inbox = spy(new StatefulInbox());
        final GroupFanoutPlanner planner = new GroupFanoutPlanner(200, 10, 524288);
        final List<HistoryCommitResult> histories = new ArrayList<>();
        final List<GroupFanoutEvent> fanouts = new ArrayList<>();
        final List<KeyedMessage<Message>> deliveries = new ArrayList<>();
        final IngressEventListener listener;
        boolean failHistoryBatch;

        Fixture() {
            when(membership.checkSendPermissions(anyString(), anyList())).thenAnswer(call -> {
                GroupMessageSendPermissionResult result = new GroupMessageSendPermissionResult();
                result.setGroupId(call.getArgument(0));
                result.setGroupType(GroupTypeEnum.NORMAL_GROUP);
                result.setMembershipVersion(7L);
                List<String> senders = call.getArgument(1);
                result.setDecisions(senders.stream()
                        .map(sender -> GroupMessageSendPermissionDecision.of(sender, GroupSendPermissionCode.ALLOWED, 0L))
                        .toList());
                return result;
            });
            doAnswer(call -> {
                List<KeyedMessage<byte[]>> batch = call.getArgument(1);
                for (KeyedMessage<byte[]> entry : batch) {
                    deliveries.add(new KeyedMessage<>(entry.key(),
                            QueueMessageMapper.parse(entry.payload())));
                }
                return null;
            }).when(queue).sendBatch(eq(TopicNames.DELIVERY), anyList());
            doAnswer(call -> {
                List<KeyedMessage<byte[]>> batch = call.getArgument(1);
                for (KeyedMessage<byte[]> entry : batch) {
                    fanouts.add(mapper.readValue(entry.payload(), GroupFanoutEvent.class));
                }
                return null;
            }).when(queue).sendBatch(eq(TopicNames.GROUP_FANOUT), anyList());
            doAnswer(call -> {
                String topic = call.getArgument(0);
                byte[] payload = call.getArgument(2);
                if (TopicNames.GROUP_FANOUT.equals(topic)) {
                    fanouts.add(mapper.readValue(payload, GroupFanoutEvent.class));
                }
                return null;
            }).when(queue).send(anyString(), anyString(), any(byte[].class));

            listener = new IngressEventListener(
                    new IngressPostCommitFanoutCoordinator(
                            new MessageProducer(queue, new ObjectMapper(), 786432), planner),
                    membership,
                    new DefaultMessagePolicyEngine(),
                    state,
                    writer,
                    inbox,
                    historyRepository,
                    true);
            ReflectionTestUtils.setField(listener, "conversationService", conversations);
        }
    }

    private static class InMemoryHistoryRepo implements MessageHistoryRepository {
        private final Fixture fixture;
        private final Map<ClientMessageIdentity, HistoryCommitResult> committedByIdentity = new LinkedHashMap<>();
        private final Map<String, AtomicLong> seqByConv = new LinkedHashMap<>();

        InMemoryHistoryRepo(Fixture fixture) {
            this.fixture = fixture;
        }

        void seedPersisted(String convId, long seq, Message message) {
            String fp = MessageSendFingerprint.resolvePayloadFingerprint(message);
            ClientMessageIdentity id = new ClientMessageIdentity(convId, message.getSenderId(), message.getClientMsgId());
            MessageSlot slot = new MessageSlot();
            slot.setSeq(seq);
            slot.setClientMsgId(message.getClientMsgId());
            slot.setServerMsgId(message.getServerMsgId());
            slot.setSenderId(message.getSenderId());
            slot.setReceiverId(message.getReceiverId());
            slot.setSessionType(message.getChatType().getCode());
            slot.setContentType(message.getContentType().getCode());
            slot.setContent(message.getContent());
            slot.setSendTime(message.getSendTime());
            slot.setOptions(message.getOptions());
            committedByIdentity.put(id, new HistoryCommitResult(
                    0, convId, message.getSenderId(), message.getClientMsgId(),
                    message.getServerMsgId(), seq,
                    message.getSendTime() == null ? 0L : message.getSendTime(),
                    0L, fp, HistoryCommitStatus.REPLAYED_EXISTING, slot));
            seqByConv.computeIfAbsent(convId, ignored -> new AtomicLong(0L)).accumulateAndGet(seq, Math::max);
        }

        @Override
        public List<HistoryCommitResult> commitBatch(List<HistoryCommitInput> inputs) {
            if (fixture.failHistoryBatch) {
                throw new IllegalStateException("Injected history batch failure");
            }
            for (HistoryCommitInput input : inputs) {
                HistoryCommitResult existing = committedByIdentity.get(input.identity());
                if (existing != null && !Objects.equals(existing.payloadFingerprint(), input.payloadFingerprint())) {
                    throw new HistoryIdentityConflictException(
                            input.originalIndex(), "Conflicting payloadFingerprint");
                }
            }
            List<HistoryCommitResult> out = new ArrayList<>(inputs.size());
            for (HistoryCommitInput input : inputs) {
                HistoryCommitResult existing = committedByIdentity.get(input.identity());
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
                    continue;
                }
                long seq = seqByConv.computeIfAbsent(input.conversationId(), ignored -> new AtomicLong(0L))
                        .incrementAndGet();
                Message msg = input.message();
                long sendTime = msg.getSendTime() == null ? 0L : msg.getSendTime();
                HistoryCommitResult res = new HistoryCommitResult(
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
                        null);
                committedByIdentity.put(input.identity(), res);
                fixture.histories.add(res);
                out.add(res);
            }
            return out;
        }

        @Override
        public List<MessageSlot> findRecentMessages(String conversationId, int limit) {
            return List.of();
        }

        @Override
        public MessageRangeSlice findMessagesBySeqRange(String conversationId, long beginSeq, long endSeq, int limit) {
            return new MessageRangeSlice(List.of(), endSeq, true, 0);
        }

        @Override
        public MessageSlot findSlot(String conversationId, long seq) {
            return null;
        }

        @Override
        public AttachmentMetadata findAttachmentMetadata(String attachmentId) {
            return null;
        }

        @Override
        public List<MessageMutation> findRevokedMutations(List<String> serverMsgIds) {
            return List.of();
        }

        @Override
        public MessageIdMapping findMappingByServerMessageId(String serverMsgId) {
            return null;
        }

        @Override
        public MessageMutation findMutationById(String mutationId) {
            return null;
        }

        @Override
        public MessageMutation upsertMutation(MessageMutation mutation) {
            return mutation;
        }

        @Override
        public List<MessageMutation> findMutationsAfter(
                String conversationId, Instant afterCreatedAt, String afterMutationId, int limit) {
            return List.of();
        }
    }

    private static class StatefulInbox implements IngressMessageInboxStore {
        final Map<String, State> states = new LinkedHashMap<>();

        @Override
        public List<Claim> claimBatch(List<ClaimRequest> requests, String owner, long now) {
            List<Claim> claims = new ArrayList<>();
            for (ClaimRequest request : requests) {
                State state = states.computeIfAbsent(request.key(), ignored -> new State(request.payloadFingerprint()));
                ClaimStatus status;
                if (!state.fingerprint.equals(request.payloadFingerprint())) {
                    status = ClaimStatus.CONFLICT;
                } else if (state.completed) {
                    status = ClaimStatus.COMPLETED;
                } else {
                    state.owner = owner;
                    status = ClaimStatus.ACQUIRED;
                }
                claims.add(new Claim(request.key(), status, now + 30_000L));
            }
            return claims;
        }

        @Override
        public void completeBatch(List<String> keys, String owner) {
            keys.forEach(key -> {
                State state = states.get(key);
                state.completed = true;
                state.owner = null;
            });
        }

        @Override
        public void releaseBatch(List<String> keys, String owner) {
            keys.forEach(key -> {
                State state = states.get(key);
                if (state != null && owner.equals(state.owner)) {
                    state.owner = null;
                }
            });
        }

        void assertCompleted(Message... messages) {
            for (Message message : messages) {
                State state = states.get(inboxKey(message));
                assertTrue(state.completed);
            }
        }

        void assertReleased(Message message) {
            State state = states.get(inboxKey(message));
            assertEquals(null, state.owner);
        }

        private static final class State {
            final String fingerprint;
            String owner;
            boolean completed;

            State(String fingerprint) {
                this.fingerprint = fingerprint;
            }
        }
    }
}
