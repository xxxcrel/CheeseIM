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
import com.cheeseocean.im.common.api.group.GroupFanoutReceivePermissionResult;
import com.cheeseocean.im.common.api.group.GroupMemberPage;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionDecision;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionResult;
import com.cheeseocean.im.common.api.protocol.ProtoMessageMapper;
import com.cheeseocean.im.common.api.protocol.QueueMessageMapper;
import com.cheeseocean.im.common.core.constants.TopicNames;
import com.cheeseocean.im.common.core.history.HistoryCommitInput;
import com.cheeseocean.im.common.core.history.HistoryCommitResult;
import com.cheeseocean.im.common.core.history.HistoryCommitStatus;
import com.cheeseocean.im.common.core.queue.BatchMessageProcessingException;
import com.cheeseocean.im.common.core.queue.KeyedMessage;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.common.core.util.ConversationIdUtil;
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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 验证真实事件编码与历史库 {@code commitBatch} 唯一裁决下的序列稳定性与故障恢复边界。
 *
 * @author xxxcrel
 */
class IngressCanonicalBatchTest {

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void privateAndNotificationSharingProductionKeyKeepTheirOwnHistoryAndDelivery(boolean reverse) {
        Fixture f = new Fixture();
        Message chat = message("chat", ChatType.PRIVATE, "A", "B", false);
        Message notification = message("notification", ChatType.NOTIFICATION, "A", "B", true);
        assertEquals(queueKey(chat), queueKey(notification));

        f.listener.onMessage(ordered(reverse, chat, notification));

        assertEquals(Map.of("chat", "s:A:B", "notification", "n:B"), f.historyOwners());
        assertEquals(Map.of("chat", "s:A:B", "notification", "n:B"), f.deliveryOwners());
        assertEquals(1L, chat.getSeq());
        assertEquals(1L, notification.getSeq());
        EnsureSingleConversationRequest expectedEnsure = new EnsureSingleConversationRequest();
        expectedEnsure.setSenderId("A");
        expectedEnsure.setReceiverId("B");
        expectedEnsure.setConversationId("s:A:B");
        expectedEnsure.setConversationType(ChatType.PRIVATE.getCode());
        expectedEnsure.setTriggerSeq(1L);
        verify(f.conversations).ensureSingleChatConversations(List.of(expectedEnsure));
        verify(f.state).setConversationMaxSeq("s:A:B", 1L);

        f.listener.onMessage(ordered(!reverse,
                message("chat", ChatType.PRIVATE, "A", "B", false),
                message("notification", ChatType.NOTIFICATION, "A", "B", true)));
        assertEquals(1L, f.historyRepo.committedMaxSeq("s:A:B"));
        assertEquals(1L, f.historyRepo.committedMaxSeq("n:B"));
        assertEquals(2, f.histories.size());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void oppositeDirectionNotificationsUseReceiverInboxRegardlessOfFirstMessage(boolean reverse) {
        Fixture f = new Fixture();
        Message toB = message("to-B", ChatType.NOTIFICATION, "A", "B", true);
        Message toA = message("to-A", ChatType.NOTIFICATION, "B", "A", true);
        assertEquals(queueKey(toB), queueKey(toA));

        f.listener.onMessage(ordered(reverse, toB, toA));

        assertEquals(Map.of("to-B", "n:B", "to-A", "n:A"), f.historyOwners());
        assertEquals(f.historyOwners(), f.deliveryOwners());
        assertEquals(1L, toA.getSeq());
        assertEquals(1L, toB.getSeq());
        verifyNoInteractions(f.conversations, f.state);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void groupAndFlaggedGroupNotificationKeepSeparateHistoryFanoutAndMemberState(boolean reverse) {
        Fixture f = new Fixture();
        Message chat = message("group-chat", ChatType.GROUP, "A", null, false);
        Message notification = message("group-notification", ChatType.GROUP, "A", null, true);
        assertEquals(queueKey(chat), queueKey(notification));

        f.listener.onMessage(ordered(reverse, chat, notification));

        Map<String, String> expected = Map.of("group-chat", "g:crew", "group-notification", "ng:crew");
        assertEquals(expected, f.historyOwners());
        assertEquals(expected, f.fanoutOwners());
        assertEquals(2, f.fanouts.size());
        assertTrue(f.fanouts.stream().allMatch(event -> event.getMembershipVersion() == 7L));
        verify(f.membership).checkSendPermissions("crew", List.of("A"));
        verify(f.membership, never()).loadGroupMembers(anyString());

        // 消费实际 JSON fanout 事件，核对成员 delivery key 保持兼容且状态归属不再被写死为 g:。
        GroupMemberPage page = new GroupMemberPage();
        page.setUserIds(List.of("A", "B"));
        when(f.membership.loadGroupMembersPage(eq("crew"), eq(7L), anyLong(), anyString(), anyString(), anyInt()))
                .thenReturn(page);
        MessageProducer spyProducer = org.mockito.Mockito.spy(new MessageProducer(f.queue, f.mapper, f.deliveryDispatcher, 786432));
        GroupFanoutEventListener worker = new GroupFanoutEventListener(
                f.mapper, f.membership, f.planner, spyProducer, f.state, 200);
        f.fanouts.forEach(worker::handle);
        verify(spyProducer, times(2)).publishForTargets(anyList(), anyList());
        assertEquals(4, f.deliveries.size());
        assertTrue(f.deliveries.stream().allMatch(delivery ->
                "crew".equals(delivery.payload().getGroupId())
                        && ("A".equals(delivery.payload().getReceiverId()) || "B".equals(delivery.payload().getReceiverId()))));
        assertEquals(List.of(1L, 1L, 1L, 1L), f.deliveries.stream().map(delivery -> delivery.payload().getSeq()).toList());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void sameCanonicalInboxKeepsExecutionSemanticsAndInterleavedSequenceOrder(boolean reverse) {
        Fixture f = new Fixture();
        Message flaggedPrivate = message("flagged-private", ChatType.PRIVATE, "A", "B", true);
        Message pureNotification = message("pure-notification", ChatType.NOTIFICATION, "A", "B", false);
        Message laterFlaggedPrivate = message("later-private", ChatType.PRIVATE, "A", "B", true);

        f.listener.onMessage(ordered(reverse, flaggedPrivate, pureNotification, laterFlaggedPrivate));

        assertEquals(Map.of("flagged-private", "n:B", "pure-notification", "n:B", "later-private", "n:B"), f.historyOwners());
        assertEquals(List.of(1L, 2L, 3L), f.deliveries.stream().map(delivery -> delivery.payload().getSeq()).toList());
        // 保留已有 options.notification 对状态更新的分流，不由首条 PRIVATE 决定纯 NOTIFICATION 的语义。
        verify(f.state, times(1)).setConversationMaxSeq(eq("n:B"), anyLong());
        verifyNoInteractions(f.conversations);
    }

    @Test
    void partiallyAppendedDeliveryBatchReplaysInStableSequenceOrder() {
        Fixture f = new Fixture();
        Message first = message("first", ChatType.PRIVATE, "A", "B", false);
        Message second = message("second", ChatType.PRIVATE, "A", "B", false);
        f.failTopic = "delivery";
        f.failKey = "s:A:B";
        f.failAfterMatching = 1;

        assertThrows(IllegalStateException.class, () -> f.listener.onMessage(List.of(first, second)));

        assertEquals(1, f.deliveries.size());
        assertEquals(1L, f.historyRepo.committedSeq(first));
        assertEquals(2L, f.historyRepo.committedSeq(second));
        f.failTopic = null;
        f.listener.onMessage(List.of(
                message("second", ChatType.PRIVATE, "A", "B", false),
                message("first", ChatType.PRIVATE, "A", "B", false)));

        assertEquals(List.of(1L, 1L, 2L), f.deliveries.stream().map(delivery -> delivery.payload().getSeq()).toList());
        assertEquals(2L, f.historyRepo.committedMaxSeq("s:A:B"));
        verify(f.state, times(2)).setConversationMaxSeq("s:A:B", 2L);
    }

    @Test
    void lostCommitResponseRetainsStableSeqOnReplay() {
        Fixture f = new Fixture();
        Message message = message("chat", ChatType.PRIVATE, "A", "B", false);
        doAnswer(call -> {
            call.callRealMethod();
            throw new IllegalStateException("Lost commit response");
        }).when(f.historyRepo).commitBatch(anyList());

        assertThrows(IllegalStateException.class, () -> f.listener.onMessage(List.of(message)));

        assertEquals(1L, f.historyRepo.committedSeq(message));
        assertEquals(0, f.publications);
        doCallRealMethod().when(f.historyRepo).commitBatch(anyList());

        f.listener.onMessage(List.of(message("chat", ChatType.PRIVATE, "A", "B", false)));

        assertEquals(1L, f.historyRepo.committedMaxSeq("s:A:B"));
        assertEquals(1, f.deliveries.size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"history", "delivery"})
    void laterCanonicalGroupFailureCompletesEarlierGroupAndReplaysWithStableSeq(String failure) {
        Fixture f = new Fixture();
        Message chat = message("chat", ChatType.PRIVATE, "A", "B", false);
        Message notification = message("notification", ChatType.NOTIFICATION, "A", "B", true);
        Message unvisited = message("unvisited", ChatType.NOTIFICATION, "B", "A", true);
        f.failTopic = failure.equals("history") ? "history-commit" : "delivery";
        f.failKey = "n:B";

        assertThrows(IllegalStateException.class, () -> f.listener.onMessage(List.of(chat, notification, unvisited)));

        assertEquals(1L, f.historyRepo.committedSeq(chat));
        assertEquals(failure.equals("delivery") ? 1L : 0L, f.historyRepo.committedSeq(notification));
        assertEquals(0L, f.historyRepo.committedSeq(unvisited));
        assertEquals(1, f.histories.stream().filter(event -> event.conversationId().equals("s:A:B")).count());
        f.failTopic = null;
        // 重建 wire 消息，不能依赖上次调用给 Java 对象填入的 seq。
        Message replay = message("notification", ChatType.NOTIFICATION, "A", "B", true);
        Message replayChat = message("chat", ChatType.PRIVATE, "A", "B", false);
        f.listener.onMessage(List.of(unvisited, replay, replayChat));

        assertEquals(1L, replay.getSeq());
        assertEquals(1L, unvisited.getSeq());
        assertEquals(1L, replayChat.getSeq());
        assertEquals(Map.of("chat", "s:A:B", "notification", "n:B", "unvisited", "n:A"), f.deliveryOwners());
        assertEquals(1L, f.historyRepo.committedMaxSeq("n:B"));
        assertEquals(1L, f.historyRepo.committedMaxSeq("s:A:B"));
        assertEquals(1L, f.historyRepo.committedMaxSeq("n:A"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void partialFanoutChunksReuseSeqAndJobIdentityOnReplay(boolean reverse) {
        Fixture f = new Fixture();
        Message chat = message("group-chat", ChatType.GROUP, "A", null, false);
        Message notice1 = message("notice-1", ChatType.GROUP, "A", null, true);
        Message notice2 = message("notice-2", ChatType.GROUP, "A", null, true);
        f.failTopic = TopicNames.GROUP_FANOUT;
        f.failKey = "ng:crew";
        f.failAfterMatching = 1;

        List<Message> batch = reverse ? List.of(notice1, notice2, chat) : List.of(chat, notice1, notice2);
        assertThrows(IllegalStateException.class, () -> f.listener.onMessage(batch));

        if (reverse) {
            assertEquals(0L, f.historyRepo.committedSeq(chat));
        } else {
            assertEquals(1L, f.historyRepo.committedSeq(chat));
        }
        assertEquals(1L, f.historyRepo.committedSeq(notice1));
        assertEquals(2L, f.historyRepo.committedSeq(notice2));
        GroupFanoutEvent acknowledged = f.fanouts.stream().filter(event -> event.getConversationId().equals("ng:crew")).findFirst().orElseThrow();
        f.failTopic = null;
        f.listener.onMessage(List.of(
                message("notice-2", ChatType.GROUP, "A", null, true),
                message("notice-1", ChatType.GROUP, "A", null, true),
                message("group-chat", ChatType.GROUP, "A", null, false)));

        assertEquals(2L, f.historyRepo.committedMaxSeq("ng:crew"));
        assertEquals(1L, f.historyRepo.committedMaxSeq("g:crew"));
        assertEquals(2, f.fanouts.stream().filter(event -> event.getJobId().equals(acknowledged.getJobId())).count());
        assertEquals(Map.of("group-chat", "g:crew", "notice-1", "ng:crew", "notice-2", "ng:crew"), f.fanoutOwners());
    }

    @Test
    void filteringAndNoSideEffectMessagesSkipHistoryCommit() {
        Fixture f = new Fixture();
        Message silent = message("silent", ChatType.NOTIFICATION, "A", "B", true);
        silent.getOptions().setNeedHistory(false);
        silent.getOptions().setNeedOnlinePush(false);
        Message transientNotice = message("transient", ChatType.NOTIFICATION, "B", "A", true);
        transientNotice.getOptions().setNeedHistory(false);

        f.listener.onMessage(Arrays.asList(null, silent, transientNotice));

        assertTrue(f.histories.isEmpty());
        verifyNoInteractions(f.historyRepo);
        assertEquals(Map.of("transient", "n:A"), f.deliveryOwners());
    }

    @Test
    void precedingHealthyRecordCompletesBeforeConflictIndexAndTrailingSiblingReplays() {
        Fixture f = new Fixture();
        Message original = message("notification", ChatType.NOTIFICATION, "A", "B", true);
        f.listener.onMessage(List.of(original));
        Message sibling = message("sibling", ChatType.PRIVATE, "A", "B", false);
        Message conflicting = message("notification", ChatType.NOTIFICATION, "A", "B", true);
        conflicting.setContent("changed".getBytes());
        Message trailing = message("trailing", ChatType.PRIVATE, "C", "D", false);

        BatchMessageProcessingException failure = assertThrows(
                BatchMessageProcessingException.class,
                () -> f.listener.onMessage(List.of(sibling, conflicting, trailing)));

        assertEquals(1, failure.getFailedIndex());
        assertTrue(failure.isNonRetryable());
        assertEquals(Map.of("notification", "n:B", "sibling", "s:A:B"), f.historyOwners());
        assertEquals(Map.of("notification", "n:B", "sibling", "s:A:B"), f.deliveryOwners());
        assertEquals(1L, sibling.getSeq());
        assertEquals(0L, f.historyRepo.committedSeq(trailing));

        f.listener.onMessage(List.of(trailing));
        assertEquals(Map.of("notification", "n:B", "sibling", "s:A:B", "trailing", "s:C:D"), f.historyOwners());
        assertEquals(Map.of("notification", "n:B", "sibling", "s:A:B", "trailing", "s:C:D"), f.deliveryOwners());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void nullAndDuplicateMessagePreserveOriginalConflictIndex(boolean sameJavaInstance) {
        Fixture f = new Fixture();
        Message originalB = message("msg-b", ChatType.NOTIFICATION, "A", "B", true);
        f.listener.onMessage(List.of(originalB));

        Message msgA = message("msg-a", ChatType.PRIVATE, "A", "B", false);
        Message duplicateA = sameJavaInstance ? msgA : message("msg-a", ChatType.PRIVATE, "A", "B", false);
        Message conflictingB = message("msg-b", ChatType.NOTIFICATION, "A", "B", true);
        conflictingB.setContent("tampered-b".getBytes());
        Message msgC = message("msg-c", ChatType.PRIVATE, "C", "D", false);

        List<Message> batch = Arrays.asList(null, msgA, duplicateA, conflictingB, msgC);
        BatchMessageProcessingException failure = assertThrows(
                BatchMessageProcessingException.class,
                () -> f.listener.onMessage(batch));

        assertEquals(3, failure.getFailedIndex());
        assertTrue(failure.isNonRetryable());
        assertEquals(Map.of("msg-b", "n:B", "msg-a", "s:A:B"), f.historyOwners());
        assertEquals(Map.of("msg-b", "n:B", "msg-a", "s:A:B"), f.deliveryOwners());
        assertEquals(1L, f.deliveries.stream()
                .filter(d -> "msg-a".equals(d.payload().getServerMsgId()))
                .count());
        assertEquals(0L, f.historyRepo.committedSeq(msgC));

        f.listener.onMessage(List.of(msgC));
        assertEquals(Map.of("msg-b", "n:B", "msg-a", "s:A:B", "msg-c", "s:C:D"), f.historyOwners());
        assertEquals(Map.of("msg-b", "n:B", "msg-a", "s:A:B", "msg-c", "s:C:D"), f.deliveryOwners());
    }

    @Test
    void repeatedSameJavaObjectFailingReportsFirstOriginalIndexAcrossPhases() {
        // 1. 群权限拒绝：同一 Java 对象连续出现两次时，必须报告首次下标 1，而不是被覆盖的 2。
        Fixture permFixture = new Fixture();
        when(permFixture.membership.checkSendPermissions(eq("crew"), anyList())).thenAnswer(call -> {
            GroupMessageSendPermissionResult result = new GroupMessageSendPermissionResult();
            result.setGroupId("crew");
            result.setGroupType(GroupTypeEnum.NORMAL_GROUP);
            result.setMembershipVersion(7L);
            List<String> senders = call.getArgument(1);
            result.setDecisions(senders.stream()
                    .map(sender -> GroupMessageSendPermissionDecision.of(
                            sender,
                            "muted".equals(sender)
                                    ? GroupSendPermissionCode.MEMBER_MUTED
                                    : GroupSendPermissionCode.ALLOWED,
                            0L))
                    .toList());
            return result;
        });
        Message healthy = message("healthy", ChatType.PRIVATE, "A", "B", false);
        Message deniedSameObj = message("denied-group", ChatType.GROUP, "muted", null, false);
        Message trailing = message("after-denied", ChatType.PRIVATE, "C", "D", false);

        BatchMessageProcessingException permFailure = assertThrows(
                BatchMessageProcessingException.class,
                () -> permFixture.listener.onMessage(List.of(healthy, deniedSameObj, deniedSameObj, trailing)));

        assertEquals(1, permFailure.getFailedIndex());
        assertTrue(permFailure.isNonRetryable());
        assertEquals(Map.of("healthy", "s:A:B"), permFixture.historyOwners());
        assertEquals(Map.of("healthy", "s:A:B"), permFixture.deliveryOwners());
        assertEquals(0L, permFixture.historyRepo.committedSeq(deniedSameObj));
        assertEquals(0L, permFixture.historyRepo.committedSeq(trailing));
        verify(permFixture.membership, times(1)).checkSendPermissions(eq("crew"), anyList());

        // 2. 缺失 serverMsgId：同一 Java 对象在 0 和 1 重复出现时，必须报告 0。
        Fixture invalidFixture = new Fixture();
        Message missingIdSameObj = message("temp-id", ChatType.PRIVATE, "A", "B", false);
        missingIdSameObj.setServerMsgId(" ");
        BatchMessageProcessingException invalidFailure = assertThrows(
                BatchMessageProcessingException.class,
                () -> invalidFixture.listener.onMessage(List.of(missingIdSameObj, missingIdSameObj)));

        assertEquals(0, invalidFailure.getFailedIndex());
        assertTrue(invalidFailure.isNonRetryable());
        assertEquals(0, invalidFixture.publications);

        // 3. 历史冲突：同一 Java 对象在 1 和 2 重复出现时，必须先完成前序 0 并报告 1。
        Fixture conflictFixture = new Fixture();
        Message orig = message("dup-conflict", ChatType.NOTIFICATION, "A", "B", true);
        conflictFixture.listener.onMessage(List.of(orig));
        Message prefix = message("prefix-ok", ChatType.PRIVATE, "A", "B", false);
        Message conflictSameObj = message("dup-conflict", ChatType.NOTIFICATION, "A", "B", true);
        conflictSameObj.setContent("conflict-body".getBytes());

        BatchMessageProcessingException conflictFailure = assertThrows(
                BatchMessageProcessingException.class,
                () -> conflictFixture.listener.onMessage(List.of(prefix, conflictSameObj, conflictSameObj)));

        assertEquals(1, conflictFailure.getFailedIndex());
        assertTrue(conflictFailure.isNonRetryable());
        assertEquals(Map.of("dup-conflict", "n:B", "prefix-ok", "s:A:B"), conflictFixture.deliveryOwners());
    }

    @Test
    void earlierDeterministicFailureTakesPrecedenceWithoutRecursiveReSlicing() {
        // 1. 群权限拒绝(1) 早于历史冲突(2) 与批内缺失 serverMsgId(3)
        Fixture f1 = new Fixture();
        Message orig = message("conflict-later", ChatType.NOTIFICATION, "A", "B", true);
        f1.listener.onMessage(List.of(orig));
        when(f1.membership.checkSendPermissions(eq("crew"), anyList())).thenAnswer(call -> {
            GroupMessageSendPermissionResult result = new GroupMessageSendPermissionResult();
            result.setGroupId("crew");
            result.setGroupType(GroupTypeEnum.NORMAL_GROUP);
            result.setMembershipVersion(7L);
            List<String> senders = call.getArgument(1);
            result.setDecisions(senders.stream()
                    .map(sender -> GroupMessageSendPermissionDecision.of(
                            sender,
                            "kicked".equals(sender)
                                    ? GroupSendPermissionCode.NOT_MEMBER
                                    : GroupSendPermissionCode.ALLOWED,
                            0L))
                    .toList());
            return result;
        });

        Message msgA = message("msg-a", ChatType.PRIVATE, "A", "B", false);
        Message deniedGroup = message("msg-g", ChatType.GROUP, "kicked", null, false);
        Message conflictLater = message("conflict-later", ChatType.NOTIFICATION, "A", "B", true);
        conflictLater.setContent("different".getBytes());
        Message missingId = message("missing-id", ChatType.PRIVATE, "C", "D", false);
        missingId.setServerMsgId("");

        BatchMessageProcessingException failure1 = assertThrows(
                BatchMessageProcessingException.class,
                () -> f1.listener.onMessage(List.of(msgA, deniedGroup, conflictLater, missingId)));

        assertEquals(1, failure1.getFailedIndex());
        assertTrue(failure1.isNonRetryable());
        assertEquals(1L, f1.historyRepo.committedSeq(msgA));
        assertEquals(0L, f1.historyRepo.committedSeq(deniedGroup));
        assertEquals(Map.of("conflict-later", "n:B", "msg-a", "s:A:B"), f1.historyOwners());
        assertTrue(f1.fanouts.isEmpty());
        verify(f1.membership, times(1)).checkSendPermissions(eq("crew"), anyList());

        // 2. 历史冲突(0) 早于缺失 serverMsgId(2)，健康中项(1) 不得提前发布
        Fixture f2 = new Fixture();
        Message origFirst = message("first-id", ChatType.NOTIFICATION, "A", "B", true);
        f2.listener.onMessage(List.of(origFirst));
        Message conflictFirst = message("first-id", ChatType.NOTIFICATION, "A", "B", true);
        conflictFirst.setContent("modified-first".getBytes());
        Message middleHealthy = message("middle-ok", ChatType.PRIVATE, "A", "B", false);
        Message badLater = message("bad-later", ChatType.PRIVATE, "C", "D", false);
        badLater.setServerMsgId(null);

        BatchMessageProcessingException failure2 = assertThrows(
                BatchMessageProcessingException.class,
                () -> f2.listener.onMessage(List.of(conflictFirst, middleHealthy, badLater)));

        assertEquals(0, failure2.getFailedIndex());
        assertTrue(failure2.isNonRetryable());
        assertEquals(0L, f2.historyRepo.committedSeq(middleHealthy));
        assertEquals(Map.of("first-id", "n:B"), f2.historyOwners());
        assertEquals(Map.of("first-id", "n:B"), f2.deliveryOwners());
    }

    @Test
    void inBatchConflictingDuplicateCompletesPrefixBeforeReportingConflictingIndex() {
        Fixture f = new Fixture();
        Message msgA = message("same-id", ChatType.PRIVATE, "A", "B", false);
        Message msgB = message("msg-b", ChatType.PRIVATE, "C", "D", false);
        Message conflictingA = message("same-id", ChatType.PRIVATE, "A", "B", false);
        conflictingA.setContent("conflicting-body".getBytes());
        Message msgC = message("msg-c", ChatType.PRIVATE, "E", "F", false);

        BatchMessageProcessingException failure = assertThrows(
                BatchMessageProcessingException.class,
                () -> f.listener.onMessage(List.of(msgA, msgB, conflictingA, msgC)));

        assertEquals(2, failure.getFailedIndex());
        assertTrue(failure.isNonRetryable());
        assertEquals(Map.of("same-id", "s:A:B", "msg-b", "s:C:D"), f.historyOwners());
        assertEquals(Map.of("same-id", "s:A:B", "msg-b", "s:C:D"), f.deliveryOwners());
        assertEquals(0L, f.historyRepo.committedSeq(msgC));

        f.listener.onMessage(List.of(msgC));
        assertEquals(1L, f.historyRepo.committedSeq(msgC));
    }

    @ParameterizedTest
    @ValueSource(strings = {"history", "delivery"})
    void precedingPublishFailurePropagatesSystemExceptionWithoutCommittableIndexAndReplaysCleanly(String failureStage) {
        Fixture f = new Fixture();
        Message originalB = message("msg-b", ChatType.NOTIFICATION, "A", "B", true);
        f.listener.onMessage(List.of(originalB));

        Message msgA = message("msg-a", ChatType.PRIVATE, "A", "B", false);
        Message conflictingB = message("msg-b", ChatType.NOTIFICATION, "A", "B", true);
        conflictingB.setContent("changed-b".getBytes());
        Message msgC = message("msg-c", ChatType.PRIVATE, "C", "D", false);

        f.failTopic = failureStage.equals("history") ? "history-commit" : "delivery";
        f.failKey = "s:A:B";

        RuntimeException systemFailure = assertThrows(
                IllegalStateException.class,
                () -> f.listener.onMessage(List.of(msgA, conflictingB, msgC)));

        assertNull(BatchMessageProcessingException.unwrap(systemFailure));
        assertEquals(failureStage.equals("delivery") ? 1L : 0L, f.historyRepo.committedSeq(msgA));
        assertEquals(0L, f.historyRepo.committedSeq(msgC));

        // 故障恢复后整批重放：A 复用原 seq=1 并完成提交与投递，再精准隔离 B(1)，最后 C 重放成功。
        f.failTopic = null;
        Message replayA = message("msg-a", ChatType.PRIVATE, "A", "B", false);
        BatchMessageProcessingException conflictFailure = assertThrows(
                BatchMessageProcessingException.class,
                () -> f.listener.onMessage(List.of(replayA, conflictingB, msgC)));

        assertEquals(1, conflictFailure.getFailedIndex());
        assertTrue(conflictFailure.isNonRetryable());
        assertEquals(1L, replayA.getSeq());
        assertEquals(1L, f.historyRepo.committedMaxSeq("s:A:B"));
        assertEquals(Map.of("msg-b", "n:B", "msg-a", "s:A:B"), f.historyOwners());
        assertEquals(Map.of("msg-b", "n:B", "msg-a", "s:A:B"), f.deliveryOwners());
        assertEquals(0L, f.historyRepo.committedSeq(msgC));

        f.listener.onMessage(List.of(msgC));
        assertEquals(Map.of("msg-b", "n:B", "msg-a", "s:A:B", "msg-c", "s:C:D"), f.historyOwners());
        assertEquals(Map.of("msg-b", "n:B", "msg-a", "s:A:B", "msg-c", "s:C:D"), f.deliveryOwners());
    }

    @Test
    void permissionSystemFailureDoesNotReportLaterConflictIndex() {
        Fixture rpcFixture = new Fixture();
        Message originalB = message("msg-b", ChatType.NOTIFICATION, "A", "B", true);
        rpcFixture.listener.onMessage(List.of(originalB));
        Message groupA = message("group-a", ChatType.GROUP, "A", null, false);
        Message conflictingB = message("msg-b", ChatType.NOTIFICATION, "A", "B", true);
        conflictingB.setContent("conflict".getBytes());
        when(rpcFixture.membership.checkSendPermissions(eq("crew"), anyList()))
                .thenThrow(new IllegalStateException("postbook rpc unavailable"));

        RuntimeException rpcFailure = assertThrows(
                IllegalStateException.class,
                () -> rpcFixture.listener.onMessage(List.of(groupA, conflictingB)));

        assertNull(BatchMessageProcessingException.unwrap(rpcFailure));
        assertEquals(0L, rpcFixture.historyRepo.committedSeq(groupA));
        assertEquals(Map.of("msg-b", "n:B"), rpcFixture.historyOwners());
    }

    @Test
    void committedPrefixAllowsIsolatingConflictWithoutAllocatingDuplicateSeq() {
        Fixture f = new Fixture();
        Message msgA = message("already-done-a", ChatType.PRIVATE, "A", "B", false);
        Message originalB = message("orig-b", ChatType.NOTIFICATION, "A", "B", true);
        f.listener.onMessage(List.of(msgA, originalB));

        Message replayA = message("already-done-a", ChatType.PRIVATE, "A", "B", false);
        Message conflictingB = message("orig-b", ChatType.NOTIFICATION, "A", "B", true);
        conflictingB.setContent("conflicting-b".getBytes());
        Message trailingC = message("trailing-c", ChatType.PRIVATE, "C", "D", false);

        BatchMessageProcessingException failure = assertThrows(
                BatchMessageProcessingException.class,
                () -> f.listener.onMessage(List.of(replayA, conflictingB, trailingC)));

        assertEquals(1, failure.getFailedIndex());
        assertTrue(failure.isNonRetryable());
        assertEquals(1L, replayA.getSeq());
        assertEquals(1L, f.historyRepo.committedMaxSeq("s:A:B"));
        assertEquals(1L, f.historyRepo.committedMaxSeq("n:B"));
        assertEquals(0L, f.historyRepo.committedSeq(trailingC));

        f.listener.onMessage(List.of(trailingC));
        assertEquals(1L, f.historyRepo.committedSeq(trailingC));
    }

    private static List<Message> ordered(boolean reverse, Message... messages) {
        List<Message> result = new ArrayList<>(List.of(messages));
        if (reverse) {
            Collections.reverse(result);
        }
        return result;
    }

    private static Message message(String id, ChatType type, String sender, String receiver, boolean notification) {
        Message message = new Message();
        message.setServerMsgId(id);
        message.setClientMsgId("client-" + id);
        message.setChatType(type);
        message.setSenderId(sender);
        message.setReceiverId(receiver);
        if (type == ChatType.GROUP) {
            message.setGroupId("crew");
        }
        message.setContentType(ContentType.TEXT);
        message.setContent(id.getBytes());
        MessageOptions options = new MessageOptions();
        options.setNotification(notification);
        options.setNeedHistory(true);
        options.setNeedOnlinePush(true);
        message.setOptions(options);
        // 使用生产 ingress 相同的 Protobuf round-trip。
        return ProtoMessageMapper.fromProto(ProtoMessageMapper.toProto(message));
    }

    private static String queueKey(Message message) {
        return ConversationIdUtil.buildQueueKey(
                message.getChatType(), message.getSenderId(), message.getReceiverId(), message.getGroupId());
    }

    private static class Fixture {
        final ObjectMapper mapper = new ObjectMapper();
        final QueueAdapter queue = mock(QueueAdapter.class);
        final OnlineDeliveryDispatcher deliveryDispatcher = mock(OnlineDeliveryDispatcher.class);
        final GroupMembershipFacade membership = mock(GroupMembershipFacade.class);
        final ConversationService conversations = mock(ConversationService.class);
        final ConversationStateStore state = mock(ConversationStateStore.class);
        final InMemoryHistoryRepo historyRepo = spy(new InMemoryHistoryRepo(this));
        final GroupFanoutPlanner planner = new GroupFanoutPlanner(200, 1, 524288);
        final List<HistoryCommitResult> histories = new ArrayList<>();
        final List<GroupFanoutEvent> fanouts = new ArrayList<>();
        final List<KeyedMessage<Message>> deliveries = new ArrayList<>();
        final IngressEventListener listener;
        String failTopic;
        String failKey;
        int failAfterMatching;
        int publications;

        Fixture() {
            when(membership.checkSendPermissions(anyString(), anyList())).thenAnswer(call -> {
                GroupMessageSendPermissionResult result = new GroupMessageSendPermissionResult();
                result.setGroupId(call.getArgument(0));
                result.setGroupType(GroupTypeEnum.NORMAL_GROUP);
                result.setMembershipVersion(7L);
                List<String> senders = call.getArgument(1);
                result.setDecisions(senders.stream()
                        .map(sender -> GroupMessageSendPermissionDecision.of(
                                sender, GroupSendPermissionCode.ALLOWED, 0L))
                        .toList());
                return result;
            });
            when(membership.checkFanoutReceivePermissions(anyString(), anyLong(), anyList()))
                    .thenAnswer(call -> new GroupFanoutReceivePermissionResult(7L, call.getArgument(2)));
            doAnswer(call -> {
                String topic = call.getArgument(0);
                byte[] payload = call.getArgument(2);
                if (topic.equals(TopicNames.GROUP_FANOUT)) {
                    GroupFanoutEvent event = mapper.readValue(payload, GroupFanoutEvent.class);
                    assertEquals("g:crew", call.getArgument(1));
                    failIfRequested(topic, event.getConversationId());
                    fanouts.add(event);
                } else {
                    fail("Unexpected topic: " + topic);
                }
                publications++;
                return null;
            }).when(queue).send(anyString(), anyString(), any(byte[].class));
            doAnswer(call -> {
                List<Message> batch = call.getArgument(0);
                for (Message msg : batch) {
                    String key = msg.getConversationId();
                    if (key == null || key.isBlank()) {
                        key = msg.getChatType() == ChatType.NOTIFICATION
                                ? (msg.getGroupId() != null && !msg.getGroupId().isBlank()
                                        ? "ng:" + msg.getGroupId()
                                        : "n:" + msg.getReceiverId())
                                : (msg.getGroupId() != null && !msg.getGroupId().isBlank()
                                        ? "g:" + msg.getGroupId()
                                        : null);
                    }
                    if (msg.getChatType() == ChatType.GROUP) {
                        key = key + ":" + msg.getReceiverId();
                    }
                    failIfRequested("delivery", key);
                    deliveries.add(new KeyedMessage<>(key, msg));
                }
                publications++;
                return null;
            }).when(deliveryDispatcher).deliverBatchAsync(anyList());
            doAnswer(call -> {
                List<Message> templates = call.getArgument(0);
                List<String> memberIds = call.getArgument(1);
                for (Message template : templates) {
                    for (String memberId : memberIds) {
                        Message msg = new Message();
                        msg.setServerMsgId(template.getServerMsgId());
                        msg.setClientMsgId(template.getClientMsgId());
                        msg.setSenderId(template.getSenderId());
                        msg.setGroupId(template.getGroupId());
                        msg.setConversationId(template.getConversationId());
                        msg.setChatType(template.getChatType());
                        msg.setContentType(template.getContentType());
                        msg.setContent(template.getContent());
                        msg.setSeq(template.getSeq());
                        msg.setSendTime(template.getSendTime());
                        msg.setMembershipVersion(template.getMembershipVersion());
                        msg.setGatewayRecvAtMs(template.getGatewayRecvAtMs());
                        msg.setOptions(template.getOptions());
                        msg.setReceiverId(memberId);
                        String key = msg.getConversationId();
                        if (key == null || key.isBlank()) {
                            key = msg.getChatType() == ChatType.NOTIFICATION
                                    ? (msg.getGroupId() != null && !msg.getGroupId().isBlank()
                                            ? "ng:" + msg.getGroupId()
                                            : "n:" + msg.getReceiverId())
                                    : (msg.getGroupId() != null && !msg.getGroupId().isBlank()
                                            ? "g:" + msg.getGroupId()
                                            : null);
                        }
                        if (msg.getChatType() == ChatType.GROUP) {
                            key = key + ":" + msg.getReceiverId();
                        }
                        failIfRequested("delivery", key);
                        deliveries.add(new KeyedMessage<>(key, msg));
                    }
                }
                publications++;
                return null;
            }).when(deliveryDispatcher).deliverGroupBatch(anyList(), anyList());
            doAnswer(call -> {
                List<KeyedMessage<byte[]>> batch = call.getArgument(1);
                for (KeyedMessage<byte[]> entry : batch) {
                    GroupFanoutEvent event = mapper.readValue(entry.payload(), GroupFanoutEvent.class);
                    assertEquals("g:crew", entry.key());
                    failIfRequested(TopicNames.GROUP_FANOUT, event.getConversationId());
                    fanouts.add(event);
                }
                publications++;
                return null;
            }).when(queue).sendBatch(eq(TopicNames.GROUP_FANOUT), anyList());
            listener = new IngressEventListener(
                    new IngressPostCommitFanoutCoordinator(new MessageProducer(queue, mapper, deliveryDispatcher, 786432), planner),
                    membership, new DefaultMessagePolicyEngine(), state, historyRepo, false);
            ReflectionTestUtils.setField(listener, "conversationService", conversations);
        }

        void failIfRequested(String topic, String key) {
            if (topic.equals(failTopic) && key.equals(failKey) && failAfterMatching-- <= 0) {
                throw new IllegalStateException("Injected publish failure");
            }
        }

        Map<String, String> historyOwners() {
            Map<String, String> owners = new LinkedHashMap<>();
            histories.forEach(res -> {
                String previous = owners.put(res.serverMsgId(), res.conversationId());
                if (previous != null) {
                    assertEquals(previous, res.conversationId());
                }
                assertEquals(historyRepo.committedSeqById.get(res.serverMsgId()), res.seq());
            });
            return owners;
        }

        Map<String, String> deliveryOwners() {
            Map<String, String> owners = new LinkedHashMap<>();
            deliveries.forEach(delivery -> putOwner(owners, delivery.payload(), delivery.key()));
            return owners;
        }

        Map<String, String> fanoutOwners() {
            Map<String, String> owners = new LinkedHashMap<>();
            fanouts.forEach(event -> event.getMessages().forEach(
                    message -> putOwner(owners, message, event.getConversationId())));
            return owners;
        }

        void putOwner(Map<String, String> owners, Message message, String conversationId) {
            String previous = owners.put(message.getServerMsgId(), conversationId);
            if (previous != null) {
                assertEquals(previous, conversationId);
            }
            assertEquals(historyRepo.committedSeq(message), message.getSeq() == null ? 0L : message.getSeq());
        }
    }

    private static class InMemoryHistoryRepo extends AbstractInMemoryMessageHistoryRepository {
        private final Fixture fixture;
        private final Map<String, Long> committedSeqById = new LinkedHashMap<>();

        InMemoryHistoryRepo(Fixture fixture) {
            this.fixture = fixture;
        }

        long committedSeq(Message message) {
            return committedSeqById.getOrDefault(message.getServerMsgId(), 0L);
        }

        @Override
        public List<HistoryCommitResult> commitBatch(List<HistoryCommitInput> inputs) {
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
                HistoryCommitResult committed = new HistoryCommitResult(
                        input.originalIndex(), input.conversationId(), msg.getSenderId(),
                        msg.getClientMsgId(), msg.getServerMsgId(), seq, sendTime,
                        input.candidateMembershipVersion(), input.payloadFingerprint(),
                        HistoryCommitStatus.NEWLY_COMMITTED, null);
                byIdentity.put(input.identity(), committed);
                committedSeqById.put(committed.serverMsgId(), seq);
                fixture.histories.add(committed);
                out.add(committed);
            }
            return out;
        }
    }
}
