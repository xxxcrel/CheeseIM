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
import com.cheeseocean.im.common.core.constants.TopicNames;
import com.cheeseocean.im.common.core.history.HistoryCommitInput;
import com.cheeseocean.im.common.core.history.HistoryCommitResult;
import com.cheeseocean.im.common.core.history.HistoryCommitStatus;
import com.cheeseocean.im.common.core.history.model.MessageSlot;
import com.cheeseocean.im.common.core.queue.BatchMessageProcessingException;
import com.cheeseocean.im.common.core.queue.KeyedMessage;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import com.cheeseocean.im.common.core.send.MessageSendFingerprint;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.postmaster.delivery.OnlineDeliveryDispatcher;
import com.cheeseocean.im.postmaster.sender.MessageProducer;
import com.cheeseocean.im.postmaster.service.DefaultMessagePolicyEngine;
import com.cheeseocean.im.postmaster.service.GroupFanoutPlanner;
import com.cheeseocean.im.postmaster.service.GroupMembershipFacade;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P0-01 独立业务正确性验收测试，覆盖历史库 {@code commitBatch} 唯一裁决下的批内去重、冲突截断、
 * 权限优先、500 条满批与跨会话开关对照。
 */
class IngressP001AcceptanceTest {

    private static final long FIXED_SEND_TIME = System.currentTimeMillis();

    @Test
    void gatewayTimestampSurvivesDeliveryAndDoesNotAffectIngressReplayIdentity() {
        Fixture f = new Fixture(true);
        Message first = privateMsg("A", "u1", "u2");
        first.setGatewayRecvAtMs(1000L);
        Message replay = privateMsg("A", "u1", "u2");
        replay.setGatewayRecvAtMs(2000L);

        assertEquals(MessageSendFingerprint.resolvePayloadFingerprint(first),
                MessageSendFingerprint.resolvePayloadFingerprint(replay));
        f.listener.onMessage(List.of(first, replay));
        f.listener.onMessage(List.of(replay));

        assertEquals(List.of("A"), f.historyMsgIds());
        assertEquals(1000L, f.histories.getFirst().gatewayRecvAtMs());
        assertEquals(List.of("A", "A"), f.deliveryMsgIds());
        assertEquals(1000L, f.deliveries.getFirst().payload().getGatewayRecvAtMs());
    }

    @Test
    void singleDeliveryPreservesGatewayTimestamp() {
        Fixture f = new Fixture(true);
        Message message = privateMsg("A", "u1", "u2");
        message.setGatewayRecvAtMs(1000L);
        new MessageProducer(f.queue, new ObjectMapper(), f.deliveryDispatcher, 786432).publish("s:u1:u2", message);

        assertEquals(1000L, f.deliveries.getFirst().payload().getGatewayRecvAtMs());
    }

