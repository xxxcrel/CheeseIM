package com.cheeseocean.im.postmaster.listener;

import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.MessageOptions;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.GroupSendPermissionCode;
import com.cheeseocean.im.common.api.enums.GroupTypeEnum;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionDecision;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionResult;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.queue.BatchMessageProcessingException;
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
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * P0-07 反例测试：验证 postmaster 消费侧禁止维护未失效的独立群正授权缓存，
 * 严禁将旧版本允许决策与新版本通过 Math.max 合并背书。
 *
 * @author xxxcrel
 */
class P007GroupPermissionConvergenceTest {

    @Test
    void kickedSenderInVersion11MustNotBeEndorsedByStaleVersion10CacheWhenBatchedWithVersion11Sender() {
        QueueAdapter queue = mock(QueueAdapter.class);
        GroupMembershipFacade groupFacade = mock(GroupMembershipFacade.class);
        ConversationSeqService seqs = mock(ConversationSeqService.class);
        AtomicLong seqGen = new AtomicLong(1L);
        when(seqs.allocateBatch(anyString(), anyInt())).thenAnswer(inv -> {
            int count = inv.getArgument(1);
            long start = seqGen.getAndAdd(count);
            return new ConversationSeqService.SeqBatch(new SequenceRange(start, start + count - 1));
        });
        ConversationStateStore state = mock(ConversationStateStore.class);
        UserMaxSeqPersistenceWriter writer = mock(UserMaxSeqPersistenceWriter.class);
        IngressMessageInboxStore inbox = acquiredInbox();

        // 第一次请求：版本 10，发送者 A 允许
        GroupMessageSendPermissionResult v10 = new GroupMessageSendPermissionResult();
        v10.setGroupId("crew");
        v10.setGroupType(GroupTypeEnum.NORMAL_GROUP);
        v10.setMembershipVersion(10L);
        v10.setDecisions(List.of(
                GroupMessageSendPermissionDecision.of("A", GroupSendPermissionCode.ALLOWED, 0L)));

        // 第二次请求：成员变更至版本 11，A 已被移出群（NOT_MEMBER），B 允许
        GroupMessageSendPermissionResult v11 = new GroupMessageSendPermissionResult();
        v11.setGroupId("crew");
        v11.setGroupType(GroupTypeEnum.NORMAL_GROUP);
        v11.setMembershipVersion(11L);
        v11.setDecisions(List.of(
                GroupMessageSendPermissionDecision.of("A", GroupSendPermissionCode.NOT_MEMBER, 0L),
                GroupMessageSendPermissionDecision.of("B", GroupSendPermissionCode.ALLOWED, 0L)));

        when(groupFacade.checkSendPermissions(eq("crew"), eq(List.of("A")))).thenReturn(v10);
        when(groupFacade.checkSendPermissions(eq("crew"), eq(List.of("A", "B")))).thenReturn(v11);
        when(groupFacade.checkSendPermissions(eq("crew"), eq(List.of("B")))).thenReturn(v11);

        IngressEventListener listener = new IngressEventListener(
                new MessageProducer(queue), new HistoryEventProducer(queue),
                groupFacade, seqs, new DefaultMessagePolicyEngine(),
                new GroupFanoutPlanner(200, 10, 524288), state, writer, inbox,
                mock(MessageHistoryRepository.class));
        ReflectionTestUtils.setField(listener, "conversationService", mock(ConversationService.class));

        // 1. A 在版本 10 正常发言
        listener.onMessage(List.of(groupMsg("srv-1", "A", "crew")));

        // 2. 100ms 后 A 被踢出群（版本 11），同批到来 [A(被踢), B(正常)]：必须立即按版本 11 拒绝下标 0 的 A
        BatchMessageProcessingException ex = assertThrows(
                BatchMessageProcessingException.class,
                () -> listener.onMessage(List.of(
                        groupMsg("srv-2", "A", "crew"),
                        groupMsg("srv-3", "B", "crew"))),
                "已被踢出的 A 绝不能被旧版本缓存允许并贴上版本 11");
        assertEquals(0, ex.getFailedIndex());
        assertTrue(ex.isNonRetryable());
    }

