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
import com.cheeseocean.im.common.api.group.GroupMemberPage;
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
import com.cheeseocean.im.common.core.store.fanout.GroupFanoutJobStore;
import com.cheeseocean.im.common.core.store.idempotency.ingress.IngressMessageInboxStore;
import com.cheeseocean.im.common.core.util.ConversationIdUtil;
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

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 验证真实事件编码与带租约/稳定 seq 的状态迁移，故障精确注入在发布边界。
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
        f.inbox.assertCompleted(chat, notification);
        EnsureSingleConversationRequest expectedEnsure = new EnsureSingleConversationRequest();
        expectedEnsure.setSenderId("A");
        expectedEnsure.setReceiverId("B");
        expectedEnsure.setConversationId("s:A:B");
        expectedEnsure.setConversationType(ChatType.PRIVATE.getCode());
        expectedEnsure.setTriggerSeq(1L);
        verify(f.conversations).ensureSingleChatConversations(List.of(expectedEnsure));
        verify(f.state).advanceUserMaxSeq("A", "s:A:B", 1L, 1L, List.of());
        verify(f.state).advanceUserMaxSeq("B", "s:A:B", 1L, 1L, List.of(1L));
        verify(f.state, never()).advanceUserMaxSeq(anyString(), eq("n:B"), anyLong(), anyLong(), anyList());
        int publications = f.publications;
        f.listener.onMessage(ordered(!reverse, chat, notification));
        assertEquals(publications, f.publications);
        assertEquals(1L, f.historyRepo.committedMaxSeq("s:A:B"));
        assertEquals(1L, f.historyRepo.committedMaxSeq("n:B"));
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
        f.inbox.assertCompleted(toB, toA);
        verifyNoInteractions(f.conversations, f.state, f.writer);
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
        assertTrue(f.fanouts.stream().allMatch(GroupFanoutEvent::isCreateConversation));
        assertTrue(f.fanouts.stream().allMatch(event -> event.getMembershipVersion() == 7L));
        verify(f.membership).checkSendPermissions("crew", List.of("A"));
        verify(f.membership, never()).loadGroupMembers(anyString());
        f.inbox.assertCompleted(chat, notification);

        // 消费实际 JSON fanout 事件，核对成员 delivery key 保持兼容且状态归属不再被写死为 g:。
        GroupMemberPage page = new GroupMemberPage();
        page.setUserIds(List.of("A", "B"));
        when(f.membership.loadGroupMembersPage(eq("crew"), eq(7L), anyLong(), anyString(), anyString(), anyInt()))
                .thenReturn(page);
        MessageProducer spyProducer = org.mockito.Mockito.spy(new MessageProducer(f.queue, f.mapper, 786432));
        GroupFanoutEventListener worker = new GroupFanoutEventListener(
                f.mapper, f.membership, f.planner, spyProducer, f.state, f.writer,
                mock(GroupFanoutJobStore.class), 200, 60);
        ReflectionTestUtils.setField(worker, "conversationService", f.conversations);
        f.fanouts.forEach(worker::handle);
        org.mockito.InOrder fanoutOrder = org.mockito.Mockito.inOrder(f.state, spyProducer);
        List<String> expectedConvOrder = reverse ? List.of("ng:crew", "g:crew") : List.of("g:crew", "ng:crew");
        for (String convId : expectedConvOrder) {
            verify(f.conversations).ensureGroupChatConversations("crew", convId, List.of("A", "B"), 1L);
            fanoutOrder.verify(f.state).advanceUserMaxSeqBatch(List.of(
                    new ConversationStateStore.UserMaxSeqAdvance("A", convId, 1L, 1L, List.of()),
                    new ConversationStateStore.UserMaxSeqAdvance("B", convId, 1L, 1L, List.of(1L))));
            fanoutOrder.verify(spyProducer).publishForTargets(anyList(), anyList());
            verify(f.writer).enqueue("B", convId, 1L);
        }
        assertEquals(4, f.deliveries.size());
        assertTrue(f.deliveries.stream().allMatch(delivery -> delivery.key().equals("g:crew:" + delivery.payload().getReceiverId())));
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
        verify(f.state).advanceUserMaxSeq("A", "n:B", 2L, 2L, List.of());
        verify(f.state).advanceUserMaxSeq("B", "n:B", 2L, 2L, List.of(2L));
        verify(f.state, times(1)).setConversationMaxSeq(eq("n:B"), anyLong());
        verifyNoInteractions(f.conversations);
        f.inbox.assertCompleted(flaggedPrivate, pureNotification, laterFlaggedPrivate);
    }

    @Test
    void partiallyAppendedDeliveryBatchReplaysInStableSequenceOrder() {
        Fixture f = new Fixture();
        Message first = message("first", ChatType.PRIVATE, "A", "B", false);
        Message second = message("second", ChatType.PRIVATE, "A", "B", false);
        f.failTopic = TopicNames.DELIVERY;
        f.failKey = "s:A:B";
        f.failAfterMatching = 1;

        assertThrows(IllegalStateException.class, () -> f.listener.onMessage(List.of(first, second)));

        assertEquals(1, f.deliveries.size());
        f.inbox.assertReleased(first);
        f.inbox.assertReleased(second);
        assertEquals(1L, f.historyRepo.committedSeq(first));
        assertEquals(2L, f.historyRepo.committedSeq(second));
        f.failTopic = null;
        f.listener.onMessage(List.of(
                message("second", ChatType.PRIVATE, "A", "B", false),
                message("first", ChatType.PRIVATE, "A", "B", false)));

        assertEquals(List.of(1L, 1L, 2L), f.deliveries.stream().map(delivery -> delivery.payload().getSeq()).toList());
        f.inbox.assertCompleted(first, second);
        assertEquals(2L, f.historyRepo.committedMaxSeq("s:A:B"));
        verify(f.state, times(2)).advanceUserMaxSeq("A", "s:A:B", 2L, 1L, List.of());
        verify(f.state, times(2)).advanceUserMaxSeq("B", "s:A:B", 2L, 1L, List.of(1L, 2L));
    }

    @ParameterizedTest
    @ValueSource(strings = {"commit", "complete"})
    void partialInboxMutationFailureRetainsStableSeqAndReleasesOwnedLease(String failure) {
        Fixture f = new Fixture();
        Message message = message("chat", ChatType.PRIVATE, "A", "B", false);
        if (failure.equals("commit")) {
            doAnswer(call -> {
                call.callRealMethod();
                throw new IllegalStateException("Lost commit response");
            }).when(f.historyRepo).commitBatch(anyList());
        } else {
            doAnswer(call -> {
                call.callRealMethod();
                throw new IllegalStateException("Lost completion response");
            }).when(f.inbox).completeBatch(anyList(), anyString());
        }

        assertThrows(IllegalStateException.class, () -> f.listener.onMessage(List.of(message)));

        if (failure.equals("commit")) {
            f.inbox.assertReleased(message);
            assertEquals(1L, f.historyRepo.committedSeq(message));
            assertEquals(0, f.publications);
            doCallRealMethod().when(f.historyRepo).commitBatch(anyList());
        } else {
            f.inbox.assertCompleted(message);
            doCallRealMethod().when(f.inbox).completeBatch(anyList(), anyString());
        }
        f.listener.onMessage(List.of(message("chat", ChatType.PRIVATE, "A", "B", false)));

        f.inbox.assertCompleted(message);
        assertEquals(1L, f.historyRepo.committedMaxSeq("s:A:B"));
        assertEquals(1, f.deliveries.size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"history", "delivery"})
    void laterCanonicalGroupFailureCompletesEarlierGroupAndReplaysOnlyPendingSeq(String failure) {
        Fixture f = new Fixture();
        Message chat = message("chat", ChatType.PRIVATE, "A", "B", false);
        Message notification = message("notification", ChatType.NOTIFICATION, "A", "B", true);
        Message unvisited = message("unvisited", ChatType.NOTIFICATION, "B", "A", true);
        f.failTopic = failure.equals("history") ? "history-commit" : TopicNames.DELIVERY;
        f.failKey = "n:B";

        assertThrows(IllegalStateException.class, () -> f.listener.onMessage(List.of(chat, notification, unvisited)));

        f.inbox.assertCompleted(chat);
        f.inbox.assertReleased(notification);
        f.inbox.assertReleased(unvisited);
        assertEquals(failure.equals("delivery") ? 1L : 0L, f.historyRepo.committedSeq(notification));
        assertEquals(1, f.histories.stream().filter(event -> event.conversationId().equals("s:A:B")).count());
        f.failTopic = null;
        // 重建 wire 消息，不能依赖上次调用给 Java 对象填入的 seq。
        Message replay = message("notification", ChatType.NOTIFICATION, "A", "B", true);
        f.listener.onMessage(List.of(unvisited, replay, chat));

        assertEquals(1L, replay.getSeq());
        assertEquals(1L, unvisited.getSeq());
        assertEquals(Map.of("chat", "s:A:B", "notification", "n:B", "unvisited", "n:A"), f.deliveryOwners());
        f.inbox.assertCompleted(chat, replay, unvisited);
        assertEquals(1L, f.historyRepo.committedMaxSeq("n:B"));
        assertEquals(1L, f.historyRepo.committedMaxSeq("s:A:B"));
        assertEquals(1L, f.historyRepo.committedMaxSeq("n:A"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void partialFanoutChunksReleaseEntireUnfinishedGroupAndReuseSeqAndJobIdentity(boolean reverse) {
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
            f.inbox.assertReleased(chat);
            assertEquals(0L, f.historyRepo.committedSeq(chat));
        } else {
            f.inbox.assertCompleted(chat);
        }
        f.inbox.assertReleased(notice1);
        f.inbox.assertReleased(notice2);
        assertEquals(1L, f.historyRepo.committedSeq(notice1));
        assertEquals(2L, f.historyRepo.committedSeq(notice2));
        GroupFanoutEvent acknowledged = f.fanouts.stream().filter(event -> event.getConversationId().equals("ng:crew")).findFirst().orElseThrow();
        f.failTopic = null;
        f.listener.onMessage(List.of(
                message("notice-2", ChatType.GROUP, "A", null, true),
                message("notice-1", ChatType.GROUP, "A", null, true), chat));

        f.inbox.assertCompleted(chat, notice1, notice2);
        assertEquals(2L, f.historyRepo.committedMaxSeq("ng:crew"));
        assertEquals(2, f.fanouts.stream().filter(event -> event.getJobId().equals(acknowledged.getJobId())).count());
        assertTrue(f.fanouts.stream().filter(event -> event.getConversationId().equals("ng:crew"))
                .allMatch(GroupFanoutEvent::isCreateConversation));
        assertEquals(Map.of("group-chat", "g:crew", "notice-1", "ng:crew", "notice-2", "ng:crew"), f.fanoutOwners());
    }

    @Test
    void filteringAndNoSideEffectMessagesDoNotLeaveClaimedInboxBehind() {
        Fixture f = new Fixture();
        Message silent = message("silent", ChatType.NOTIFICATION, "A", "B", true);
        silent.getOptions().setNeedHistory(false);
        silent.getOptions().setNeedOnlinePush(false);
        Message transientNotice = message("transient", ChatType.NOTIFICATION, "B", "A", true);
        transientNotice.getOptions().setNeedHistory(false);

        f.listener.onMessage(Arrays.asList(null, silent, transientNotice));

        f.inbox.assertCompleted(silent, transientNotice);
        assertTrue(f.histories.isEmpty());
        verifyNoInteractions(f.historyRepo);
        assertEquals(Map.of("transient", "n:A"), f.deliveryOwners());
        int publications = f.publications;
        f.listener.onMessage(List.of(silent, transientNotice));
        assertEquals(publications, f.publications);
    }

    @Test
    void precedingHealthyRecordCompletesBeforeConflictIndexAndTrailingSiblingReleasesAndReplays() {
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
        f.inbox.assertCompleted(original, sibling);
        f.inbox.assertReleased(trailing);
        assertEquals(0L, f.historyRepo.committedSeq(trailing));
        verify(f.inbox, times(2)).claimBatch(anyList(), anyString(), anyLong());

        f.listener.onMessage(List.of(trailing));
        assertEquals(Map.of("notification", "n:B", "sibling", "s:A:B", "trailing", "s:C:D"), f.historyOwners());
        assertEquals(Map.of("notification", "n:B", "sibling", "s:A:B", "trailing", "s:C:D"), f.deliveryOwners());
        f.inbox.assertCompleted(original, sibling, trailing);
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
        f.inbox.assertCompleted(originalB, msgA);
        f.inbox.assertReleased(msgC);
        assertEquals(0L, f.historyRepo.committedSeq(msgC));

        f.listener.onMessage(List.of(msgC));
        assertEquals(Map.of("msg-b", "n:B", "msg-a", "s:A:B", "msg-c", "s:C:D"), f.historyOwners());
        assertEquals(Map.of("msg-b", "n:B", "msg-a", "s:A:B", "msg-c", "s:C:D"), f.deliveryOwners());
        f.inbox.assertCompleted(originalB, msgA, msgC);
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
        permFixture.inbox.assertCompleted(healthy);
        permFixture.inbox.assertReleased(deniedSameObj);
        permFixture.inbox.assertReleased(trailing);
        assertEquals(0L, permFixture.historyRepo.committedSeq(deniedSameObj));
        assertEquals(0L, permFixture.historyRepo.committedSeq(trailing));
        verify(permFixture.inbox, times(1)).claimBatch(anyList(), anyString(), anyLong());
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
        verify(invalidFixture.inbox, never()).claimBatch(anyList(), anyString(), anyLong());

        // 3. inbox 冲突：同一 Java 对象在 1 和 2 重复出现时，必须先完成前序 0 并报告 1。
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
        conflictFixture.inbox.assertCompleted(orig, prefix);
        assertEquals(Map.of("dup-conflict", "n:B", "prefix-ok", "s:A:B"), conflictFixture.deliveryOwners());
    }

    @Test
    void earlierDeterministicFailureTakesPrecedenceWithoutRecursiveReSlicing() {
        // 1. 群权限拒绝(1) 早于 inbox 冲突(2) 与批内缺失 serverMsgId(3)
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
        f1.inbox.assertCompleted(orig, msgA);
        f1.inbox.assertReleased(deniedGroup);
        assertEquals(0L, f1.historyRepo.committedSeq(deniedGroup));
        assertEquals(Map.of("conflict-later", "n:B", "msg-a", "s:A:B"), f1.historyOwners());
        assertTrue(f1.fanouts.isEmpty());
        verify(f1.inbox, times(2)).claimBatch(anyList(), anyString(), anyLong());
        verify(f1.membership, times(1)).checkSendPermissions(eq("crew"), anyList());

        // 2. inbox 冲突(0) 早于缺失 serverMsgId(2)，健康中项(1) 不得提前发布且租约必须释放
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
        f2.inbox.assertReleased(middleHealthy);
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
        f.inbox.assertCompleted(msgA, msgB);
        assertFalse(f.inbox.states.containsKey(inboxKey(msgC)));
        verify(f.inbox, times(1)).claimBatch(anyList(), anyString(), anyLong());

        f.listener.onMessage(List.of(msgC));
        f.inbox.assertCompleted(msgA, msgB, msgC);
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

        f.failTopic = failureStage.equals("history") ? "history-commit" : TopicNames.DELIVERY;
        f.failKey = "s:A:B";

        RuntimeException systemFailure = assertThrows(
                IllegalStateException.class,
                () -> f.listener.onMessage(List.of(msgA, conflictingB, msgC)));

        assertNull(BatchMessageProcessingException.unwrap(systemFailure));
        f.inbox.assertReleased(msgA);
        f.inbox.assertReleased(msgC);
        assertEquals(failureStage.equals("delivery") ? 1L : 0L, f.historyRepo.committedSeq(msgA));
        assertEquals(0L, f.historyRepo.committedSeq(msgC));
        f.inbox.assertCompleted(originalB);

        // 故障恢复后整批重放：A 复用原 seq=1 并完成 HISTORY/DELIVERY/inbox，再精准隔离 B(1)，最后 C 重放成功。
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
        f.inbox.assertCompleted(originalB, replayA);
        f.inbox.assertReleased(msgC);
        assertEquals(0L, f.historyRepo.committedSeq(msgC));

        f.listener.onMessage(List.of(msgC));
        assertEquals(Map.of("msg-b", "n:B", "msg-a", "s:A:B", "msg-c", "s:C:D"), f.historyOwners());
        assertEquals(Map.of("msg-b", "n:B", "msg-a", "s:A:B", "msg-c", "s:C:D"), f.deliveryOwners());
        f.inbox.assertCompleted(originalB, replayA, msgC);
    }

    @Test
    void uncertainPrefixLeaseOrPermissionSystemFailureDoesNotReportLaterConflictIndex() {
        // 1. 群权限 RPC 异常属于系统失败，不得提前暴露后续冲突下标。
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
        rpcFixture.inbox.assertReleased(groupA);
        assertEquals(0L, rpcFixture.historyRepo.committedSeq(groupA));
        assertEquals(Map.of("msg-b", "n:B"), rpcFixture.historyOwners());

        // 2. 前序存在 IN_PROGRESS 活跃租约时，必须等待前序确认完成/获取后才能上报后续冲突下标。
        Fixture leaseFixture = new Fixture();
        Message origB = message("lease-b", ChatType.NOTIFICATION, "A", "B", true);
        leaseFixture.listener.onMessage(List.of(origB));
        Message msgA = message("lease-a", ChatType.PRIVATE, "A", "B", false);
        Message conflictB = message("lease-b", ChatType.NOTIFICATION, "A", "B", true);
        conflictB.setContent("conflict-lease-b".getBytes());
        Message msgC = message("lease-c", ChatType.PRIVATE, "C", "D", false);

        AtomicInteger attempts = new AtomicInteger();
        doAnswer(call -> {
            List<IngressMessageInboxStore.ClaimRequest> requests = call.getArgument(0);
            String owner = call.getArgument(1);
            long now = call.getArgument(2);
            if (attempts.getAndIncrement() == 0) {
                List<IngressMessageInboxStore.Claim> raw =
                        (List<IngressMessageInboxStore.Claim>) call.callRealMethod();
                // 模拟 lease-a 正由其他节点持有租约，随后释放/完成。
                leaseFixture.inbox.releaseBatch(List.of(inboxKey(msgA)), owner);
                List<IngressMessageInboxStore.Claim> simulated = new ArrayList<>(raw);
                simulated.set(0, new IngressMessageInboxStore.Claim(
                        inboxKey(msgA),
                        IngressMessageInboxStore.ClaimStatus.IN_PROGRESS,
                        now + 10L));
                return simulated;
            }
            return call.callRealMethod();
        }).when(leaseFixture.inbox).claimBatch(anyList(), anyString(), anyLong());

        BatchMessageProcessingException leaseConflict = assertThrows(
                BatchMessageProcessingException.class,
                () -> leaseFixture.listener.onMessage(List.of(msgA, conflictB, msgC)));

        assertEquals(1, leaseConflict.getFailedIndex());
        assertTrue(leaseConflict.isNonRetryable());
        assertEquals(2, attempts.get());
        leaseFixture.inbox.assertCompleted(origB, msgA);
        leaseFixture.inbox.assertReleased(msgC);
        assertEquals(0L, leaseFixture.historyRepo.committedSeq(msgC));
        assertEquals(Map.of("lease-b", "n:B", "lease-a", "s:A:B"), leaseFixture.deliveryOwners());

        // 3. 前序 IN_PROGRESS 等待中断导致租约状态不确定时，按系统异常上抛，不得上报后续缺失 serverMsgId 的下标。
        Fixture interruptedFixture = new Fixture();
        Message prefixWait = message("wait-a", ChatType.PRIVATE, "A", "B", false);
        Message missingIdLater = message("wait-b", ChatType.PRIVATE, "C", "D", false);
        missingIdLater.setServerMsgId("");
        doAnswer(call -> {
            long now = call.getArgument(2);
            Thread.currentThread().interrupt();
            return List.of(new IngressMessageInboxStore.Claim(
                    inboxKey(prefixWait),
                    IngressMessageInboxStore.ClaimStatus.IN_PROGRESS,
                    now + 5_000L));
        }).when(interruptedFixture.inbox).claimBatch(anyList(), anyString(), anyLong());

        try {
            RuntimeException interruptedFailure = assertThrows(
                    IllegalStateException.class,
                    () -> interruptedFixture.listener.onMessage(List.of(prefixWait, missingIdLater)));
            assertNull(BatchMessageProcessingException.unwrap(interruptedFailure));
            assertTrue(Thread.currentThread().isInterrupted());
            assertEquals(0, interruptedFixture.publications);
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void completedPrefixAllowsIsolatingConflictWithoutRepublishingPrefix() {
        Fixture f = new Fixture();
        Message msgA = message("already-done-a", ChatType.PRIVATE, "A", "B", false);
        Message originalB = message("orig-b", ChatType.NOTIFICATION, "A", "B", true);
        f.listener.onMessage(List.of(msgA, originalB));
        int publicationsAfterSeed = f.publications;

        Message replayA = message("already-done-a", ChatType.PRIVATE, "A", "B", false);
        Message conflictingB = message("orig-b", ChatType.NOTIFICATION, "A", "B", true);
        conflictingB.setContent("conflicting-b".getBytes());
        Message trailingC = message("trailing-c", ChatType.PRIVATE, "C", "D", false);

        BatchMessageProcessingException failure = assertThrows(
                BatchMessageProcessingException.class,
                () -> f.listener.onMessage(List.of(replayA, conflictingB, trailingC)));

        assertEquals(1, failure.getFailedIndex());
        assertTrue(failure.isNonRetryable());
        assertEquals(publicationsAfterSeed, f.publications);
        f.inbox.assertCompleted(msgA, originalB);
        f.inbox.assertReleased(trailingC);
        assertEquals(0L, f.historyRepo.committedSeq(trailingC));

        f.listener.onMessage(List.of(trailingC));
        f.inbox.assertCompleted(msgA, originalB, trailingC);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void partiallyAcquiredClaimBatchIsReleasedWhenStoreThrowsOrReturnsIncompleteResult(boolean throwFailure) {
        Fixture f = new Fixture();
        Message first = message("first", ChatType.PRIVATE, "A", "B", false);
        Message second = message("second", ChatType.NOTIFICATION, "A", "B", true);
        doAnswer(call -> {
            List<?> claims = (List<?>) call.callRealMethod();
            if (throwFailure) throw new IllegalStateException("Claim response unavailable");
            return claims.subList(0, 1);
        }).when(f.inbox).claimBatch(anyList(), anyString(), anyLong());

        assertThrows(IllegalStateException.class, () -> f.listener.onMessage(List.of(first, second)));

        f.inbox.assertReleased(first);
        f.inbox.assertReleased(second);
        assertEquals(0, f.publications);
        verifyNoInteractions(f.historyRepo);
    }

    @Test
    void cleanupFailureDoesNotHideOriginalPublishFailure() {
        Fixture f = new Fixture();
        f.failTopic = "history-commit";
        f.failKey = "s:A:B";
        IllegalStateException cleanupFailure = new IllegalStateException("Release unavailable");
        doThrow(cleanupFailure).when(f.inbox).releaseBatch(anyList(), anyString());

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> f.listener.onMessage(List.of(message("chat", ChatType.PRIVATE, "A", "B", false))));

        assertEquals("Injected publish failure", failure.getMessage());
        assertArrayEquals(new Throwable[]{cleanupFailure}, failure.getSuppressed());
        assertEquals(0, f.publications);
    }

    private static List<Message> ordered(boolean reverse, Message... messages) {
        List<Message> result = new ArrayList<>(List.of(messages));
        if (reverse) Collections.reverse(result);
        return result;
    }

    private static Message message(String id, ChatType type, String sender, String receiver, boolean notification) {
        Message message = new Message();
        message.setServerMsgId(id);
        message.setClientMsgId("client-" + id);
        message.setChatType(type);
        message.setSenderId(sender);
        message.setReceiverId(receiver);
        if (type == ChatType.GROUP) message.setGroupId("crew");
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
        return ConversationIdUtil.buildQueueKey(message.getChatType(), message.getSenderId(), message.getReceiverId(), message.getGroupId());
    }

    private static String inboxKey(Message message) {
        return RedisKeys.ingressMessageInbox(MessageSendFingerprint.serverMessageIdHash(message.getServerMsgId()));
    }

    private static class Fixture {
        final ObjectMapper mapper = new ObjectMapper();
        final QueueAdapter queue = mock(QueueAdapter.class);
        final GroupMembershipFacade membership = mock(GroupMembershipFacade.class);
        final ConversationService conversations = mock(ConversationService.class);
        final ConversationStateStore state = mock(ConversationStateStore.class);
        final UserMaxSeqPersistenceWriter writer = mock(UserMaxSeqPersistenceWriter.class);
        final InMemoryHistoryRepo historyRepo = spy(new InMemoryHistoryRepo(this));
        final StatefulInbox inbox = spy(new StatefulInbox());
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
                result.setDecisions(senders.stream().map(sender -> GroupMessageSendPermissionDecision.of(sender, GroupSendPermissionCode.ALLOWED, 0L)).toList());
                return result;
            });
            doAnswer(call -> {
                String topic = call.getArgument(0);
                byte[] payload = call.getArgument(2);
                if (topic.equals(TopicNames.GROUP_FANOUT)) {
                    GroupFanoutEvent event = mapper.readValue(payload, GroupFanoutEvent.class);
                    assertEquals("g:crew", call.getArgument(1));
                    failIfRequested(topic, event.getConversationId());
                    fanouts.add(event);
                } else fail("Unexpected topic: " + topic);
                publications++;
                return null;
            }).when(queue).send(anyString(), anyString(), any(byte[].class));
            doAnswer(call -> {
                List<KeyedMessage<byte[]>> batch = call.getArgument(1);
                for (KeyedMessage<byte[]> entry : batch) {
                    failIfRequested(TopicNames.DELIVERY, entry.key());
                    deliveries.add(new KeyedMessage<>(entry.key(), QueueMessageMapper.parse(entry.payload())));
                }
                publications++;
                return null;
            }).when(queue).sendBatch(eq(TopicNames.DELIVERY), anyList());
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
                    new IngressPostCommitFanoutCoordinator(new MessageProducer(queue, mapper, 786432), planner),
                    membership, new DefaultMessagePolicyEngine(), state, writer, inbox, historyRepo, false);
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
                if (previous != null) assertEquals(previous, res.conversationId());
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
            fanouts.forEach(event -> event.getMessages().forEach(message -> putOwner(owners, message, event.getConversationId())));
            return owners;
        }

        void putOwner(Map<String, String> owners, Message message, String conversationId) {
            String previous = owners.put(message.getServerMsgId(), conversationId);
            if (previous != null) assertEquals(previous, conversationId);
            assertEquals(historyRepo.committedSeq(message), message.getSeq() == null ? 0L : message.getSeq());
        }
    }

    private static class InMemoryHistoryRepo implements MessageHistoryRepository {
        private final Fixture fixture;
        private final Map<ClientMessageIdentity, HistoryCommitResult> byIdentity = new LinkedHashMap<>();
        private final Map<String, Long> committedSeqById = new LinkedHashMap<>();
        private final Map<String, AtomicLong> maxSeqByConv = new LinkedHashMap<>();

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
            for (HistoryCommitInput input : inputs) {
                fixture.failIfRequested("history-commit", input.conversationId());
                HistoryCommitResult existing = byIdentity.get(input.identity());
                if (existing != null && !Objects.equals(existing.payloadFingerprint(), input.payloadFingerprint())) {
                    throw new HistoryIdentityConflictException(input.originalIndex(), "Conflicting payloadFingerprint");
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
                long seq = maxSeqByConv.computeIfAbsent(input.conversationId(), ignored -> new AtomicLong(0L)).incrementAndGet();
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

    /** 严格校验 owner 与终态的内存 inbox；释放保留租约释放语义，避免无状态 mock 掩盖重放错误。 */
    private static class StatefulInbox implements IngressMessageInboxStore {
        final Map<String, State> states = new LinkedHashMap<>();

        public List<Claim> claimBatch(List<ClaimRequest> requests, String owner, long now) {
            List<Claim> claims = new ArrayList<>();
            for (ClaimRequest request : requests) {
                State state = states.computeIfAbsent(request.key(), ignored -> new State(request.payloadFingerprint()));
                ClaimStatus status;
                if (!state.fingerprint.equals(request.payloadFingerprint())) status = ClaimStatus.CONFLICT;
                else if (state.completed) status = ClaimStatus.COMPLETED;
                else {
                    assertNull(state.owner, "上次失败的租约必须释放");
                    state.owner = owner;
                    status = ClaimStatus.ACQUIRED;
                }
                claims.add(new Claim(request.key(), status, now + 30_000L));
            }
            return claims;
        }

        public void completeBatch(List<String> keys, String owner) {
            keys.forEach(key -> {
                State state = requireOwned(key, owner);
                state.completed = true;
                state.owner = null;
            });
        }

        public void releaseBatch(List<String> keys, String owner) {
            keys.forEach(key -> {
                State state = states.get(key);
                if (state != null && owner.equals(state.owner)) state.owner = null;
            });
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
                assertTrue(state.completed);
                assertNull(state.owner);
            }
        }

        void assertReleased(Message message) {
            State state = states.get(inboxKey(message));
            assertFalse(state.completed);
            assertNull(state.owner);
        }

        private static class State {
            final String fingerprint;
            String owner;
            boolean completed;

            State(String fingerprint) { this.fingerprint = fingerprint; }
        }
    }
}