    @Test
    void gatewayTimestampSurvivesGroupFanoutJsonAndPerTargetProto() {
        Fixture f = new Fixture(true);
        Message message = groupMsg("G", "group-1", "u1");
        message.setGatewayRecvAtMs(1000L);
        f.listener.onMessage(List.of(message));

        GroupFanoutEvent fanout = f.fanouts.getFirst();
        assertEquals(1000L, fanout.getMessages().getFirst().getGatewayRecvAtMs());
        new MessageProducer(f.queue, new ObjectMapper(), f.deliveryDispatcher, 786432).publishForTargets(fanout.getMessages(), List.of(
                new KeyedMessage<>("g:group-1:u2", "u2"),
                new KeyedMessage<>("g:group-1:u3", "u3")));

        assertEquals(List.of("u2", "u3"), f.deliveries.stream()
                .map(delivery -> delivery.payload().getReceiverId()).toList());
        assertEquals(List.of(1000L, 1000L), f.deliveries.stream()
                .map(delivery -> delivery.payload().getGatewayRecvAtMs()).toList());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void scenario01_abcConflictCompletesAAndReplaysC(boolean crossConv) {
        Fixture f = new Fixture(crossConv);
        Message origB = privateMsg("B", "u1", "u2");
        f.listener.onMessage(List.of(origB));

        Message a = privateMsg("A", "u1", "u2");
        Message conflictB = privateMsg("B", "u1", "u2", "tampered-B");
        Message c = privateMsg("C", "u1", "u2");

        BatchMessageProcessingException ex = assertThrows(
                BatchMessageProcessingException.class,
                () -> f.listener.onMessage(List.of(a, conflictB, c)));

        assertEquals(1, ex.getFailedIndex());
        assertTrue(ex.isNonRetryable());
        assertEquals(2L, a.getSeq());
        assertEquals(List.of("B", "A"), f.historyMsgIds());
        assertEquals(List.of("B", "A"), f.deliveryMsgIds());
        assertEquals(0L, f.historyRepo.committedSeq(c));

        f.listener.onMessage(List.of(c));
        assertEquals(3L, c.getSeq());
        assertEquals(List.of("B", "A", "C"), f.historyMsgIds());
        assertEquals(List.of("B", "A", "C"), f.deliveryMsgIds());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void scenario02_04_05_aabConflictReportsOriginalIndex2ForBothSameInstanceAndIndependentCopies(
            boolean sameJavaInstance) {
        Fixture f = new Fixture(true);
        Message origB = privateMsg("B", "u1", "u2");
        f.listener.onMessage(List.of(origB));

        Message a1 = privateMsg("A", "u1", "u2");
        Message a2 = sameJavaInstance ? a1 : privateMsg("A", "u1", "u2");
        Message conflictB = privateMsg("B", "u1", "u2", "tampered-B");

        BatchMessageProcessingException ex = assertThrows(
                BatchMessageProcessingException.class,
                () -> f.listener.onMessage(List.of(a1, a2, conflictB)));

        assertEquals(2, ex.getFailedIndex());
        assertTrue(ex.isNonRetryable());
        assertEquals(2L, a1.getSeq());
        assertEquals(List.of("B", "A"), f.historyMsgIds());
        assertEquals(List.of("B", "A"), f.deliveryMsgIds());
    }

    @Test
    void scenario03_nullAndDuplicatesPreserveOriginalConflictIndex() {
        Fixture f = new Fixture(true);
        Message origB = privateMsg("B", "u3", "u4");
        f.listener.onMessage(List.of(origB));

        Message a1 = privateMsg("A", "u1", "u2");
        Message a2 = privateMsg("A", "u1", "u2");
        Message conflictB = privateMsg("B", "u3", "u4", "tampered-B");
        Message c = privateMsg("C", "u5", "u6");

        List<Message> batch = Arrays.asList(null, a1, a2, conflictB, c);
        BatchMessageProcessingException ex = assertThrows(
                BatchMessageProcessingException.class,
                () -> f.listener.onMessage(batch));

        assertEquals(3, ex.getFailedIndex());
        assertTrue(ex.isNonRetryable());
        assertEquals(List.of("B", "A"), f.historyMsgIds());
        assertEquals(List.of("B", "A"), f.deliveryMsgIds());
        assertEquals(0L, f.historyRepo.committedSeq(c));

        f.listener.onMessage(List.of(c));
        assertEquals(List.of("B", "A", "C"), f.deliveryMsgIds());
    }

    @Test
    void scenario06_committedAAllowsIsolatingConflictBWithoutDuplicateHistory() {
        Fixture f = new Fixture(true);
        Message a = privateMsg("A", "u1", "u2");
        Message origB = privateMsg("B", "u3", "u4");
        f.listener.onMessage(List.of(a, origB));

        Message replayA = privateMsg("A", "u1", "u2");
        Message conflictB = privateMsg("B", "u3", "u4", "tampered");
        Message c = privateMsg("C", "u5", "u6");

        BatchMessageProcessingException ex = assertThrows(
                BatchMessageProcessingException.class,
                () -> f.listener.onMessage(List.of(replayA, conflictB, c)));

        assertEquals(1, ex.getFailedIndex());
        assertTrue(ex.isNonRetryable());
        assertEquals(1L, replayA.getSeq());
        assertEquals(List.of("A", "B"), f.historyMsgIds());
        assertEquals(0L, f.historyRepo.committedSeq(c));

        f.listener.onMessage(List.of(c));
        assertEquals(List.of("A", "B", "C"), f.historyMsgIds());
    }

    @ParameterizedTest
    @ValueSource(strings = {"history", "delivery"})
    void scenario08_09_publishFailureOnABeforeConflictBReturnsSystemExceptionAndReusesSeqOnReplay(String stage) {
        Fixture f = new Fixture(true);
        Message origB = privateMsg("B", "u3", "u4");
        f.listener.onMessage(List.of(origB));

        Message a = privateMsg("A", "u1", "u2");
        Message conflictB = privateMsg("B", "u3", "u4", "tampered");
        Message c = privateMsg("C", "u5", "u6");

        f.failTopic = stage.equals("history") ? "history-commit" : "delivery";
        f.failKey = "s:u1:u2";

        RuntimeException sysEx = assertThrows(
                IllegalStateException.class,
                () -> f.listener.onMessage(List.of(a, conflictB, c)));

        assertNull(BatchMessageProcessingException.unwrap(sysEx));
        assertEquals(stage.equals("delivery") ? 1L : 0L, f.historyRepo.committedSeq(a));
        assertEquals(0L, f.historyRepo.committedSeq(c));

        f.failTopic = null;
        Message replayA = privateMsg("A", "u1", "u2");
        BatchMessageProcessingException conflictEx = assertThrows(
                BatchMessageProcessingException.class,
                () -> f.listener.onMessage(List.of(replayA, conflictB, c)));

        assertEquals(1, conflictEx.getFailedIndex());
        assertTrue(conflictEx.isNonRetryable());
        assertEquals(1L, replayA.getSeq());
        assertEquals(1L, f.historyRepo.committedMaxSeq("s:u1:u2"));
        assertEquals(0L, f.historyRepo.committedSeq(c));

        f.listener.onMessage(List.of(c));
        assertEquals(1L, f.historyRepo.committedSeq(c));
    }

    @Test
    void scenario11_12_earlierGroupPermissionDenialBeatsLaterConflictAcrossInterleavedConversations() {
        Fixture f = new Fixture(true);
        Message origConflict = privateMsg("C-conflict", "u7", "u8");
        f.listener.onMessage(List.of(origConflict));
        f.deniedGroupSenders.add("crew-1:muted");
        f.deniedGroupSenders.add("crew-2:banned");

        Message ok1 = privateMsg("ok1", "u1", "u2");
        Message okGroup = groupMsg("okg", "crew-1", "alice");
        Message denied1 = groupMsg("denied1", "crew-1", "muted");
        Message okMid = privateMsg("okMid", "u3", "u4");
        Message denied2 = groupMsg("denied2", "crew-2", "banned");
        Message conflictLater = privateMsg("C-conflict", "u7", "u8", "changed");
        Message missingId = privateMsg("no-id", "u9", "u10");
        missingId.setServerMsgId(" ");

        BatchMessageProcessingException ex = assertThrows(
                BatchMessageProcessingException.class,
                () -> f.listener.onMessage(
                        List.of(ok1, okGroup, denied1, okMid, denied2, conflictLater, missingId)));

        assertEquals(2, ex.getFailedIndex());
        assertTrue(ex.isNonRetryable());
        assertEquals(List.of("C-conflict", "ok1", "okg"), f.historyMsgIds());
        assertEquals(List.of("C-conflict", "ok1"), f.deliveryMsgIds());
        assertEquals(List.of("okg"), f.fanoutMsgIds());
        assertEquals(0L, f.historyRepo.committedSeq(denied1));
        assertEquals(0L, f.historyRepo.committedSeq(okMid));
        assertEquals(0L, f.historyRepo.committedSeq(denied2));
        // crew-2 位于 denied1(2) 之后，不必多发一次无意义权限查询。
        verify(f.membership, times(1)).checkSendPermissions(eq("crew-1"), anyList());
        verify(f.membership, times(0)).checkSendPermissions(eq("crew-2"), anyList());

        // 从 index 3 继续重放剩余记录：okMid(0) 先完成，再精准报 denied2(1)。
        BatchMessageProcessingException ex2 = assertThrows(
                BatchMessageProcessingException.class,
                () -> f.listener.onMessage(List.of(okMid, denied2, conflictLater, missingId)));
        assertEquals(1, ex2.getFailedIndex());
        assertEquals(1L, f.historyRepo.committedSeq(okMid));
        assertEquals(0L, f.historyRepo.committedSeq(denied2));

        // 从 index 5 继续重放：先报 conflictLater(0)，再报 missingId(0)。
        BatchMessageProcessingException ex3 = assertThrows(
                BatchMessageProcessingException.class,
                () -> f.listener.onMessage(List.of(conflictLater, missingId)));
        assertEquals(0, ex3.getFailedIndex());

        BatchMessageProcessingException ex4 = assertThrows(
                BatchMessageProcessingException.class,
                () -> f.listener.onMessage(List.of(missingId)));
        assertEquals(0, ex4.getFailedIndex());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 250, 499})
    void scenario15_16_maxBatch500ConflictAtStartMiddleEndAcrossBothModes(int conflictIdx) {
        for (boolean crossConv : new boolean[]{false, true}) {
            Fixture f = new Fixture(crossConv);
            String conflictId = "msg-" + conflictIdx;
            String conflictSender = "s-" + (conflictIdx % 25);
            String conflictReceiver = "r-" + (conflictIdx % 25);
            Message seed = privateMsg(conflictId, conflictSender, conflictReceiver);
            f.listener.onMessage(List.of(seed));

            List<Message> batch = new ArrayList<>(500);
            for (int i = 0; i < 500; i++) {
                String id = "msg-" + i;
                String s = "s-" + (i % 25);
                String r = "r-" + (i % 25);
                if (i == conflictIdx) {
                    batch.add(privateMsg(id, s, r, "tampered-payload"));
                } else {
                    batch.add(privateMsg(id, s, r));
                }
            }

            BatchMessageProcessingException ex = assertThrows(
                    BatchMessageProcessingException.class,
                    () -> f.listener.onMessage(batch));

            assertEquals(conflictIdx, ex.getFailedIndex());
            assertTrue(ex.isNonRetryable());
            assertEquals(conflictIdx + 1, f.deliveryMsgIds().size());
            for (int i = 0; i < conflictIdx; i++) {
                assertTrue(f.historyRepo.committedSeq(batch.get(i)) > 0L);
            }
            for (int i = conflictIdx + 1; i < 500; i++) {
                assertEquals(0L, f.historyRepo.committedSeq(batch.get(i)));
            }

            // 重放剩余尾批 [conflictIdx + 1, 500)
            if (conflictIdx + 1 < 500) {
                f.listener.onMessage(batch.subList(conflictIdx + 1, 500));
            }
            assertEquals(500, f.deliveryMsgIds().size());
            for (int i = 0; i < 500; i++) {
                if (i != conflictIdx) {
                    assertTrue(f.historyRepo.committedSeq(batch.get(i)) > 0L);
                }
            }
        }
    }

    @Test
    void measureNormalHotPathLatencyAndCallCountsForBatchSizes1_50_200_500() {
        for (int size : new int[]{1, 50, 200, 500}) {
            // Warmup
            for (int w = 0; w < 5; w++) {
                Fixture warm = new Fixture(true);
                warm.listener.onMessage(buildPrivateBatch(size, "w" + w));
            }
            int iterations = 20;
            long totalNanos = 0L;
            int lastCommitCalls = 0;
            int lastDeliverySendBatch = 0;
            for (int it = 0; it < iterations; it++) {
                Fixture f = new Fixture(true);
                List<Message> batch = buildPrivateBatch(size, "b" + it);
                long start = System.nanoTime();
                f.listener.onMessage(batch);
                totalNanos += System.nanoTime() - start;
                assertEquals(size, f.deliveries.size());
                lastCommitCalls = f.historyRepo.commitCalls;
                lastDeliverySendBatch = f.deliveryPublishCalls;
            }
            double avgMs = (totalNanos / (double) iterations) / 1_000_000.0;
            System.out.printf(
                    "P0-01_BENCH batchSize=%d avgMs=%.3f commitCalls=%d deliveryCalls=%d%n",
                    size, avgMs, lastCommitCalls, lastDeliverySendBatch);
            assertEquals(1, lastCommitCalls);
            assertEquals(1, lastDeliverySendBatch);
        }
    }

    private static List<Message> buildPrivateBatch(int size, String prefix) {
        List<Message> batch = new ArrayList<>(size);
        long now = System.currentTimeMillis();
        for (int i = 0; i < size; i++) {
            Message msg = privateMsg(prefix + "-" + i, "u" + (i % 50), "v" + (i % 50));
            msg.setSendTime(now);
            batch.add(msg);
        }
        return batch;
    }

    private static Message privateMsg(String id, String sender, String receiver) {
        return privateMsg(id, sender, receiver, id);
    }

    private static Message privateMsg(String id, String sender, String receiver, String body) {
        Message message = new Message();
        message.setServerMsgId(id);
        message.setClientMsgId("client-" + id);
        message.setChatType(ChatType.PRIVATE);
        message.setSenderId(sender);
        message.setReceiverId(receiver);
        message.setContentType(ContentType.TEXT);
        message.setContent(body.getBytes(StandardCharsets.UTF_8));
        message.setSendTime(FIXED_SEND_TIME);
        MessageOptions options = new MessageOptions();
        options.setNeedHistory(true);
        options.setNeedOnlinePush(true);
        options.setNeedUnreadCount(true);
        message.setOptions(options);
        return ProtoMessageMapper.fromProto(ProtoMessageMapper.toProto(message));
    }

    private static Message groupMsg(String id, String groupId, String sender) {
        Message message = new Message();
        message.setServerMsgId(id);
        message.setClientMsgId("client-" + id);
        message.setChatType(ChatType.GROUP);
        message.setSenderId(sender);
        message.setGroupId(groupId);
        message.setContentType(ContentType.TEXT);
        message.setContent(id.getBytes(StandardCharsets.UTF_8));
        message.setSendTime(FIXED_SEND_TIME);
        MessageOptions options = new MessageOptions();
        options.setNeedHistory(true);
        options.setNeedOnlinePush(true);
        options.setNeedUnreadCount(true);
        message.setOptions(options);
        return ProtoMessageMapper.fromProto(ProtoMessageMapper.toProto(message));
    }

    private static final class Fixture {
        final ObjectMapper mapper = new ObjectMapper();
        final QueueAdapter queue = mock(QueueAdapter.class);
        final OnlineDeliveryDispatcher deliveryDispatcher = mock(OnlineDeliveryDispatcher.class);
        final GroupMembershipFacade membership = mock(GroupMembershipFacade.class);
        final ConversationService conversations = mock(ConversationService.class);
        final ConversationStateStore state = mock(ConversationStateStore.class);
        final InMemoryHistoryRepo historyRepo = new InMemoryHistoryRepo(this);
        final GroupFanoutPlanner planner = new GroupFanoutPlanner(200, 50, 524288);
        final List<CommittedRecord> histories = new CopyOnWriteArrayList<>();
        final List<GroupFanoutEvent> fanouts = new CopyOnWriteArrayList<>();
        final List<KeyedMessage<Message>> deliveries = new CopyOnWriteArrayList<>();
        final Map<String, List<Long>> unreadByUserConv = new LinkedHashMap<>();
        final Set<String> deniedGroupSenders = new java.util.LinkedHashSet<>();
        final IngressEventListener listener;
        String failTopic;
        String failKey;
        int deliveryPublishCalls;

        Fixture(boolean crossConversationBatchEnabled) {
            when(membership.checkSendPermissions(anyString(), anyList())).thenAnswer(call -> {
                String groupId = call.getArgument(0);
                List<String> senders = call.getArgument(1);
                GroupMessageSendPermissionResult res = new GroupMessageSendPermissionResult();
                res.setGroupId(groupId);
                res.setGroupType(GroupTypeEnum.NORMAL_GROUP);
                res.setMembershipVersion(7L);
                res.setDecisions(senders.stream()
                        .map(sender -> GroupMessageSendPermissionDecision.of(
                                sender,
                                deniedGroupSenders.contains(groupId + ":" + sender)
                                        ? GroupSendPermissionCode.MEMBER_MUTED
                                        : GroupSendPermissionCode.ALLOWED,
                                0L))
                        .toList());
                return res;
            });
            doAnswer(call -> {
                String topic = call.getArgument(0);
                byte[] payload = call.getArgument(2);
                if (TopicNames.GROUP_FANOUT.equals(topic)) {
                    GroupFanoutEvent event = mapper.readValue(payload, GroupFanoutEvent.class);
                    failIfRequested(topic, event.getConversationId());
                    fanouts.add(event);
                }
                return null;
            }).when(queue).send(anyString(), anyString(), any(byte[].class));
            doAnswer(call -> {
                deliveryPublishCalls++;
                List<Message> batch = call.getArgument(0);
                for (Message msg : batch) {
                    failIfRequested("delivery", msg.getConversationId());
                    deliveries.add(new KeyedMessage<>(msg.getConversationId(), msg));
                }
                return null;
            }).when(deliveryDispatcher).deliverBatch(anyList());
            doAnswer(call -> {
                deliveryPublishCalls++;
                List<Message> batch = call.getArgument(0);
                for (Message msg : batch) {
                    failIfRequested("delivery", msg.getConversationId());
                    deliveries.add(new KeyedMessage<>(msg.getConversationId(), msg));
                }
                return null;
            }).when(deliveryDispatcher).deliverBatchAsync(anyList());
            doAnswer(call -> {
                deliveryPublishCalls++;
                List<Message> templates = call.getArgument(0);
                List<String> memberIds = call.getArgument(1);
                for (Message template : templates) {
                    for (String memberId : memberIds) {
                        Message copy = new Message();
                        copy.setServerMsgId(template.getServerMsgId());
                        copy.setClientMsgId(template.getClientMsgId());
                        copy.setSenderId(template.getSenderId());
                        copy.setGroupId(template.getGroupId());
                        copy.setConversationId(template.getConversationId());
                        copy.setChatType(template.getChatType());
                        copy.setContentType(template.getContentType());
                        copy.setContent(template.getContent());
                        copy.setSeq(template.getSeq());
                        copy.setSendTime(template.getSendTime());
                        copy.setMembershipVersion(template.getMembershipVersion());
                        copy.setGatewayRecvAtMs(template.getGatewayRecvAtMs());
                        copy.setOptions(template.getOptions());
                        copy.setReceiverId(memberId);
                        failIfRequested("delivery", copy.getConversationId());
                        deliveries.add(new KeyedMessage<>(copy.getConversationId(), copy));
                    }
                }
                return null;
            }).when(deliveryDispatcher).deliverGroupBatch(anyList(), anyList());
            doAnswer(call -> {
                List<KeyedMessage<byte[]>> batch = call.getArgument(1);
                for (KeyedMessage<byte[]> entry : batch) {
                    GroupFanoutEvent event = mapper.readValue(entry.payload(), GroupFanoutEvent.class);
                    failIfRequested(TopicNames.GROUP_FANOUT, event.getConversationId());
                    fanouts.add(event);
                }
                return null;
            }).when(queue).sendBatch(eq(TopicNames.GROUP_FANOUT), anyList());

            listener = new IngressEventListener(
                    new IngressPostCommitFanoutCoordinator(
                            new MessageProducer(queue, new ObjectMapper(), deliveryDispatcher, 786432), planner),
                    membership,
                    new DefaultMessagePolicyEngine(),
                    state,
                    historyRepo,
                    crossConversationBatchEnabled);
            ReflectionTestUtils.setField(listener, "conversationService", conversations);
        }

        private void recordUnread(String userId, String convId, List<Long> unread) {
            if (unread == null || unread.isEmpty()) {
                return;
            }
            unreadByUserConv.computeIfAbsent(userId + "|" + convId, ignored -> new ArrayList<>())
                    .addAll(unread);
        }

        private void failIfRequested(String topic, String key) {
            if (topic.equals(failTopic) && key.equals(failKey)) {
                throw new IllegalStateException("Injected publish failure");
            }
        }

        List<String> historyMsgIds() {
            return histories.stream().map(CommittedRecord::serverMsgId).toList();
        }

        List<String> deliveryMsgIds() {
            return deliveries.stream().map(d -> d.payload().getServerMsgId()).toList();
        }

        List<String> fanoutMsgIds() {
            List<String> ids = new ArrayList<>();
            for (GroupFanoutEvent f : fanouts) {
                for (Message m : f.getMessages()) {
                    ids.add(m.getServerMsgId());
                }
            }
            return ids;
        }

        List<Long> unreadSeqsFor(String userId, String convId) {
            return unreadByUserConv.getOrDefault(userId + "|" + convId, List.of());
        }
    }

    private record CommittedRecord(
            String serverMsgId,
            long seq,
            long gatewayRecvAtMs) {
    }

    private static final class InMemoryHistoryRepo extends AbstractInMemoryMessageHistoryRepository {
        private final Fixture fixture;
        private final Map<String, Long> committedSeqById = new LinkedHashMap<>();
        int commitCalls;

        InMemoryHistoryRepo(Fixture fixture) {
            this.fixture = fixture;
        }

        long committedSeq(Message message) {
            return committedSeqById.getOrDefault(message.getServerMsgId(), 0L);
        }

        @Override
        public List<HistoryCommitResult> commitBatch(List<HistoryCommitInput> inputs) {
            commitCalls++;
            for (HistoryCommitInput input : inputs) {
                fixture.failIfRequested("history-commit", input.conversationId());
            }
            validateNoFingerprintConflict(inputs);
            List<HistoryCommitResult> out = new ArrayList<>(inputs.size());
            for (HistoryCommitInput input : inputs) {
                HistoryCommitResult existing = byIdentity.get(input.identity());
                if (existing != null) {
                    out.add(replayCommitResult(input, existing, HistoryCommitStatus.REPLAYED_EXISTING));
                    continue;
                }
                long seq = nextSeq(input.conversationId());
                Message msg = input.message();
                long sendTime = msg.getSendTime() == null ? 0L : msg.getSendTime();
                MessageSlot slot = toSnapshotSlot(msg, seq, input.candidateMembershipVersion());
                HistoryCommitResult committed = new HistoryCommitResult(
                        input.originalIndex(), input.conversationId(), msg.getSenderId(),
                        msg.getClientMsgId(), msg.getServerMsgId(), seq, sendTime,
                        input.candidateMembershipVersion(), input.payloadFingerprint(),
                        HistoryCommitStatus.NEWLY_COMMITTED, slot);
                byIdentity.put(input.identity(), committed);
                committedSeqById.put(committed.serverMsgId(), seq);
                fixture.histories.add(new CommittedRecord(
                        committed.serverMsgId(), seq, msg.getGatewayRecvAtMs()));
                out.add(committed);
            }
            return out;
        }
    }
}
