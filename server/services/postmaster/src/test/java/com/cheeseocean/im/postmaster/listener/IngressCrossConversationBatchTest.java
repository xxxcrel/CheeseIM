package com.cheeseocean.im.postmaster.listener;

import com.cheeseocean.im.common.api.conversation.ConversationService;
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
import com.cheeseocean.im.common.core.constants.RedisKeys;
import com.cheeseocean.im.common.core.constants.TopicNames;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.history.model.MessageIdMapping;
import com.cheeseocean.im.common.core.queue.BatchMessageProcessingException;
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
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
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
 * 验证 {@link IngressEventListener} 跨会话五段式整批流水线、R06/R07/R08 幂等耐久不变量及新鲜消息跳过 Mongo 映射查询。
 *
 * @author xxxcrel
 */
class IngressCrossConversationBatchTest {

    @Test
    void shouldBatchMultipleConversationsIntoSingleRoundTripPerStageAndSkipFreshMongoLookup() {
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
        verify(f.seqs, times(1)).allocateBatch(anyMap());
        verify(f.inbox, times(1)).bindSequences(anyList(), anyString());
        verify(f.queue, times(1)).sendBatch(eq(TopicNames.HISTORY), anyList());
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
    void shouldEnforceR07OnHistoryFailureAndReuseStableSeqsOnReplay() {
        Fixture f = new Fixture();
        long now = System.currentTimeMillis();
        Message m1 = message("m1", ChatType.PRIVATE, "u1", "u2", false, now);
        Message m2 = message("m2", ChatType.PRIVATE, "u3", "u4", false, now);
        f.failHistoryBatch = true;

        assertThrows(IllegalStateException.class, () -> f.listener.onMessage(List.of(m1, m2)));

        verifyNoInteractions(f.state, f.writer);
        verify(f.queue, never()).sendBatch(eq(TopicNames.DELIVERY), anyList());
        f.inbox.assertReleased(m1, 1L);
        f.inbox.assertReleased(m2, 1L);

        f.failHistoryBatch = false;
        Message replay1 = message("m1", ChatType.PRIVATE, "u1", "u2", false, now);
        Message replay2 = message("m2", ChatType.PRIVATE, "u3", "u4", false, now);
        f.listener.onMessage(List.of(replay1, replay2));

        assertEquals(1L, replay1.getSeq());
        assertEquals(1L, replay2.getSeq());
        verify(f.seqs, times(1)).allocateBatch(anyMap());
        f.inbox.assertCompleted(replay1, replay2);
    }

    @Test
    void shouldQueryMongoAndRecoverPersistedSeqForAgedReplayOutsideSkipWindow() {
        Fixture f = new Fixture();
        long agedSendTime = System.currentTimeMillis() - 600_000L;
        Message aged = message("srv-aged", ChatType.PRIVATE, "u1", "u2", false, agedSendTime);
        Message fresh = message("srv-fresh", ChatType.PRIVATE, "u3", "u4", false, System.currentTimeMillis());

        MessageIdMapping mapping = new MessageIdMapping();
        mapping.setServerMsgId("srv-aged");
        mapping.setConversationId("s:u1:u2");
        mapping.setSeq(42L);
        when(f.historyRepository.findMappingsByServerMessageIds(List.of("srv-aged")))
                .thenReturn(Map.of("srv-aged", mapping));

        f.listener.onMessage(List.of(aged, fresh));

        assertEquals(42L, aged.getSeq());
        assertEquals(1L, fresh.getSeq());
        verify(f.historyRepository, times(1)).findMappingsByServerMessageIds(List.of("srv-aged"));
        verify(f.seqs, never()).allocateBatch(eq("s:u1:u2"), anyInt());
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
    void shouldCompleteMultiConversationPrefixInSingleBatchBeforeReportingConflictAndAllowTrailingReplay() {
        Fixture f = new Fixture();
        long now = System.currentTimeMillis();
        Message origB = message("conflict-b", ChatType.PRIVATE, "u5", "u6", false, now);
        f.listener.onMessage(List.of(origB));

        Message legacy = message("legacy-read", ChatType.PRIVATE, "u1", "u2", false, now);
        legacy.setContentType(ContentType.READ_RECEIPT);
        Message m1 = message("m1", ChatType.PRIVATE, "u1", "u2", false, now);
        Message m1Copy = message("m1", ChatType.PRIVATE, "u1", "u2", false, now);
        Message m2 = message("m2", ChatType.PRIVATE, "u3", "u4", false, now);
        Message conflictingB = message("conflict-b", ChatType.PRIVATE, "u5", "u6", false, now);
        conflictingB.setContent("tampered".getBytes());
        Message m3 = message("m3", ChatType.PRIVATE, "u7", "u8", false, now);

        List<Message> batch = Arrays.asList(null, legacy, m1, m1Copy, m2, conflictingB, m3);
        BatchMessageProcessingException failure = assertThrows(
                BatchMessageProcessingException.class,
                () -> f.listener.onMessage(batch));

        assertEquals(5, failure.getFailedIndex());
        assertTrue(failure.isNonRetryable());
        // m1 与 m2 跨会话前缀在单次整批流水线中一并完成，不再拆批或递归重入。
        verify(f.seqs, times(1)).allocateBatch(anyMap());
        verify(f.queue, times(1)).sendBatch(eq(TopicNames.HISTORY), anyList());
        verify(f.state, times(1)).advanceUserMaxSeqBatch(anyList());
        assertEquals(1L, m1.getSeq());
        assertEquals(1L, m2.getSeq());
        f.inbox.assertCompleted(origB, m1, m2);
        f.inbox.assertReleased(m3, 0L);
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
        f.inbox.assertReleased(m1, 1L);
        f.inbox.assertReleased(m2, 1L);
        f.inbox.assertReleased(m3, 0L);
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
        verify(f.seqs, times(1)).allocateBatch(anyMap());
        f.inbox.assertCompleted(origB, replayM1, replayM2);
        f.inbox.assertReleased(m3, 0L);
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
        return RedisKeys.ingressMessageInbox(IngressMessageFingerprint.serverMessageId(message.getServerMsgId()));
    }

    private static final class Fixture {
        final ObjectMapper mapper = new ObjectMapper();
        final QueueAdapter queue = mock(QueueAdapter.class);
        final ConversationSeqService seqs = mock(ConversationSeqService.class);
        final GroupMembershipFacade membership = mock(GroupMembershipFacade.class);
        final ConversationService conversations = mock(ConversationService.class);
        final ConversationStateStore state = mock(ConversationStateStore.class);
        final UserMaxSeqPersistenceWriter writer = mock(UserMaxSeqPersistenceWriter.class);
        final MessageHistoryRepository historyRepository = mock(MessageHistoryRepository.class);
        final StatefulInbox inbox = spy(new StatefulInbox());
        final GroupFanoutPlanner planner = new GroupFanoutPlanner(200, 10, 524288);
        final List<HistoryEvent> histories = new ArrayList<>();
        final List<GroupFanoutEvent> fanouts = new ArrayList<>();
        final List<KeyedMessage<Message>> deliveries = new ArrayList<>();
        final IngressEventListener listener;
        boolean failHistoryBatch;

        Fixture() {
            Map<String, Long> maxSequences = new LinkedHashMap<>();
            when(seqs.allocateBatch(anyString(), anyInt())).thenAnswer(call -> {
                String convId = call.getArgument(0);
                int count = call.getArgument(1);
                long last = maxSequences.getOrDefault(convId, 0L);
                maxSequences.put(convId, last + count);
                return new ConversationSeqService.SeqBatch(new SequenceRange(last + 1L, last + count));
            });
            when(seqs.allocateBatch(anyMap())).thenAnswer(call -> {
                Map<String, Integer> counts = call.getArgument(0);
                Map<String, ConversationSeqService.SeqBatch> result = new LinkedHashMap<>();
                for (Map.Entry<String, Integer> entry : counts.entrySet()) {
                    long last = maxSequences.getOrDefault(entry.getKey(), 0L);
                    maxSequences.put(entry.getKey(), last + entry.getValue());
                    result.put(entry.getKey(),
                            new ConversationSeqService.SeqBatch(new SequenceRange(last + 1L, last + entry.getValue())));
                }
                return result;
            });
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
                if (failHistoryBatch) {
                    throw new IllegalStateException("Injected history batch failure");
                }
                List<KeyedMessage<byte[]>> batch = call.getArgument(1);
                for (KeyedMessage<byte[]> entry : batch) {
                    histories.add(ProtoHistoryEventMapper.parse(entry.payload()));
                }
                return null;
            }).when(queue).sendBatch(eq(TopicNames.HISTORY), anyList());
            doAnswer(call -> {
                List<KeyedMessage<byte[]>> batch = call.getArgument(1);
                for (KeyedMessage<byte[]> entry : batch) {
                    deliveries.add(new KeyedMessage<>(entry.key(),
                            ProtoMessageMapper.fromProto(ProtoMessage.parseFrom(entry.payload()))));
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
                if (TopicNames.HISTORY.equals(topic)) {
                    histories.add(ProtoHistoryEventMapper.parse(payload));
                } else if (TopicNames.GROUP_FANOUT.equals(topic)) {
                    fanouts.add(mapper.readValue(payload, GroupFanoutEvent.class));
                }
                return null;
            }).when(queue).send(anyString(), anyString(), any(byte[].class));

            listener = new IngressEventListener(
                    new MessageProducer(queue),
                    new HistoryEventProducer(queue),
                    membership,
                    seqs,
                    new DefaultMessagePolicyEngine(),
                    planner,
                    state,
                    writer,
                    inbox,
                    historyRepository,
                    true,
                    300_000L);
            ReflectionTestUtils.setField(listener, "conversationService", conversations);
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
                claims.add(new Claim(request.key(), status, state.seq, now + 30_000L));
            }
            return claims;
        }

        @Override
        public Map<String, Long> bindSequences(List<SequenceBinding> bindings, String owner) {
            Map<String, Long> result = new LinkedHashMap<>();
            for (SequenceBinding binding : bindings) {
                State state = states.get(binding.key());
                if (state.seq == 0L) {
                    state.seq = binding.proposedSeq();
                }
                result.put(binding.key(), state.seq);
            }
            return result;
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

        void assertReleased(Message message, long expectedSeq) {
            State state = states.get(inboxKey(message));
            assertEquals(expectedSeq, state.seq);
            assertEquals(null, state.owner);
        }

        private static final class State {
            final String fingerprint;
            String owner;
            long seq;
            boolean completed;

            State(String fingerprint) {
                this.fingerprint = fingerprint;
            }
        }
    }
}