    @Test
    void mutedSenderMustBeRejectedImmediatelyWithoutWaitingForLocalCacheTtl() {
        QueueAdapter queue = mock(QueueAdapter.class);
        GroupMembershipFacade groupFacade = mock(GroupMembershipFacade.class);
        ConversationSeqService seqs = mock(ConversationSeqService.class);
        when(seqs.allocateBatch(anyString(), anyInt()))
                .thenReturn(new ConversationSeqService.SeqBatch(new SequenceRange(1L, 1L)));
        IngressEventListener listener = new IngressEventListener(
                new MessageProducer(queue), new HistoryEventProducer(queue),
                groupFacade, seqs, new DefaultMessagePolicyEngine(),
                new GroupFanoutPlanner(200, 10, 524288),
                mock(ConversationStateStore.class),
                mock(UserMaxSeqPersistenceWriter.class),
                acquiredInbox(),
                mock(MessageHistoryRepository.class));
        ReflectionTestUtils.setField(listener, "conversationService", mock(ConversationService.class));

        GroupMessageSendPermissionResult allowedV1 = new GroupMessageSendPermissionResult();
        allowedV1.setGroupId("crew");
        allowedV1.setGroupType(GroupTypeEnum.SUPER_GROUP);
        allowedV1.setMembershipVersion(1L);
        allowedV1.setDecisions(List.of(
                GroupMessageSendPermissionDecision.of("A", GroupSendPermissionCode.ALLOWED, 0L)));

        GroupMessageSendPermissionResult mutedV2 = new GroupMessageSendPermissionResult();
        mutedV2.setGroupId("crew");
        mutedV2.setGroupType(GroupTypeEnum.SUPER_GROUP);
        mutedV2.setMembershipVersion(2L);
        mutedV2.setDecisions(List.of(
                GroupMessageSendPermissionDecision.of("A", GroupSendPermissionCode.MEMBER_MUTED,
                        System.currentTimeMillis() + 60_000L)));

        when(groupFacade.checkSendPermissions("crew", List.of("A"))).thenReturn(allowedV1, mutedV2);

        listener.onMessage(List.of(groupMsg("srv-a-1", "A", "crew")));

        BatchMessageProcessingException ex = assertThrows(
                BatchMessageProcessingException.class,
                () -> listener.onMessage(List.of(groupMsg("srv-a-2", "A", "crew"))),
                "禁言后紧接着的第二条消息必须立即拒绝，不得复用消费侧陈旧正授权缓存");
        assertEquals(0, ex.getFailedIndex());
        assertTrue(ex.isNonRetryable());
    }

    private static Message groupMsg(String serverMsgId, String senderId, String groupId) {
        Message msg = new Message();
        msg.setServerMsgId(serverMsgId);
        msg.setClientMsgId("cli-" + serverMsgId);
        msg.setSenderId(senderId);
        msg.setGroupId(groupId);
        msg.setChatType(ChatType.GROUP);
        msg.setContentType(ContentType.TEXT);
        msg.setContent("hi".getBytes(StandardCharsets.UTF_8));
        msg.setSendTime(System.currentTimeMillis());
        MessageOptions options = new MessageOptions();
        options.setNeedHistory(true);
        options.setNeedOnlinePush(true);
        options.setNeedUnreadCount(true);
        msg.setOptions(options);
        return msg;
    }

    private static IngressMessageInboxStore acquiredInbox() {
        IngressMessageInboxStore store = mock(IngressMessageInboxStore.class);
        when(store.claimBatch(anyList(), anyString(), anyLong())).thenAnswer(inv -> {
            List<IngressMessageInboxStore.ClaimRequest> reqs = inv.getArgument(0);
            long leaseUntil = inv.<Long>getArgument(2) + 30_000L;
            return reqs.stream()
                    .map(r -> new IngressMessageInboxStore.Claim(
                            r.key(), IngressMessageInboxStore.ClaimStatus.ACQUIRED, 0L, leaseUntil))
                    .toList();
        });
        when(store.bindSequences(anyList(), anyString())).thenAnswer(inv -> {
            List<IngressMessageInboxStore.SequenceBinding> bindings = inv.getArgument(0);
            Map<String, Long> res = new LinkedHashMap<>();
            bindings.forEach(b -> res.put(b.key(), b.proposedSeq()));
            return res;
        });
        return store;
    }
}
