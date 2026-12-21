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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P0-01 独立业务正确性验收测试，覆盖全部 16 个验收场景（含 500 条满批与跨会话开关对照）。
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

        assertEquals(List.of("A"), f.deliveryMsgIds());
        assertEquals(1000L, f.deliveries.getFirst().payload().getGatewayRecvAtMs());
        assertEquals(List.of("A"), f.historyMsgIds());
        assertEquals(1000L, f.histories.getFirst().gatewayRecvAtMs());
    }

    @Test
    void singleDeliveryPreservesGatewayTimestamp() {
        Fixture f = new Fixture(true);
        Message message = privateMsg("A", "u1", "u2");
        message.setGatewayRecvAtMs(1000L);
        new MessageProducer(f.queue, new ObjectMapper(), 786432).publish("s:u1:u2", message);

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
        new MessageProducer(f.queue, new ObjectMapper(), 786432).publishForTargets(fanout.getMessages(), List.of(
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
        assertEquals(List.of(1L, 2L), f.unreadSeqsFor("u2", "s:u1:u2"));
        f.inbox.assertCompleted(origB, a);
        f.inbox.assertReleased(c);
        assertEquals(0L, f.historyRepo.committedSeq(c));

        f.listener.onMessage(List.of(c));
        assertEquals(3L, c.getSeq());
        assertEquals(List.of("B", "A", "C"), f.historyMsgIds());
        assertEquals(List.of("B", "A", "C"), f.deliveryMsgIds());
        assertEquals(List.of(1L, 2L, 3L), f.unreadSeqsFor("u2", "s:u1:u2"));
        f.inbox.assertCompleted(origB, a, c);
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
        assertEquals(List.of(1L, 2L), f.unreadSeqsFor("u2", "s:u1:u2"));
        f.inbox.assertCompleted(origB, a1);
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
        assertEquals(List.of(1L), f.unreadSeqsFor("u2", "s:u1:u2"));
        f.inbox.assertCompleted(origB, a1);
        f.inbox.assertReleased(c);
        assertEquals(0L, f.historyRepo.committedSeq(c));

        f.listener.onMessage(List.of(c));
        assertEquals(List.of("B", "A", "C"), f.deliveryMsgIds());
        assertEquals(List.of(1L), f.unreadSeqsFor("u6", "s:u5:u6"));
        f.inbox.assertCompleted(origB, a1, c);
    }

    @Test
    void scenario06_completedAAllowsIsolatingConflictBWithoutDuplicateSideEffects() {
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
        assertEquals(List.of("A", "B"), f.historyMsgIds());
        assertEquals(List.of("A", "B"), f.deliveryMsgIds());
        f.inbox.assertCompleted(a, origB);
        f.inbox.assertReleased(c);

        f.listener.onMessage(List.of(c));
        assertEquals(List.of("A", "B", "C"), f.deliveryMsgIds());
        f.inbox.assertCompleted(a, origB, c);
    }

    @Test
    void scenario07_foreignOwnerActiveLeaseOnADoesNotReleaseForeignOwnerAndResolvesBeforeReportingConflictB() {
        Fixture f = new Fixture(true);
        Message origB = privateMsg("B", "u3", "u4");
        f.listener.onMessage(List.of(origB));

        Message a = privateMsg("A", "u1", "u2");
        Message conflictB = privateMsg("B", "u3", "u4", "tampered");
        Message c = privateMsg("C", "u5", "u6");

        // 模拟另一节点持有 A 的活跃租约，首轮返回 IN_PROGRESS，随后另一节点完成 A。
        String foreignOwner = "other-node-owner";
        long now = System.currentTimeMillis();
        f.inbox.claimBatch(
                List.of(new IngressMessageInboxStore.ClaimRequest(
                        inboxKey(a), MessageSendFingerprint.resolvePayloadFingerprint(a))),
                foreignOwner,
                now);
        f.inbox.states.get(inboxKey(a)).leaseUntil = now + 20L;

        AtomicInteger calls = new AtomicInteger();
        doAnswer(invocation -> {
            int n = calls.incrementAndGet();
            if (n == 2) {
                // 另一节点完成 A 之前不得被当前节点的 releaseBatch 误释放。
                assertEquals(foreignOwner, f.inbox.states.get(inboxKey(a)).owner);
                f.inbox.completeBatch(List.of(inboxKey(a)), foreignOwner);
            }
            return invocation.callRealMethod();
        }).when(f.inbox).claimBatch(anyList(), anyString(), anyLong());

        BatchMessageProcessingException ex = assertThrows(
                BatchMessageProcessingException.class,
                () -> f.listener.onMessage(List.of(a, conflictB, c)));

        assertEquals(1, ex.getFailedIndex());
        assertTrue(ex.isNonRetryable());
        assertEquals(2, calls.get());
        f.inbox.assertCompleted(a, origB);
        f.inbox.assertReleased(c);
        assertEquals(0L, f.historyRepo.committedSeq(c));

        f.listener.onMessage(List.of(c));
        f.inbox.assertCompleted(a, origB, c);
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

        f.failTopic = stage.equals("history") ? "history-commit" : TopicNames.DELIVERY;
        f.failKey = "s:u1:u2";

        RuntimeException sysEx = assertThrows(
                IllegalStateException.class,
                () -> f.listener.onMessage(List.of(a, conflictB, c)));

        assertNull(BatchMessageProcessingException.unwrap(sysEx));
        f.inbox.assertReleased(a);
        f.inbox.assertReleased(c);
        assertEquals(stage.equals("delivery") ? 1L : 0L, f.historyRepo.committedSeq(a));
        assertEquals(0L, f.historyRepo.committedSeq(c));
        f.inbox.assertCompleted(origB);

        f.failTopic = null;
        Message replayA = privateMsg("A", "u1", "u2");
        BatchMessageProcessingException conflictEx = assertThrows(
                BatchMessageProcessingException.class,
                () -> f.listener.onMessage(List.of(replayA, conflictB, c)));

        assertEquals(1, conflictEx.getFailedIndex());
        assertTrue(conflictEx.isNonRetryable());
        assertEquals(1L, replayA.getSeq());
        assertEquals(1L, f.historyRepo.committedMaxSeq("s:u1:u2"));
        f.inbox.assertCompleted(origB, replayA);
        f.inbox.assertReleased(c);
        assertEquals(0L, f.historyRepo.committedSeq(c));

        f.listener.onMessage(List.of(c));
        f.inbox.assertCompleted(origB, replayA, c);
    }

    @Test
    void scenario10_completeBatchResponseLostOnABeforeConflictBReturnsSystemExceptionAndReplayIsIdempotent() {
        Fixture f = new Fixture(true);
        Message origB = privateMsg("B", "u3", "u4");
        f.listener.onMessage(List.of(origB));

        Message a = privateMsg("A", "u1", "u2");
        Message conflictB = privateMsg("B", "u3", "u4", "tampered");
        Message c = privateMsg("C", "u5", "u6");

        doAnswer(call -> {
            call.callRealMethod();
            throw new IllegalStateException("Lost completeBatch network response");
        }).when(f.inbox).completeBatch(anyList(), anyString());

        RuntimeException sysEx = assertThrows(
                IllegalStateException.class,
                () -> f.listener.onMessage(List.of(a, conflictB, c)));

        assertNull(BatchMessageProcessingException.unwrap(sysEx));
        // completeBatch 实际上已在 Redis 落地 COMPLETED；catch 中的 releaseBatch 不得破坏 COMPLETED 状态。
        f.inbox.assertCompleted(a, origB);
        f.inbox.assertReleased(c);
        assertEquals(0L, f.historyRepo.committedSeq(c));
        assertEquals(List.of("B", "A"), f.historyMsgIds());
        assertEquals(List.of("B", "A"), f.deliveryMsgIds());

        // 重放整批：A 已确认 COMPLETED 不重复发布，直接精准报告 B(1)。
        doCallRealMethod().when(f.inbox).completeBatch(anyList(), anyString());
        Message replayA = privateMsg("A", "u1", "u2");
        BatchMessageProcessingException conflictEx = assertThrows(
                BatchMessageProcessingException.class,
                () -> f.listener.onMessage(List.of(replayA, conflictB, c)));

        assertEquals(1, conflictEx.getFailedIndex());
        assertTrue(conflictEx.isNonRetryable());
        assertEquals(List.of("B", "A"), f.historyMsgIds());
        assertEquals(List.of("B", "A"), f.deliveryMsgIds());
        f.inbox.assertReleased(c);
        assertEquals(0L, f.historyRepo.committedSeq(c));

        f.listener.onMessage(List.of(c));
        assertEquals(List.of("B", "A", "C"), f.deliveryMsgIds());
        f.inbox.assertCompleted(origB, a, c);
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
        f.inbox.assertCompleted(origConflict, ok1, okGroup);
        f.inbox.assertReleased(denied1);
        f.inbox.assertReleased(okMid);
        f.inbox.assertReleased(denied2);
        // crew-2 位于 denied1(2) 之后，不必多发一次无意义权限查询。
        verify(f.membership, times(1)).checkSendPermissions(eq("crew-1"), anyList());
        verify(f.membership, times(0)).checkSendPermissions(eq("crew-2"), anyList());

        // 从 index 3 继续重放剩余记录：okMid(0) 先完成，再精准报 denied2(1)。
        BatchMessageProcessingException ex2 = assertThrows(
                BatchMessageProcessingException.class,
                () -> f.listener.onMessage(List.of(okMid, denied2, conflictLater, missingId)));
        assertEquals(1, ex2.getFailedIndex());
        f.inbox.assertCompleted(okMid);
        f.inbox.assertReleased(denied2);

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
    @ValueSource(strings = {"partial", "reordered", "nullList", "nullElement"})
    void scenario13_claimBatchContractViolationsThrowSystemExceptionAndReleaseOwnedLeases(String mode) {
        Fixture f = new Fixture(true);
        Message a = privateMsg("A", "u1", "u2");
        Message b = privateMsg("B", "u3", "u4");
        Message missing = privateMsg("bad", "u5", "u6");
        missing.setServerMsgId("");

        doAnswer(call -> {
            @SuppressWarnings("unchecked")
            List<IngressMessageInboxStore.Claim> real =
                    (List<IngressMessageInboxStore.Claim>) call.callRealMethod();
            return switch (mode) {
                case "partial" -> real.subList(0, 1);
                case "reordered" -> {
                    List<IngressMessageInboxStore.Claim> rev = new ArrayList<>(real);
                    Collections.reverse(rev);
                    yield rev;
                }
                case "nullList" -> null;
                case "nullElement" -> Arrays.asList(real.get(0), null);
                default -> real;
            };
        }).when(f.inbox).claimBatch(anyList(), anyString(), anyLong());

        RuntimeException ex = assertThrows(
                IllegalStateException.class,
                () -> f.listener.onMessage(List.of(a, b, missing)));

        assertNull(BatchMessageProcessingException.unwrap(ex));
        f.inbox.assertReleased(a);
        f.inbox.assertReleased(b);
        assertTrue(f.histories.isEmpty());
        assertTrue(f.deliveries.isEmpty());
    }

    @Test
    void scenario14_releaseBatchFailurePropagatesSystemExceptionWithSuppressedAndNeverEmitsIndex() {
        // 1. 冲突后释放尾项租约时 releaseBatch 抛同一异常实例 -> 必须升级为系统异常，不可产生可提交下标 1，
        //    不可对已尝试释放的尾项重复调用 releaseBatch，且不得触发 Self-suppression not permitted。
        Fixture f1 = new Fixture(true);
        Message origB = privateMsg("B", "u3", "u4");
        f1.listener.onMessage(List.of(origB));
        Message a = privateMsg("A", "u1", "u2");
        Message conflictB = privateMsg("B", "u3", "u4", "changed");
        Message c = privateMsg("C", "u5", "u6");

        List<List<String>> releaseCalls = new ArrayList<>();
        IllegalStateException sharedReleaseError = new IllegalStateException("redis release timeout");
        doAnswer(inv -> {
            @SuppressWarnings("unchecked")
            List<String> keys = List.copyOf((List<String>) inv.getArgument(0));
            releaseCalls.add(keys);
            throw sharedReleaseError;
        }).when(f1.inbox).releaseBatch(anyList(), anyString());

        RuntimeException ex1 = assertThrows(
                IllegalStateException.class,
                () -> f1.listener.onMessage(List.of(a, conflictB, c)));

        assertSame(sharedReleaseError, ex1);
        assertNull(BatchMessageProcessingException.unwrap(ex1));
        assertEquals(0, ex1.getSuppressed().length);
        assertEquals(List.of("B"), f1.historyMsgIds());
        assertEquals(2, releaseCalls.size());
        assertEquals(List.of(inboxKey(c)), releaseCalls.get(0));
        assertEquals(List.of(inboxKey(a)), releaseCalls.get(1));

        // 2. 前序发布失败且清理 releaseBatch 同时失败 -> 保留原发布异常，清理异常挂在 suppressed。
        Fixture f2 = new Fixture(true);
        f2.failTopic = "history-commit";
        f2.failKey = "s:u1:u2";
        IllegalStateException cleanupFail = new IllegalStateException("cleanup down");
        doThrow(cleanupFail).when(f2.inbox).releaseBatch(anyList(), anyString());

        IllegalStateException ex2 = assertThrows(
                IllegalStateException.class,
                () -> f2.listener.onMessage(List.of(privateMsg("X", "u1", "u2"))));

        assertEquals("Injected publish failure", ex2.getMessage());
        assertArrayEquals(new Throwable[]{cleanupFail}, ex2.getSuppressed());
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
                f.inbox.assertCompleted(batch.get(i));
            }
            for (int i = conflictIdx + 1; i < 500; i++) {
                f.inbox.assertReleased(batch.get(i));
                assertEquals(0L, f.historyRepo.committedSeq(batch.get(i)));
            }

            // 重放剩余尾批 [conflictIdx + 1, 500)
            if (conflictIdx + 1 < 500) {
                f.listener.onMessage(batch.subList(conflictIdx + 1, 500));
            }
            assertEquals(500, f.deliveryMsgIds().size());
            for (int i = 0; i < 500; i++) {
                if (i != conflictIdx) {
                    f.inbox.assertCompleted(batch.get(i));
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
            int lastClaimCalls = 0;
            int lastCommitCalls = 0;
            int lastCompleteCalls = 0;
            int lastDeliverySendBatch = 0;
            for (int it = 0; it < iterations; it++) {
                Fixture f = new Fixture(true);
                List<Message> batch = buildPrivateBatch(size, "b" + it);
                long start = System.nanoTime();
                f.listener.onMessage(batch);
                totalNanos += System.nanoTime() - start;
                assertEquals(size, f.deliveries.size());
                lastClaimCalls = f.inbox.claimCalls;
                lastCommitCalls = f.historyRepo.commitCalls;
                lastCompleteCalls = f.inbox.completeCalls;
                lastDeliverySendBatch = f.deliveryPublishCalls;
            }
            double avgMs = (totalNanos / (double) iterations) / 1_000_000.0;
            System.out.printf(
                    "P0-01_BENCH batchSize=%d avgMs=%.3f claimCalls=%d commitCalls=%d completeCalls=%d "
                            + "deliveryCalls=%d%n",
                    size, avgMs, lastClaimCalls, lastCommitCalls, lastCompleteCalls,
                    lastDeliverySendBatch);
            assertEquals(1, lastClaimCalls);
            assertEquals(1, lastCommitCalls);
            assertEquals(1, lastCompleteCalls);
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
        final InMemoryHistoryRepo historyRepo = new InMemoryHistoryRepo(this);
        final StrictStatefulInbox inbox = spy(new StrictStatefulInbox());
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
                String userId = call.getArgument(0);
                String convId = call.getArgument(1);
                @SuppressWarnings("unchecked")
                List<Long> unread = call.getArgument(4);
                recordUnread(userId, convId, unread);
                return null;
            }).when(state).advanceUserMaxSeq(anyString(), anyString(), anyLong(), anyLong(), anyList());
            doAnswer(call -> {
                @SuppressWarnings("unchecked")
                List<ConversationStateStore.UserMaxSeqAdvance> advances = call.getArgument(0);
                for (ConversationStateStore.UserMaxSeqAdvance adv : advances) {
                    recordUnread(adv.userId(), adv.conversationId(), adv.unreadSeqs());
                }
                return null;
            }).when(state).advanceUserMaxSeqBatch(anyList());
            doAnswer(call -> {
                String topic = call.getArgument(0);
                byte[] payload = call.getArgument(2);
                if (TopicNames.DELIVERY.equals(topic)) {
                    String key = call.getArgument(1);
                    failIfRequested(topic, key);
                    deliveries.add(new KeyedMessage<>(key,
                            QueueMessageMapper.parse(payload)));
                } else if (TopicNames.GROUP_FANOUT.equals(topic)) {
                    GroupFanoutEvent event = mapper.readValue(payload, GroupFanoutEvent.class);
                    failIfRequested(topic, event.getConversationId());
                    fanouts.add(event);
                }
                return null;
            }).when(queue).send(anyString(), anyString(), any(byte[].class));
            doAnswer(call -> {
                deliveryPublishCalls++;
                List<KeyedMessage<byte[]>> batch = call.getArgument(1);
                for (KeyedMessage<byte[]> entry : batch) {
                    failIfRequested(TopicNames.DELIVERY, entry.key());
                    deliveries.add(new KeyedMessage<>(entry.key(),
                            QueueMessageMapper.parse(entry.payload())));
                }
                return null;
            }).when(queue).sendBatch(eq(TopicNames.DELIVERY), anyList());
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
                            new MessageProducer(queue, new ObjectMapper(), 786432), planner),
                    membership,
                    new DefaultMessagePolicyEngine(),
                    state,
                    writer,
                    inbox,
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

    private record CommittedRecord(String serverMsgId, long seq, long gatewayRecvAtMs) {
    }

    private static final class InMemoryHistoryRepo implements MessageHistoryRepository {
        private final Fixture fixture;
        private final Map<ClientMessageIdentity, HistoryCommitResult> byIdentity = new LinkedHashMap<>();
        private final Map<String, Long> committedSeqById = new LinkedHashMap<>();
        private final Map<String, AtomicLong> maxSeqByConv = new LinkedHashMap<>();
        int commitCalls;

        InMemoryHistoryRepo(Fixture fixture) {
            this.fixture = fixture;
        }

        long committedSeq(Message message) {
            return committedSeqById.getOrDefault(message.getServerMsgId(), 0L);
        }

        long committedMaxSeq(String convId) {
            AtomicLong max = maxSeqByConv.get(convId);
            return max == null ? 0L : max.get();
        }

        @Override
        public List<HistoryCommitResult> commitBatch(List<HistoryCommitInput> inputs) {
            commitCalls++;
            for (HistoryCommitInput input : inputs) {
                fixture.failIfRequested("history-commit", input.conversationId());
                HistoryCommitResult existing = byIdentity.get(input.identity());
                if (existing != null && !Objects.equals(existing.payloadFingerprint(), input.payloadFingerprint())) {
                    throw new HistoryIdentityConflictException(
                            input.originalIndex(), "Conflicting payloadFingerprint");
                }
            }
            List<HistoryCommitResult> out = new ArrayList<>(inputs.size());
            for (HistoryCommitInput input : inputs) {
                HistoryCommitResult existing = byIdentity.get(input.identity());
                if (existing != null) {
                    out.add(new HistoryCommitResult(
                            input.originalIndex(), existing.conversationId(), existing.senderId(),
                            existing.clientMsgId(), existing.serverMsgId(), existing.seq(),
                            existing.sendTime(), existing.membershipVersion(), existing.payloadFingerprint(),
                            HistoryCommitStatus.REPLAYED_EXISTING, existing.snapshot()));
                    continue;
                }
                long seq = maxSeqByConv.computeIfAbsent(input.conversationId(), ignored -> new AtomicLong(0L))
                        .incrementAndGet();
                Message msg = input.message();
                long sendTime = msg.getSendTime() == null ? 0L : msg.getSendTime();
                MessageSlot slot = new MessageSlot();
                slot.setSeq(seq);
                slot.setServerMsgId(msg.getServerMsgId());
                slot.setClientMsgId(msg.getClientMsgId());
                slot.setSenderId(msg.getSenderId());
                slot.setReceiverId(msg.getReceiverId());
                slot.setGroupId(msg.getGroupId());
                slot.setSessionType(msg.getChatType() == null ? null : msg.getChatType().getCode());
                slot.setContentType(msg.getContentType() == null ? null : msg.getContentType().getCode());
                slot.setContent(msg.getContent());
                slot.setSendTime(sendTime);
                slot.setMembershipVersion(input.candidateMembershipVersion());
                slot.setOptions(msg.getOptions());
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

        @Override public List<MessageSlot> findRecentMessages(String conversationId, int limit) { return List.of(); }
        @Override public MessageRangeSlice findMessagesBySeqRange(String conversationId, long beginSeq, long endSeq, int limit) {
            return new MessageRangeSlice(List.of(), endSeq, true, 0);
        }
        @Override public MessageSlot findSlot(String conversationId, long seq) { return null; }
        @Override public AttachmentMetadata findAttachmentMetadata(String attachmentId) { return null; }
        @Override public List<MessageMutation> findRevokedMutations(List<String> serverMsgIds) { return List.of(); }
        @Override public MessageIdMapping findMappingByServerMessageId(String serverMsgId) { return null; }
        @Override public MessageMutation findMutationById(String mutationId) { return null; }
        @Override public MessageMutation upsertMutation(MessageMutation mutation) { return mutation; }
        @Override public List<MessageMutation> findMutationsAfter(String conversationId, Instant afterCreatedAt, String afterMutationId, int limit) {
            return List.of();
        }
    }

    private static class StrictStatefulInbox implements IngressMessageInboxStore {
        final Map<String, State> states = new LinkedHashMap<>();
        int claimCalls;
        int completeCalls;
        int releaseCalls;

        @Override
        public List<Claim> claimBatch(List<ClaimRequest> requests, String owner, long now) {
            claimCalls++;
            List<Claim> claims = new ArrayList<>(requests.size());
            for (ClaimRequest request : requests) {
                State state = states.computeIfAbsent(
                        request.key(), ignored -> new State(request.payloadFingerprint()));
                ClaimStatus status;
                if (!state.fingerprint.equals(request.payloadFingerprint())) {
                    status = ClaimStatus.CONFLICT;
                } else if (state.completed) {
                    status = ClaimStatus.COMPLETED;
                } else if (state.owner != null && !owner.equals(state.owner) && state.leaseUntil > now) {
                    status = ClaimStatus.IN_PROGRESS;
                } else {
                    state.owner = owner;
                    state.leaseUntil = now + 30_000L;
                    status = ClaimStatus.ACQUIRED;
                }
                claims.add(new Claim(request.key(), status, state.leaseUntil));
            }
            return claims;
        }

        @Override
        public void completeBatch(List<String> keys, String owner) {
            completeCalls++;
            for (String key : keys) {
                State state = requireOwned(key, owner);
                state.completed = true;
                state.owner = null;
                state.leaseUntil = 0L;
            }
        }

        @Override
        public void releaseBatch(List<String> keys, String owner) {
            releaseCalls++;
            for (String key : keys) {
                State state = states.get(key);
                if (state != null && !state.completed && owner.equals(state.owner)) {
                    state.owner = null;
                    state.leaseUntil = 0L;
                }
            }
        }

        State requireOwned(String key, String owner) {
            State state = states.get(key);
            assertNotNull(state);
            assertFalse(state.completed);
            assertEquals(owner, state.owner);
            return state;
        }

        void assertCompleted(Message... messages) {
            for (Message message : messages) {
                State state = states.get(inboxKey(message));
                assertNotNull(state);
                assertTrue(state.completed);
                assertNull(state.owner);
            }
        }

        void assertReleased(Message message) {
            State state = states.get(inboxKey(message));
            assertNotNull(state);
            assertFalse(state.completed);
            assertNull(state.owner);
        }

        static final class State {
            final String fingerprint;
            String owner;
            long leaseUntil;
            boolean completed;

            State(String fingerprint) {
                this.fingerprint = fingerprint;
            }
        }
    }
}
