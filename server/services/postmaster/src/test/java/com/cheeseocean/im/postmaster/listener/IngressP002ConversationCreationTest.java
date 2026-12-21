package com.cheeseocean.im.postmaster.listener;

import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.dto.conversation.ConversationIncrementalSyncResult;
import com.cheeseocean.im.common.api.dto.conversation.EnsureSingleConversationRequest;
import com.cheeseocean.im.common.api.dto.conversation.SetConversationRequest;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.MessageOptions;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.GroupSendPermissionCode;
import com.cheeseocean.im.common.api.enums.GroupTypeEnum;
import com.cheeseocean.im.common.api.enums.ReceiveOption;
import com.cheeseocean.im.common.api.event.GroupFanoutEvent;
import com.cheeseocean.im.common.api.group.GroupMemberPage;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionDecision;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionResult;
import com.cheeseocean.im.common.api.protocol.ProtoMessageMapper;
import com.cheeseocean.im.common.api.protocol.QueueMessageMapper;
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
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * P0-02 全量业务场景（01-24 + 撤回重放）及百万 DAU 调用次数对照验收测试。
 *
 * @author xxxcrel
 */
class IngressP002ConversationCreationTest {

    private static final long FIXED_SEND_TIME = 1_735_000_000_000L;

    @Test
    void scenario01FirstEffectiveSeq1CreatesBothViewsAndDiscoverable() {
        Harness h = new Harness(true);
        Message msg = privateMessage("srv-01", "u1", "u2");

        h.listener.onMessage(List.of(msg));

        assertEquals(1L, msg.getSeq());
        assertEquals(1, h.histories.size());
        assertEquals(1, h.deliveries.size());
        h.inbox.assertCompleted("srv-01");
        assertTrue(h.conversationService.getConversationIds("u1").contains("s:u1:u2"));
        assertTrue(h.conversationService.getConversationIds("u2").contains("s:u1:u2"));
        assertEquals(1, h.conversationService.insertLogCount("u1", "s:u1:u2"));
        assertEquals(1, h.conversationService.insertLogCount("u2", "s:u1:u2"));
        assertEquals(0, h.stateStore.getUnread("u1", "s:u1:u2"));
        assertEquals(1, h.stateStore.getUnread("u2", "s:u1:u2"));
    }

    @Test
    void scenario02FirstCommitFailureWithAbandonedSeqRetryGetsSeq2MustStillCreateBothConversations() {
        Harness h = new Harness(true);
        h.failNextCommitWastingSeq.set(true);

        Message msg = privateMessage("srv-02", "u1", "u2");
        assertThrows(IllegalStateException.class, () -> h.listener.onMessage(List.of(msg)));
        assertTrue(h.histories.isEmpty());
        assertTrue(h.deliveries.isEmpty());
        assertNull(h.conversationService.getConversation("u1", "s:u1:u2"));

        // 重试时 seq 分配器已推进至 2。
        h.listener.onMessage(List.of(copyProto(msg)));

        assertEquals(1, h.histories.size());
        assertEquals(2L, h.histories.get(0).seq());
        assertEquals(1, h.deliveries.size());
        assertEquals(2L, h.deliveries.get(0).payload().getSeq());
        h.inbox.assertCompleted("srv-02");
        assertNotNull(h.conversationService.getConversation("u1", "s:u1:u2"));
        assertNotNull(h.conversationService.getConversation("u2", "s:u1:u2"));
        assertEquals(1, h.conversationService.insertLogCount("u1", "s:u1:u2"));
        assertEquals(1, h.conversationService.insertLogCount("u2", "s:u1:u2"));
        assertEquals(2L, h.stateStore.getUserMaxSeq("u2", "s:u1:u2"));
    }

    @Test
    void scenario03AbandonedInitialSegmentFirstEffectiveSeq101MustCreateBothConversations() {
        Harness h = new Harness(true);
        h.nextSeqByConv.put("s:u1:u2", new AtomicLong(100L));

        h.listener.onMessage(List.of(privateMessage("srv-101", "u1", "u2")));

        assertEquals(101L, h.histories.get(0).seq());
        assertEquals(101L, h.deliveries.get(0).payload().getSeq());
        h.inbox.assertCompleted("srv-101");
        assertTrue(h.conversationService.getConversationIds("u1").contains("s:u1:u2"));
        assertTrue(h.conversationService.getConversationIds("u2").contains("s:u1:u2"));
        assertEquals(1, h.conversationService.insertLogCount("u1", "s:u1:u2"));
        assertEquals(1, h.conversationService.insertLogCount("u2", "s:u1:u2"));
    }

    @Test
    void scenario04HistoryCommitFailureRetryCommitsAndCreatesViews() {
        Harness h = new Harness(true);
        h.nextSeqByConv.put("s:u1:u2", new AtomicLong(1L));
        h.failNextHistory.set(true);

        Message msg = privateMessage("srv-04", "u1", "u2");
        assertThrows(IllegalStateException.class, () -> h.listener.onMessage(List.of(msg)));
        h.inbox.assertReleased("srv-04");
        assertNull(h.conversationService.getConversation("u1", "s:u1:u2"));
        assertTrue(h.deliveries.isEmpty());

        Message retry = copyProto(msg);
        h.listener.onMessage(List.of(retry));

        assertEquals(2L, retry.getSeq());
        assertEquals(1, h.histories.size());
        assertEquals(1, h.deliveries.size());
        assertNotNull(h.conversationService.getConversation("u1", "s:u1:u2"));
        assertNotNull(h.conversationService.getConversation("u2", "s:u1:u2"));
        assertEquals(1, h.conversationService.insertLogCount("u1", "s:u1:u2"));
        assertEquals(1, h.conversationService.insertLogCount("u2", "s:u1:u2"));
        h.inbox.assertCompleted("srv-04");
    }

    @Test
    void scenario05HistorySuccessCreateConversationFailureRetryCreatesViewsWithoutDoubleUnread() {
        Harness h = new Harness(true);
        h.nextSeqByConv.put("s:u1:u2", new AtomicLong(1L));
        h.conversationService.failBeforeWriteOnce.set(true);

        Message msg = privateMessage("srv-05", "u1", "u2");
        assertThrows(IllegalStateException.class, () -> h.listener.onMessage(List.of(msg)));
        assertEquals(1, h.histories.size());
        assertTrue(h.deliveries.isEmpty(), "建会话失败时不得发布 DELIVERY");
        assertNull(h.stateStore.getUserMaxSeq("u2", "s:u1:u2"), "建会话失败时不得提前暴露热水位");
        String tokenAfterFail05 = h.stateStore.getConversationViewReadyToken("s:u1:u2");
        assertTrue(tokenAfterFail05 == null
                || tokenAfterFail05.startsWith(ConversationStateStore.VIEW_PENDING_PROBE_PREFIX),
                "建会话失败时仅允许保留冷探针占位 P:*，绝不得标记就绪 R");
        h.inbox.assertReleased("srv-05");

        Message retry = copyProto(msg);
        h.listener.onMessage(List.of(retry));

        assertEquals(2L, retry.getSeq());
        assertEquals(1, h.deliveries.size());
        assertNotNull(h.conversationService.getConversation("u1", "s:u1:u2"));
        assertNotNull(h.conversationService.getConversation("u2", "s:u1:u2"));
        assertEquals(1, h.conversationService.insertLogCount("u1", "s:u1:u2"));
        assertEquals(1, h.conversationService.insertLogCount("u2", "s:u1:u2"));
        assertEquals(ConversationStateStore.VIEW_READY_VALUE, h.stateStore.getConversationViewReadyToken("s:u1:u2"));
        h.inbox.assertCompleted("srv-05");
    }

    @Test
    void scenario06CreateConversationSuccessButRpcResponseLostRetryIsIdempotent() {
        Harness h = new Harness(true);
        h.nextSeqByConv.put("s:u1:u2", new AtomicLong(1L));
        h.conversationService.failAfterWriteOnce.set(true);

        Message msg = privateMessage("srv-06", "u1", "u2");
        assertThrows(IllegalStateException.class, () -> h.listener.onMessage(List.of(msg)));
        assertNotNull(h.conversationService.getConversation("u1", "s:u1:u2"));
        assertNotNull(h.conversationService.getConversation("u2", "s:u1:u2"));
        assertEquals(1, h.conversationService.insertLogCount("u1", "s:u1:u2"));
        assertEquals(1, h.conversationService.insertLogCount("u2", "s:u1:u2"));
        String tokenAfterFail06 = h.stateStore.getConversationViewReadyToken("s:u1:u2");
        assertTrue(tokenAfterFail06 == null
                || tokenAfterFail06.startsWith(ConversationStateStore.VIEW_PENDING_PROBE_PREFIX),
                "RPC 响应丢失时仅允许保留冷探针占位 P:*，不得提前标记就绪 R");
        h.inbox.assertReleased("srv-06");

        // 重试时库中视图已存在：0 新增 INSERT 日志，正常补完热水位、DELIVERY 与 inbox。
        Message retry = copyProto(msg);
        h.listener.onMessage(List.of(retry));

        assertEquals(2L, retry.getSeq());
        assertEquals(1, h.conversationService.insertLogCount("u1", "s:u1:u2"));
        assertEquals(1, h.conversationService.insertLogCount("u2", "s:u1:u2"));
        assertEquals(1, h.deliveries.size());
        assertEquals(ConversationStateStore.VIEW_READY_VALUE, h.stateStore.getConversationViewReadyToken("s:u1:u2"));
        h.inbox.assertCompleted("srv-06");
    }

    @Test
    void scenario07CreateConversationSuccessDeliveryFailureRetryPreservesSingleInsertLogAndUnread() {
        Harness h = new Harness(true);
        h.failNextDelivery.set(true);

        Message msg = privateMessage("srv-07", "u1", "u2");
        assertThrows(IllegalStateException.class, () -> h.listener.onMessage(List.of(msg)));
        assertNotNull(h.conversationService.getConversation("u1", "s:u1:u2"));
        assertNotNull(h.conversationService.getConversation("u2", "s:u1:u2"));
        assertEquals(1, h.stateStore.getUnread("u2", "s:u1:u2"));
        h.inbox.assertReleased("srv-07");

        Message retry = copyProto(msg);
        h.listener.onMessage(List.of(retry));

        assertEquals(1L, retry.getSeq());
        assertEquals(1, h.deliveries.size());
        assertEquals(1, h.conversationService.insertLogCount("u1", "s:u1:u2"));
        assertEquals(1, h.conversationService.insertLogCount("u2", "s:u1:u2"));
        assertEquals(1, h.stateStore.getUnread("u2", "s:u1:u2"), "重放不得重复增加接收方未读数");
        h.inbox.assertCompleted("srv-07");
    }

    @Test
    void scenario08BothSidesConcurrentlySendFirstMessageProducesSingleViewAndSingleInsertLogEach() throws Exception {
        Harness h = new Harness(true);
        h.nextSeqByConv.put("s:u1:u2", new AtomicLong(1L));
        CountDownLatch barrier = new CountDownLatch(2);
        h.conversationService.ensureBarrier = barrier;

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> f1 = pool.submit(() -> h.listener.onMessage(List.of(privateMessage("srv-08-a", "u1", "u2"))));
            Future<?> f2 = pool.submit(() -> h.listener.onMessage(List.of(privateMessage("srv-08-b", "u2", "u1"))));
            f1.get(5, TimeUnit.SECONDS);
            f2.get(5, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertEquals(2, h.deliveries.size());
        assertNotNull(h.conversationService.getConversation("u1", "s:u1:u2"));
        assertNotNull(h.conversationService.getConversation("u2", "s:u1:u2"));
        assertEquals(1, h.conversationService.insertLogCount("u1", "s:u1:u2"));
        assertEquals(1, h.conversationService.insertLogCount("u2", "s:u1:u2"));
    }

    @Test
    void scenario09MultiThreadedRepeatedCreationOfSameConversationProducesExactlyOneInsertLogEach() throws Exception {
        Harness h = new Harness(true);
        int threads = 8;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                final int idx = i;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await(5, TimeUnit.SECONDS);
                    EnsureSingleConversationRequest req = new EnsureSingleConversationRequest();
                    req.setSenderId(idx % 2 == 0 ? "u1" : "u2");
                    req.setReceiverId(idx % 2 == 0 ? "u2" : "u1");
                    req.setConversationId("s:u1:u2");
                    req.setConversationType(ChatType.PRIVATE.getCode());
                    req.setTriggerSeq(10L + idx);
                    h.conversationService.ensureSingleChatConversations(List.of(req));
                    return null;
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            for (Future<?> f : futures) {
                f.get(5, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertEquals(1, h.conversationService.insertLogCount("u1", "s:u1:u2"));
        assertEquals(1, h.conversationService.insertLogCount("u2", "s:u1:u2"));
    }

    @Test
    void scenario10SenderHasConversationReceiverMissingMustRepairMissingSideOnly() {
        Harness h = new Harness(true);
        h.conversationService.seedView("u1", "s:u1:u2", ChatType.PRIVATE.getCode(), "u2");
        h.nextSeqByConv.put("s:u1:u2", new AtomicLong(10L));

        h.listener.onMessage(List.of(privateMessage("srv-10", "u1", "u2")));

        assertNotNull(h.conversationService.getConversation("u1", "s:u1:u2"));
        assertNotNull(h.conversationService.getConversation("u2", "s:u1:u2"));
        assertEquals(0, h.conversationService.insertLogCount("u1", "s:u1:u2"));
        assertEquals(1, h.conversationService.insertLogCount("u2", "s:u1:u2"));
    }

    @Test
    void scenario11ReceiverHasConversationSenderMissingMustRepairMissingSideOnly() {
        Harness h = new Harness(true);
        h.conversationService.seedView("u2", "s:u1:u2", ChatType.PRIVATE.getCode(), "u1");
        h.nextSeqByConv.put("s:u1:u2", new AtomicLong(10L));

        h.listener.onMessage(List.of(privateMessage("srv-11", "u1", "u2")));

        assertNotNull(h.conversationService.getConversation("u1", "s:u1:u2"));
        assertNotNull(h.conversationService.getConversation("u2", "s:u1:u2"));
        assertEquals(1, h.conversationService.insertLogCount("u1", "s:u1:u2"));
        assertEquals(0, h.conversationService.insertLogCount("u2", "s:u1:u2"));
    }

    @Test
    void scenario12BothSidesAlreadyExistSkipsWriteAndSubsequentHotMessageSkipsRpc() {
        Harness h = new Harness(true);
        h.conversationService.seedView("u1", "s:u1:u2", ChatType.PRIVATE.getCode(), "u2");
        h.conversationService.seedView("u2", "s:u1:u2", ChatType.PRIVATE.getCode(), "u1");
        h.nextSeqByConv.put("s:u1:u2", new AtomicLong(20L));

        // 首次冷命中：1 次 RPC 核验，0 次 DB 写入，0 条 INSERT 日志，回填 conv:view_ready。
        h.listener.onMessage(List.of(privateMessage("srv-12a", "u1", "u2")));
        assertEquals(1, h.conversationService.ensureSingleRpcCalls.get());
        assertEquals(0, h.conversationService.dbWriteCount.get());
        assertEquals(0, h.conversationService.insertLogCount("u1", "s:u1:u2"));
        assertEquals(0, h.conversationService.insertLogCount("u2", "s:u1:u2"));

        // 后续热消息：0 次 Dubbo RPC，0 次 DB 查询。
        h.listener.onMessage(List.of(privateMessage("srv-12b", "u1", "u2")));
        assertEquals(1, h.conversationService.ensureSingleRpcCalls.get(), "热会话不得再触发 Dubbo RPC");
        assertEquals(1, h.conversationService.dbQueryCount.get(), "热会话不得再查询数据库");
    }

    @Test
    void scenario13NormalGroupFirstEffectiveSeqGreaterThanOneMustCreateMemberConversations() {
        Harness h = new Harness(true);
        h.nextSeqByConv.put("g:crew", new AtomicLong(100L));
        h.groupMembers.put("crew", List.of("u1", "u2", "u3"));

        h.listener.onMessage(List.of(groupMessage("srv-g101", "crew", "u1", false)));

        assertEquals(1, h.fanouts.size());
        assertTrue(h.fanouts.get(0).isCreateConversation());
        h.fanoutWorker.handle(h.fanouts.get(0));
        for (String member : List.of("u1", "u2", "u3")) {
            assertNotNull(h.conversationService.getConversation(member, "g:crew"));
            assertEquals(1, h.conversationService.insertLogCount(member, "g:crew"));
        }
        assertEquals(
                ConversationStateStore.groupViewReadyValue(1L),
                h.stateStore.getConversationViewReadyToken("g:crew"));

        // 第二条群消息：ingress 直接读到就绪标记，createConversation=false，fanout 零建会话 RPC。
        int rpcBefore = h.conversationService.ensureGroupRpcCalls.get();
        h.listener.onMessage(List.of(groupMessage("srv-g102", "crew", "u1", false)));
        assertFalse(h.fanouts.get(1).isCreateConversation());
        h.fanoutWorker.handle(h.fanouts.get(1));
        assertEquals(rpcBefore, h.conversationService.ensureGroupRpcCalls.get());
    }

    @Test
    void scenario14NormalGroupPartialMembersExistRepairsOnlyMissingMembers() {
        Harness h = new Harness(true);
        h.nextSeqByConv.put("g:crew", new AtomicLong(50L));
        h.groupMembers.put("crew", List.of("u1", "u2", "u3", "u4"));
        h.conversationService.seedView("u1", "g:crew", ChatType.GROUP.getCode(), "crew");
        h.conversationService.seedView("u2", "g:crew", ChatType.GROUP.getCode(), "crew");

        h.listener.onMessage(List.of(groupMessage("srv-g51", "crew", "u1", false)));
        h.fanoutWorker.handle(h.fanouts.get(0));

        assertEquals(0, h.conversationService.insertLogCount("u1", "g:crew"));
        assertEquals(0, h.conversationService.insertLogCount("u2", "g:crew"));
        assertEquals(1, h.conversationService.insertLogCount("u3", "g:crew"));
        assertEquals(1, h.conversationService.insertLogCount("u4", "g:crew"));
    }

    @Test
    void scenario15GroupFanoutPartialPageFailureReplayCompletesAllMembersWithoutDuplicateLogs() {
        Harness h = new Harness(true, 2);
        h.nextSeqByConv.put("g:crew", new AtomicLong(10L));
        h.groupMembers.put("crew", List.of("u1", "u2", "u3", "u4"));

        h.listener.onMessage(List.of(groupMessage("srv-g11", "crew", "u1", false)));
        GroupFanoutEvent event = h.fanouts.get(0);
        assertTrue(event.isCreateConversation());

        // 第 1 页 (u1, u2) 成功并 checkpoint，第 2 页 (u3, u4) 建会话失败。
        h.conversationService.failGroupOnCallNumber.set(2);
        assertThrows(IllegalStateException.class, () -> h.fanoutWorker.handle(event));
        assertNotNull(h.conversationService.getConversation("u1", "g:crew"));
        assertNotNull(h.conversationService.getConversation("u2", "g:crew"));
        assertNull(h.conversationService.getConversation("u3", "g:crew"));
        String tokenAfterFail15 = h.stateStore.getConversationViewReadyToken("g:crew");
        assertTrue(tokenAfterFail15 == null
                || tokenAfterFail15.startsWith(ConversationStateStore.VIEW_PENDING_PROBE_PREFIX),
                "部分页失败不得提前标记就绪 R:<v>");

        // 重放同一 fanout 事件：从第 2 页恢复补建 u3/u4，不重复写 u1/u2 INSERT 日志。
        h.fanoutWorker.handle(event);
        for (String member : List.of("u1", "u2", "u3", "u4")) {
            assertNotNull(h.conversationService.getConversation(member, "g:crew"));
            assertEquals(1, h.conversationService.insertLogCount(member, "g:crew"));
        }
    }

    @Test
    void scenario16SuperGroupForbidsPerMemberWriteFanoutAndConversationCreation() {
        Harness h = new Harness(true);
        h.groupTypes.put("mega", GroupTypeEnum.SUPER_GROUP);
        h.nextSeqByConv.put("g:mega", new AtomicLong(50L));

        h.listener.onMessage(List.of(groupMessage("srv-sg51", "mega", "u1", false)));

        assertEquals(1, h.histories.size());
        assertEquals(51L, h.histories.get(0).seq());
        assertTrue(h.fanouts.isEmpty(), "超级群禁止发布写扩散 GROUP_FANOUT");
        assertTrue(h.deliveries.isEmpty(), "超级群禁止逐成员 DELIVERY");
        assertEquals(0, h.conversationService.ensureSingleRpcCalls.get());
        assertEquals(0, h.conversationService.ensureGroupRpcCalls.get());
    }

    @Test
    void scenario17NotificationMessagesAndFlaggedPrivateGroupPreserveExistingSemantics() {
        Harness h = new Harness(true);
        h.nextSeqByConv.put("n:u2", new AtomicLong(10L));
        h.nextSeqByConv.put("ng:crew", new AtomicLong(10L));
        h.groupMembers.put("crew", List.of("u1", "u2"));

        Message pureNotif = notificationMessage("srv-n11", "sys", "u2");
        Message flaggedPrivate = privateMessage("srv-pn12", "u1", "u2");
        flaggedPrivate.getOptions().setNotification(true);
        Message flaggedGroup = groupMessage("srv-gn11", "crew", "u1", true);

        h.listener.onMessage(List.of(pureNotif, copyProto(flaggedPrivate), flaggedGroup));

        assertEquals(0, h.conversationService.ensureSingleRpcCalls.get(), "n: 通知与带 notification 标志的单聊不创建单聊视图");
        assertNull(h.conversationService.getConversation("u2", "n:u2"));
        assertEquals(1, h.fanouts.size());
        assertEquals("ng:crew", h.fanouts.get(0).getConversationId());
        assertTrue(h.fanouts.get(0).isCreateConversation(), "普通群 ng: 通知在 seq>1 时仍通过 fanout 补建视图");
        h.fanoutWorker.handle(h.fanouts.get(0));
        assertNotNull(h.conversationService.getConversation("u1", "ng:crew"));
        assertNotNull(h.conversationService.getConversation("u2", "ng:crew"));
    }

    @Test
    void scenario18TransientMessagesAndSenderSyncVariantsPreserveExistingSemantics() {
        Harness h = new Harness(true);
        Message transientMsg = privateMessage("srv-t1", "u1", "u2");
        transientMsg.getOptions().setNeedHistory(false);
        h.listener.onMessage(List.of(copyProto(transientMsg)));

        assertTrue(h.histories.isEmpty());
        assertEquals(1, h.deliveries.size());
        assertEquals(0, h.conversationService.ensureSingleRpcCalls.get(), "瞬时消息不得创建会话视图");

        // 正常持久化单聊消息保持双方单聊会话创建语义。
        h.nextSeqByConv.put("s:u3:u4", new AtomicLong(5L));
        Message persistedPrivate = privateMessage("srv-ss-default", "u3", "u4");
        h.listener.onMessage(List.of(copyProto(persistedPrivate)));
        assertNotNull(h.conversationService.getConversation("u3", "s:u3:u4"));
        assertNotNull(h.conversationService.getConversation("u4", "s:u3:u4"));
    }

    @Test
    void scenario19DeletedConversationBlocksOldReplayResurrectionAndRecreatesOnNewMessage() {
        Harness h = new Harness(true);
        Message m1 = privateMessage("srv-19-1", "u1", "u2");
        Message m2 = privateMessage("srv-19-2", "u1", "u2");
        h.listener.onMessage(List.of(m1, m2));
        assertEquals(2L, h.stateStore.getUserMaxSeq("u2", "s:u1:u2"));

        // u2 主动删除会话（记录删除水位 maxSeq=2 并写入 D:<uuid> 失效标记）。
        h.conversationService.deleteConversation("u2", "s:u1:u2");
        assertNull(h.conversationService.getConversation("u2", "s:u1:u2"));
        assertTrue(h.stateStore.getConversationViewReadyToken("s:u1:u2").startsWith("D:"));

        // 模拟 inbox 过期后旧消息 seq=1 通过已持久化历史重放：不得复活 u2 已删除会话。
        h.inbox.states.clear();
        Message oldReplay = copyProto(m1);
        oldReplay.setSendTime(FIXED_SEND_TIME - 600_000L);
        h.listener.onMessage(List.of(oldReplay));

        assertEquals(1L, oldReplay.getSeq());
        assertNull(h.conversationService.getConversation("u2", "s:u1:u2"), "旧消息重放不得复活已删除会话");
        assertFalse(ConversationStateStore.VIEW_READY_VALUE.equals(
                h.stateStore.getConversationViewReadyToken("s:u1:u2")),
                "缺失侧被抑制时不得误标为全员就绪");

        // 删除后收到真正的新消息 seq=3：必须重建 u2 会话，u1 不新增 INSERT 日志。
        h.listener.onMessage(List.of(privateMessage("srv-19-3", "u1", "u2")));
        assertNotNull(h.conversationService.getConversation("u2", "s:u1:u2"));
        assertEquals(1, h.conversationService.insertLogCount("u1", "s:u1:u2"));
        assertEquals(2, h.conversationService.insertLogCount("u2", "s:u1:u2"));
        assertEquals(ConversationStateStore.VIEW_READY_VALUE,
                h.stateStore.getConversationViewReadyToken("s:u1:u2"));
    }

    @Test
    void scenario20ClearedConversationOldReplayPreservesMinSeqAndBlocksResurrection() {
        Harness h = new Harness(true);
        Message m1 = privateMessage("srv-20-1", "u1", "u2");
        Message m2 = privateMessage("srv-20-2", "u1", "u2");
        h.listener.onMessage(List.of(m1, m2));

        // u2 清空历史（minSeq=2），保留视图，再重放旧消息 seq=1。
        h.conversationService.setMinSeq("u2", "s:u1:u2", 2L);
        h.inbox.states.clear();

        Message oldReplay = copyProto(m1);
        oldReplay.setSendTime(FIXED_SEND_TIME - 600_000L);
        h.listener.onMessage(List.of(oldReplay));
        assertEquals(2L, h.conversationService.getMinSeq("u2", "s:u1:u2"));
        assertEquals(1, h.conversationService.insertLogCount("u2", "s:u1:u2"));

        // 清空后再删除，重放旧消息 seq=1 同样不得复活且 minSeq 保持 2。
        h.conversationService.deleteConversation("u2", "s:u1:u2");
        h.inbox.states.clear();
        h.listener.onMessage(List.of(copyProto(oldReplay)));
        assertNull(h.conversationService.getConversation("u2", "s:u1:u2"));
        assertEquals(2L, h.conversationService.getMinSeq("u2", "s:u1:u2"));
    }

    @Test
    void scenario21ExistingDraftPinnedMuteSettingsNeverOverwritten() {
        Harness h = new Harness(true);
        UserConversation u1View = h.conversationService.seedView("u1", "s:u1:u2", ChatType.PRIVATE.getCode(), "u2");
        u1View.setPinned(true);
        u1View.setReceiveOpt(ReceiveOption.DO_NOT_DISTURB.getCode());
        u1View.setAttachedInfo("{\"draft\":\"unsent text\"}");
        h.nextSeqByConv.put("s:u1:u2", new AtomicLong(5L));

        h.listener.onMessage(List.of(privateMessage("srv-21", "u1", "u2")));

        UserConversation after = h.conversationService.getConversation("u1", "s:u1:u2");
        assertTrue(after.isPinned());
        assertEquals(ReceiveOption.DO_NOT_DISTURB.getCode(), after.getReceiveOpt());
        assertEquals("{\"draft\":\"unsent text\"}", after.getAttachedInfo());
        assertNotNull(h.conversationService.getConversation("u2", "s:u1:u2"));
    }

    @Test
    void scenario22RedisAndCacheLossSafelyReverifiesIdempotentlyAndRewarmsCache() {
        Harness h = new Harness(true);
        h.nextSeqByConv.put("s:u1:u2", new AtomicLong(1L));
        h.listener.onMessage(List.of(privateMessage("srv-22-1", "u1", "u2")));
        assertEquals(1, h.conversationService.insertLogCount("u1", "s:u1:u2"));
        assertEquals(1, h.conversationService.insertLogCount("u2", "s:u1:u2"));

        // 模拟 Redis 全量清空。
        h.stateStore.clearAll();
        assertNull(h.stateStore.getConversationViewReadyToken("s:u1:u2"));

        // 下一条消息自动经 postbook 幂等复核（0 写库、0 新 INSERT 日志）并重建就绪缓存。
        int writesBefore = h.conversationService.dbWriteCount.get();
        h.listener.onMessage(List.of(privateMessage("srv-22-2", "u1", "u2")));
        assertEquals(writesBefore, h.conversationService.dbWriteCount.get());
        assertEquals(1, h.conversationService.insertLogCount("u1", "s:u1:u2"));
        assertEquals(1, h.conversationService.insertLogCount("u2", "s:u1:u2"));
        assertEquals(ConversationStateStore.VIEW_READY_VALUE,
                h.stateStore.getConversationViewReadyToken("s:u1:u2"));

        // 缓存恢复后再次发送：零 Dubbo RPC。
        int rpcAfterRewarm = h.conversationService.ensureSingleRpcCalls.get();
        h.listener.onMessage(List.of(privateMessage("srv-22-3", "u1", "u2")));
        assertEquals(rpcAfterRewarm, h.conversationService.ensureSingleRpcCalls.get());
    }

    @Test
    void scenario23CrossConversationInterleavedBatchMergesIntoSingleBatchedRpc() {
        Harness h = new Harness(true);
        h.nextSeqByConv.put("s:u1:u2", new AtomicLong(10L));
        h.nextSeqByConv.put("s:u3:u4", new AtomicLong(20L));
        h.nextSeqByConv.put("s:u5:u6", new AtomicLong(30L));

        List<Message> batch = List.of(
                privateMessage("srv-23-1", "u1", "u2"),
                privateMessage("srv-23-2", "u3", "u4"),
                privateMessage("srv-23-3", "u1", "u2"),
                privateMessage("srv-23-4", "u5", "u6"),
                privateMessage("srv-23-5", "u3", "u4"));
        h.listener.onMessage(batch);

        assertEquals(1, h.conversationService.ensureSingleRpcCalls.get(), "跨会话批次必须合并为单次批量 RPC");
        assertEquals(3, h.conversationService.lastEnsureSingleBatchSize.get(), "同会话多条消息应按会话去重合并");
        for (String[] pair : List.of(
                new String[]{"u1", "u2", "s:u1:u2"},
                new String[]{"u3", "u4", "s:u3:u4"},
                new String[]{"u5", "u6", "s:u5:u6"})) {
            assertNotNull(h.conversationService.getConversation(pair[0], pair[2]));
            assertNotNull(h.conversationService.getConversation(pair[1], pair[2]));
            assertEquals(1, h.conversationService.insertLogCount(pair[0], pair[2]));
            assertEquals(1, h.conversationService.insertLogCount(pair[1], pair[2]));
        }
    }

    @Test
    void scenario24BatchWithDuplicateAndDeterministicConflictPreservesP001AndCreatesPrefixConversation() {
        Harness h = new Harness(true);
        h.nextSeqByConv.put("s:u1:u2", new AtomicLong(1L));
        h.nextSeqByConv.put("s:u3:u4", new AtomicLong(1L));

        // 预先完成 conflict-b。
        h.listener.onMessage(List.of(privateMessage("conflict-b", "u3", "u4")));

        Message prefixA = privateMessage("srv-a", "u1", "u2");
        Message prefixADup = copyProto(prefixA);
        Message conflictingB = privateMessage("conflict-b", "u3", "u4");
        conflictingB.setContent("tampered".getBytes());
        Message trailingC = privateMessage("srv-c", "u5", "u6");

        BatchMessageProcessingException ex = assertThrows(
                BatchMessageProcessingException.class,
                () -> h.listener.onMessage(List.of(prefixA, prefixADup, conflictingB, trailingC)));

        assertEquals(2, ex.getFailedIndex(), "必须保留 P0-01 原始冲突下标 2");
        assertTrue(ex.isNonRetryable());
        h.inbox.assertCompleted("srv-a");
        assertNotNull(h.conversationService.getConversation("u1", "s:u1:u2"), "前序 A 即使 seq=2 也必须建好会话");
        assertNotNull(h.conversationService.getConversation("u2", "s:u1:u2"));
        assertNull(h.conversationService.getConversation("u5", "s:u5:u6"), "冲突后的 C 不得提前执行");

        // 后项 C 重放时正常完成并建好会话。
        h.listener.onMessage(List.of(trailingC));
        assertNotNull(h.conversationService.getConversation("u5", "s:u5:u6"));
        assertNotNull(h.conversationService.getConversation("u6", "s:u5:u6"));
    }

    @Test
    void scenario25RevokedMessageReplayDoesNotResurrectDeletedConversationOrIncreaseUnread() {
        Harness h = new Harness(true);
        Message m1 = privateMessage("srv-rev-1", "u1", "u2");
        h.listener.onMessage(List.of(m1));
        assertEquals(1, h.stateStore.getUnread("u2", "s:u1:u2"));

        // 消息撤回后失效接收方热未读，用户 u2 删除会话。
        h.stateStore.invalidateUnread("u2", "s:u1:u2");
        h.conversationService.deleteConversation("u2", "s:u1:u2");

        // 已撤回消息通过历史重放：复用 seq=1、不复活 u2 会话、不恢复虚假热未读。
        h.inbox.states.clear();
        h.revokedServerMsgIds.add("srv-rev-1");
        Message replay = copyProto(m1);
        replay.setSendTime(FIXED_SEND_TIME - 600_000L);
        h.listener.onMessage(List.of(replay));

        assertEquals(1L, replay.getSeq());
        assertNull(h.conversationService.getConversation("u2", "s:u1:u2"));
        assertNull(h.stateStore.getUnreadOrNull("u2", "s:u1:u2"));
    }

    @Test
    void benchmarkMillionDauCallCountsAcrossAllSixWorkloads() {
        // 1) 单条热会话消息
        Harness h1 = new Harness(true);
        h1.listener.onMessage(List.of(privateMessage("warm-1", "u1", "u2")));
        h1.resetCounters();
        h1.listener.onMessage(List.of(privateMessage("hot-1", "u1", "u2")));
        assertEquals(0, h1.conversationService.ensureSingleRpcCalls.get());
        assertEquals(0, h1.conversationService.dbQueryCount.get());
        assertEquals(0, h1.conversationService.dbWriteCount.get());
        assertEquals(1, h1.stateStore.viewReadyGetCalls.get());
        assertEquals(0, h1.stateStore.viewReadyMarkCalls.get());
        System.out.printf("PERF_P002 single_hot: dubbo=%d redisReadyGet=%d redisReadyMark=%d dbQuery=%d dbWrite=%d verLog=%d%n",
                h1.conversationService.ensureSingleRpcCalls.get(),
                h1.stateStore.viewReadyGetCalls.get(),
                h1.stateStore.viewReadyMarkCalls.get(),
                h1.conversationService.dbQueryCount.get(),
                h1.conversationService.dbWriteCount.get(),
                h1.conversationService.totalInsertLogs.get());

        // 2) 同一会话 50 / 200 / 500 条（冷首发 + 热稳态）
        for (int size : new int[]{50, 200, 500}) {
            Harness hSameCold = new Harness(true);
            hSameCold.nextSeqByConv.put("s:u1:u2", new AtomicLong(10L));
            List<Message> coldBatch = new ArrayList<>(size);
            for (int i = 0; i < size; i++) {
                coldBatch.add(privateMessage("same-cold-" + size + "-" + i, "u1", "u2"));
            }
            hSameCold.listener.onMessage(coldBatch);
            assertEquals(1, hSameCold.conversationService.ensureSingleRpcCalls.get());
            assertEquals(2, hSameCold.conversationService.totalInsertLogs.get());

            hSameCold.resetCounters();
            List<Message> hotBatch = new ArrayList<>(size);
            for (int i = 0; i < size; i++) {
                hotBatch.add(privateMessage("same-hot-" + size + "-" + i, "u1", "u2"));
            }
            hSameCold.listener.onMessage(hotBatch);
            assertEquals(0, hSameCold.conversationService.ensureSingleRpcCalls.get());
            assertEquals(0, hSameCold.conversationService.dbQueryCount.get());
            assertEquals(1, hSameCold.stateStore.viewReadyGetCalls.get());
            System.out.printf("PERF_P002 same_conv_%d_hot: dubbo=%d redisReadyGet=%d dbQuery=%d dbWrite=%d verLog=%d%n",
                    size,
                    hSameCold.conversationService.ensureSingleRpcCalls.get(),
                    hSameCold.stateStore.viewReadyGetCalls.get(),
                    hSameCold.conversationService.dbQueryCount.get(),
                    hSameCold.conversationService.dbWriteCount.get(),
                    hSameCold.conversationService.totalInsertLogs.get());
        }

        // 3) 500 条消息分布在 10 个会话（冷首发 vs 热稳态）
        Harness h10 = new Harness(true);
        List<Message> cold10 = new ArrayList<>(500);
        for (int i = 0; i < 500; i++) {
            int c = i % 10;
            cold10.add(privateMessage("c10-cold-" + i, "a" + c, "b" + c));
        }
        h10.listener.onMessage(cold10);
        assertEquals(1, h10.conversationService.ensureSingleRpcCalls.get());
        assertEquals(10, h10.conversationService.lastEnsureSingleBatchSize.get());
        assertEquals(20, h10.conversationService.totalInsertLogs.get());
        System.out.printf("PERF_P002 500_across_10_cold: dubbo=%d mergedConvs=%d redisReadyGet=%d redisReadyMark=%d dbQuery=%d dbWrite=%d verLog=%d%n",
                h10.conversationService.ensureSingleRpcCalls.get(),
                h10.conversationService.lastEnsureSingleBatchSize.get(),
                h10.stateStore.viewReadyGetCalls.get(),
                h10.stateStore.viewReadyMarkCalls.get(),
                h10.conversationService.dbQueryCount.get(),
                h10.conversationService.dbWriteCount.get(),
                h10.conversationService.totalInsertLogs.get());

        h10.resetCounters();
        List<Message> hot10 = new ArrayList<>(500);
        for (int i = 0; i < 500; i++) {
            int c = i % 10;
            hot10.add(privateMessage("c10-hot-" + i, "a" + c, "b" + c));
        }
        h10.listener.onMessage(hot10);
        assertEquals(0, h10.conversationService.ensureSingleRpcCalls.get());
        assertEquals(1, h10.stateStore.viewReadyGetCalls.get());
        assertEquals(0, h10.conversationService.dbQueryCount.get());
        System.out.printf("PERF_P002 500_across_10_hot: dubbo=%d redisReadyGet=%d dbQuery=%d dbWrite=%d verLog=%d%n",
                h10.conversationService.ensureSingleRpcCalls.get(),
                h10.stateStore.viewReadyGetCalls.get(),
                h10.conversationService.dbQueryCount.get(),
                h10.conversationService.dbWriteCount.get(),
                h10.conversationService.totalInsertLogs.get());

        // 4) 500 条消息分布在 500 个会话（冷首发 vs 热稳态）
        Harness h500 = new Harness(true);
        List<Message> cold500 = new ArrayList<>(500);
        for (int i = 0; i < 500; i++) {
            cold500.add(privateMessage("c500-cold-" + i, "s" + i, "r" + i));
        }
        h500.listener.onMessage(cold500);
        assertEquals(1, h500.conversationService.ensureSingleRpcCalls.get());
        assertEquals(500, h500.conversationService.lastEnsureSingleBatchSize.get());
        assertEquals(1000, h500.conversationService.totalInsertLogs.get());
        System.out.printf("PERF_P002 500_across_500_cold: dubbo=%d mergedConvs=%d redisReadyGet=%d redisReadyMark=%d dbQuery=%d dbWrite=%d verLog=%d%n",
                h500.conversationService.ensureSingleRpcCalls.get(),
                h500.conversationService.lastEnsureSingleBatchSize.get(),
                h500.stateStore.viewReadyGetCalls.get(),
                h500.stateStore.viewReadyMarkCalls.get(),
                h500.conversationService.dbQueryCount.get(),
                h500.conversationService.dbWriteCount.get(),
                h500.conversationService.totalInsertLogs.get());

        h500.resetCounters();
        List<Message> hot500 = new ArrayList<>(500);
        for (int i = 0; i < 500; i++) {
            hot500.add(privateMessage("c500-hot-" + i, "s" + i, "r" + i));
        }
        h500.listener.onMessage(hot500);
        assertEquals(0, h500.conversationService.ensureSingleRpcCalls.get());
        assertEquals(1, h500.stateStore.viewReadyGetCalls.get());
        assertEquals(0, h500.conversationService.dbQueryCount.get());
        System.out.printf("PERF_P002 500_across_500_hot: dubbo=%d redisReadyGet=%d dbQuery=%d dbWrite=%d verLog=%d%n",
                h500.conversationService.ensureSingleRpcCalls.get(),
                h500.stateStore.viewReadyGetCalls.get(),
                h500.conversationService.dbQueryCount.get(),
                h500.conversationService.dbWriteCount.get(),
                h500.conversationService.totalInsertLogs.get());

        // 5) 首次创建的 500 人普通群（seq=101 > 1）& 6) 已存在的 500 人普通群持续发送
        Harness hGroup = new Harness(true, 500);
        List<String> members500 = new ArrayList<>(500);
        for (int i = 0; i < 500; i++) {
            members500.add("gm-" + i);
        }
        hGroup.groupMembers.put("g500", members500);
        hGroup.nextSeqByConv.put("g:g500", new AtomicLong(100L));

        hGroup.listener.onMessage(List.of(groupMessage("g500-first", "g500", "gm-0", false)));
        assertTrue(hGroup.fanouts.get(0).isCreateConversation());
        hGroup.fanoutWorker.handle(hGroup.fanouts.get(0));
        assertEquals(1, hGroup.conversationService.ensureGroupRpcCalls.get());
        assertEquals(500, hGroup.conversationService.totalInsertLogs.get());
        System.out.printf("PERF_P002 group_500_first: dubbo=%d redisReadyGet=%d redisReadyMark=%d dbQuery=%d dbWrite=%d verLog=%d%n",
                hGroup.conversationService.ensureGroupRpcCalls.get(),
                hGroup.stateStore.viewReadyGetCalls.get(),
                hGroup.stateStore.viewReadyMarkCalls.get(),
                hGroup.conversationService.dbQueryCount.get(),
                hGroup.conversationService.dbWriteCount.get(),
                hGroup.conversationService.totalInsertLogs.get());

        hGroup.resetCounters();
        hGroup.fanouts.clear();
        for (int i = 0; i < 10; i++) {
            hGroup.listener.onMessage(List.of(groupMessage("g500-hot-" + i, "g500", "gm-0", false)));
        }
        assertTrue(hGroup.fanouts.stream().noneMatch(GroupFanoutEvent::isCreateConversation));
        hGroup.fanouts.forEach(hGroup.fanoutWorker::handle);
        assertEquals(0, hGroup.conversationService.ensureGroupRpcCalls.get());
        assertEquals(0, hGroup.conversationService.dbQueryCount.get());
        assertEquals(0, hGroup.conversationService.dbWriteCount.get());
        System.out.printf("PERF_P002 group_500_hot_10msgs: dubbo=%d redisReadyGet=%d dbQuery=%d dbWrite=%d verLog=%d%n",
                hGroup.conversationService.ensureGroupRpcCalls.get(),
                hGroup.stateStore.viewReadyGetCalls.get(),
                hGroup.conversationService.dbQueryCount.get(),
                hGroup.conversationService.dbWriteCount.get(),
                hGroup.conversationService.totalInsertLogs.get());
    }

    private static Message privateMessage(String serverMsgId, String senderId, String receiverId) {
        Message msg = new Message();
        msg.setServerMsgId(serverMsgId);
        msg.setClientMsgId("c-" + serverMsgId);
        msg.setSenderId(senderId);
        msg.setReceiverId(receiverId);
        msg.setChatType(ChatType.PRIVATE);
        msg.setContentType(ContentType.TEXT);
        msg.setContent(("body-" + serverMsgId).getBytes());
        msg.setSendTime(FIXED_SEND_TIME);
        MessageOptions options = new MessageOptions();
        options.setNeedHistory(true);
        options.setNeedOnlinePush(true);
        options.setNeedUnreadCount(true);
        options.setNotification(false);
        msg.setOptions(options);
        return copyProto(msg);
    }

    private static Message notificationMessage(String serverMsgId, String senderId, String receiverId) {
        Message msg = new Message();
        msg.setServerMsgId(serverMsgId);
        msg.setClientMsgId("c-" + serverMsgId);
        msg.setSenderId(senderId);
        msg.setReceiverId(receiverId);
        msg.setChatType(ChatType.NOTIFICATION);
        msg.setContentType(ContentType.SYSTEM_NOTIFY);
        msg.setContent(("notif-" + serverMsgId).getBytes());
        msg.setSendTime(FIXED_SEND_TIME);
        MessageOptions options = new MessageOptions();
        options.setNeedHistory(true);
        options.setNeedOnlinePush(true);
        options.setNeedUnreadCount(false);
        options.setNotification(true);
        msg.setOptions(options);
        return copyProto(msg);
    }

    private static Message groupMessage(String serverMsgId, String groupId, String senderId, boolean notification) {
        Message msg = new Message();
        msg.setServerMsgId(serverMsgId);
        msg.setClientMsgId("c-" + serverMsgId);
        msg.setSenderId(senderId);
        msg.setGroupId(groupId);
        msg.setChatType(ChatType.GROUP);
        msg.setContentType(ContentType.TEXT);
        msg.setContent(("gbody-" + serverMsgId).getBytes());
        msg.setSendTime(FIXED_SEND_TIME);
        MessageOptions options = new MessageOptions();
        options.setNeedHistory(true);
        options.setNeedOnlinePush(true);
        options.setNeedUnreadCount(true);
        options.setNotification(notification);
        msg.setOptions(options);
        return copyProto(msg);
    }

    private static Message copyProto(Message source) {
        return ProtoMessageMapper.fromProto(ProtoMessageMapper.toProto(source));
    }

    private static final class Harness {
        final ObjectMapper mapper = new ObjectMapper();
        final QueueAdapter queue = mock(QueueAdapter.class);
        final GroupMembershipFacade membership = mock(GroupMembershipFacade.class);
        final StatefulConversationStateStore stateStore = new StatefulConversationStateStore();
        final UserMaxSeqPersistenceWriter writer = mock(UserMaxSeqPersistenceWriter.class);
        final StatefulInbox inbox = new StatefulInbox();
        final StatefulFanoutJobStore fanoutJobStore = new StatefulFanoutJobStore();
        final StatefulConversationService conversationService = new StatefulConversationService(stateStore);
        final Map<String, AtomicLong> nextSeqByConv = new ConcurrentHashMap<>();
        final Map<String, GroupTypeEnum> groupTypes = new ConcurrentHashMap<>();
        final Map<String, List<String>> groupMembers = new ConcurrentHashMap<>();
        final Set<String> revokedServerMsgIds = ConcurrentHashMap.newKeySet();
        final List<HistoryCommitResult> histories = new ArrayList<>();
        final List<KeyedMessage<Message>> deliveries = new ArrayList<>();
        final List<GroupFanoutEvent> fanouts = new ArrayList<>();
        final AtomicBoolean failNextHistory = new AtomicBoolean(false);
        final AtomicBoolean failNextCommitWastingSeq = new AtomicBoolean(false);
        final AtomicBoolean failNextDelivery = new AtomicBoolean(false);
        final InMemoryHistoryRepo historyRepository = new InMemoryHistoryRepo(this);
        final IngressEventListener listener;
        final GroupFanoutEventListener fanoutWorker;

        Harness(boolean crossConversationBatchEnabled) {
            this(crossConversationBatchEnabled, 200);
        }

        Harness(boolean crossConversationBatchEnabled, int memberPageSize) {
            when(membership.checkSendPermissions(anyString(), anyList())).thenAnswer(inv -> {
                String groupId = inv.getArgument(0);
                List<String> senders = inv.getArgument(1);
                GroupMessageSendPermissionResult result = new GroupMessageSendPermissionResult();
                result.setGroupId(groupId);
                result.setGroupType(groupTypes.getOrDefault(groupId, GroupTypeEnum.NORMAL_GROUP));
                result.setMembershipVersion(1L);
                result.setDecisions(senders.stream()
                        .map(s -> GroupMessageSendPermissionDecision.of(s, GroupSendPermissionCode.ALLOWED, 0L))
                        .toList());
                return result;
            });
            when(membership.loadGroupMembersPage(anyString(), anyLong(), anyLong(), anyString(), anyString(), anyInt()))
                    .thenAnswer(inv -> {
                        String groupId = inv.getArgument(0);
                        String afterUser = inv.getArgument(3);
                        int pageSize = inv.getArgument(5);
                        List<String> all = groupMembers.getOrDefault(groupId, List.of("u1", "u2"));
                        int startIdx = 0;
                        if (afterUser != null && !afterUser.isEmpty()) {
                            int pos = all.indexOf(afterUser);
                            startIdx = pos < 0 ? all.size() : pos + 1;
                        }
                        int endIdx = Math.min(all.size(), startIdx + pageSize);
                        List<String> slice = startIdx >= all.size() ? List.of() : new ArrayList<>(all.subList(startIdx, endIdx));
                        GroupMemberPage page = new GroupMemberPage();
                        page.setUserIds(slice);
                        boolean hasMore = endIdx < all.size();
                        page.setHasMore(hasMore);
                        if (hasMore && !slice.isEmpty()) {
                            String last = slice.get(slice.size() - 1);
                            page.setNextJoinedVersion(1L);
                            page.setNextUserId(last);
                            page.setNextEpochId("ep-" + last);
                        }
                        return page;
                    });
            doAnswer(inv -> {
                String topic = inv.getArgument(0);
                byte[] payload = inv.getArgument(2);
                if (TopicNames.GROUP_FANOUT.equals(topic)) {
                    synchronized (fanouts) {
                        fanouts.add(mapper.readValue(payload, GroupFanoutEvent.class));
                    }
                }
                return null;
            }).when(queue).send(anyString(), anyString(), any(byte[].class));
            doAnswer(inv -> {
                List<KeyedMessage<byte[]>> batch = inv.getArgument(1);
                if (failNextDelivery.compareAndSet(true, false)) {
                    throw new IllegalStateException("Injected DELIVERY failure");
                }
                for (KeyedMessage<byte[]> item : batch) {
                    synchronized (deliveries) {
                        deliveries.add(new KeyedMessage<>(item.key(),
                                QueueMessageMapper.parse(item.payload())));
                    }
                }
                return null;
            }).when(queue).sendBatch(eq(TopicNames.DELIVERY), anyList());
            doAnswer(inv -> {
                List<KeyedMessage<byte[]>> batch = inv.getArgument(1);
                for (KeyedMessage<byte[]> item : batch) {
                    synchronized (fanouts) {
                        fanouts.add(mapper.readValue(item.payload(), GroupFanoutEvent.class));
                    }
                }
                return null;
            }).when(queue).sendBatch(eq(TopicNames.GROUP_FANOUT), anyList());
            doAnswer(inv -> {
                String userId = inv.getArgument(0);
                String convId = inv.getArgument(1);
                long maxSeq = inv.getArgument(2);
                conversationService.recordPersistedMaxSeq(userId, convId, maxSeq);
                return null;
            }).when(writer).enqueue(anyString(), anyString(), anyLong());

            listener = new IngressEventListener(
                    new IngressPostCommitFanoutCoordinator(
                            new MessageProducer(queue, new ObjectMapper(), 786432),
                            new GroupFanoutPlanner(Math.min(200, memberPageSize), 50, 524288)),
                    membership,
                    new DefaultMessagePolicyEngine(),
                    stateStore,
                    writer,
                    inbox,
                    historyRepository,
                    crossConversationBatchEnabled);
            ReflectionTestUtils.setField(listener, "conversationService", conversationService);

            fanoutWorker = new GroupFanoutEventListener(
                    mapper,
                    membership,
                    new GroupFanoutPlanner(Math.min(200, memberPageSize), 50, 524288),
                    new MessageProducer(queue, new ObjectMapper(), 786432),
                    stateStore,
                    writer,
                    fanoutJobStore,
                    memberPageSize,
                    60);
            ReflectionTestUtils.setField(fanoutWorker, "conversationService", conversationService);
        }

        void resetCounters() {
            conversationService.resetCounters();
            stateStore.resetCounters();
        }
    }

    private static final class InMemoryHistoryRepo implements MessageHistoryRepository {
        private final Harness harness;
        private final Map<ClientMessageIdentity, HistoryCommitResult> byIdentity = new ConcurrentHashMap<>();

        InMemoryHistoryRepo(Harness harness) {
            this.harness = harness;
        }

        @Override
        public synchronized List<HistoryCommitResult> commitBatch(List<HistoryCommitInput> inputs) {
            if (harness.failNextCommitWastingSeq.compareAndSet(true, false)) {
                for (HistoryCommitInput input : inputs) {
                    harness.nextSeqByConv
                            .computeIfAbsent(input.conversationId(), ignored -> new AtomicLong(0L))
                            .incrementAndGet();
                }
                throw new IllegalStateException("Injected commit failure with abandoned seq gap");
            }
            if (harness.failNextHistory.compareAndSet(true, false)) {
                throw new IllegalStateException("Injected HISTORY commit failure");
            }
            for (HistoryCommitInput input : inputs) {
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
                    HistoryCommitStatus status = harness.revokedServerMsgIds.contains(existing.serverMsgId())
                            ? HistoryCommitStatus.REPLAYED_REVOKED
                            : HistoryCommitStatus.REPLAYED_EXISTING;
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
                            status,
                            existing.snapshot()));
                    continue;
                }
                AtomicLong counter = harness.nextSeqByConv
                        .computeIfAbsent(input.conversationId(), ignored -> new AtomicLong(0L));
                long seq = counter.incrementAndGet();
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
                        slot);
                byIdentity.put(input.identity(), committed);
                synchronized (harness.histories) {
                    harness.histories.add(committed);
                }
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

    private static final class StatefulInbox implements IngressMessageInboxStore {
        final Map<String, State> states = new ConcurrentHashMap<>();

        @Override
        public List<Claim> claimBatch(List<ClaimRequest> requests, String ownerToken, long nowMillis) {
            List<Claim> claims = new ArrayList<>(requests.size());
            for (ClaimRequest req : requests) {
                State state = states.computeIfAbsent(req.key(), ignored -> new State(req.payloadFingerprint()));
                synchronized (state) {
                    if (!state.fingerprint.equals(req.payloadFingerprint())) {
                        claims.add(new Claim(req.key(), ClaimStatus.CONFLICT, nowMillis + 30_000L));
                    } else if (state.completed) {
                        claims.add(new Claim(req.key(), ClaimStatus.COMPLETED, 0L));
                    } else {
                        state.owner = ownerToken;
                        claims.add(new Claim(req.key(), ClaimStatus.ACQUIRED, nowMillis + 30_000L));
                    }
                }
            }
            return claims;
        }

        @Override
        public void completeBatch(List<String> keys, String ownerToken) {
            for (String key : keys) {
                State state = states.get(key);
                synchronized (state) {
                    state.completed = true;
                    state.owner = null;
                }
            }
        }

        @Override
        public void releaseBatch(List<String> keys, String ownerToken) {
            for (String key : keys) {
                State state = states.get(key);
                if (state != null) {
                    synchronized (state) {
                        if (ownerToken.equals(state.owner)) {
                            state.owner = null;
                        }
                    }
                }
            }
        }

        void assertCompleted(String serverMsgId) {
            State state = states.get(keyFor(serverMsgId));
            assertNotNull(state);
            assertTrue(state.completed);
            assertNull(state.owner);
        }

        void assertReleased(String serverMsgId) {
            State state = states.get(keyFor(serverMsgId));
            assertNotNull(state);
            assertFalse(state.completed);
            assertNull(state.owner);
        }

        private static String keyFor(String serverMsgId) {
            return com.cheeseocean.im.common.core.constants.RedisKeys.ingressMessageInbox(
                    MessageSendFingerprint.serverMessageIdHash(serverMsgId));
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

    /** 严格模拟 RedisConversationStateStore 原子 Lua 与 conv:view_ready CAS 语义的内存实现。 */
    private static final class StatefulConversationStateStore implements ConversationStateStore {
        private final ConcurrentHashMap<String, Long> convMaxSeq = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<String, Long> userMaxSeq = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<String, Integer> userUnread = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<String, String> viewReadyTokens = new ConcurrentHashMap<>();
        final AtomicInteger viewReadyGetCalls = new AtomicInteger();
        final AtomicInteger viewReadyMarkCalls = new AtomicInteger();

        void clearAll() {
            convMaxSeq.clear();
            userMaxSeq.clear();
            userUnread.clear();
            viewReadyTokens.clear();
        }

        void resetCounters() {
            viewReadyGetCalls.set(0);
            viewReadyMarkCalls.set(0);
        }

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
            Long rawMax = userMaxSeq.get(key);
            long current = rawMax == null ? 0L : rawMax;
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
            if (rawUnread != null) {
                userUnread.put(key, rawUnread + delta);
            } else if (rawMax == null && minBatchSeq == 1L) {
                userUnread.put(key, delta);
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
        public void invalidateUnread(String userId, String conversationId) {
            userUnread.remove(userId + "\0" + conversationId);
        }

        @Override
        public void setUnread(String userId, String conversationId, int unreadCount) {
            userUnread.put(userId + "\0" + conversationId, unreadCount);
        }

        @Override
        public String getConversationViewReadyToken(String conversationId) {
            viewReadyGetCalls.incrementAndGet();
            return viewReadyTokens.get(conversationId);
        }

        @Override
        public Map<String, String> getConversationViewReadyTokens(Collection<String> conversationIds) {
            viewReadyGetCalls.incrementAndGet();
            Map<String, String> out = new LinkedHashMap<>();
            for (String id : conversationIds) {
                String token = viewReadyTokens.get(id);
                if (token != null) {
                    out.put(id, token);
                }
            }
            return out;
        }

        @Override
        public synchronized String claimConversationViewProbeTokenIfAbsent(String conversationId) {
            return viewReadyTokens.computeIfAbsent(conversationId, ignored -> VIEW_PENDING_PROBE_PREFIX + UUID.randomUUID());
        }

        @Override
        public synchronized Map<String, String> claimConversationViewProbeTokensIfAbsent(Collection<String> conversationIds) {
            Map<String, String> out = new LinkedHashMap<>();
            for (String id : conversationIds) {
                if (id != null && !id.isBlank()) {
                    out.put(id, claimConversationViewProbeTokenIfAbsent(id));
                }
            }
            return out;
        }

        @Override
        public synchronized boolean markConversationViewReadyIfUnchanged(
                String conversationId,
                String expectedToken,
                String readyValue) {
            viewReadyMarkCalls.incrementAndGet();
            String current = viewReadyTokens.get(conversationId);
            if (readyValue.equals(current)) {
                return true;
            }
            if (current != null && current.startsWith(VIEW_DELETE_PENDING_PREFIX)) {
                return false;
            }
            if (readyValue.startsWith(VIEW_READY_GROUP_PREFIX)
                    && current != null && current.startsWith(VIEW_READY_GROUP_PREFIX)) {
                long curVer = Long.parseLong(current.substring(VIEW_READY_GROUP_PREFIX.length()));
                long targetVer = Long.parseLong(readyValue.substring(VIEW_READY_GROUP_PREFIX.length()));
                if (curVer > targetVer) {
                    return false;
                }
            }
            if (expectedToken == null ? current != null : !expectedToken.equals(current)) {
                return false;
            }
            viewReadyTokens.put(conversationId, readyValue);
            return true;
        }

        @Override
        public synchronized void markConversationViewsReadyIfUnchanged(List<ViewReadyCasUpdate> updates) {
            if (updates == null || updates.isEmpty()) {
                return;
            }
            viewReadyMarkCalls.incrementAndGet();
            for (ViewReadyCasUpdate update : updates) {
                if (update == null || update.conversationId() == null || update.conversationId().isBlank()) {
                    continue;
                }
                String current = viewReadyTokens.get(update.conversationId());
                if (update.readyValue().equals(current)) {
                    continue;
                }
                if (current != null && current.startsWith(VIEW_DELETE_PENDING_PREFIX)) {
                    continue;
                }
                if (update.expectedToken() == null ? current == null : update.expectedToken().equals(current)) {
                    viewReadyTokens.put(update.conversationId(), update.readyValue());
                }
            }
        }

        @Override
        public synchronized void markConversationViewDeletePending(String conversationId) {
            viewReadyTokens.put(conversationId, VIEW_DELETE_PENDING_PREFIX + UUID.randomUUID());
        }

        @Override
        public synchronized void invalidateConversationViewReady(String conversationId) {
            viewReadyTokens.put(conversationId, VIEW_DELETED_PREFIX + UUID.randomUUID());
        }
    }

    private static final class StatefulFanoutJobStore implements GroupFanoutJobStore {
        private final ConcurrentHashMap<String, JobState> jobs = new ConcurrentHashMap<>();

        @Override
        public synchronized Claim claim(
                String jobId,
                long membershipVersion,
                String ownerToken,
                long nowMillis,
                long leaseMillis) {
            JobState state = jobs.computeIfAbsent(jobId, ignored -> new JobState(membershipVersion));
            if (state.completed) {
                return new Claim(ClaimStatus.COMPLETED, state.generation, 0L, state.membershipVersion,
                        state.joinedVersion, state.userId, state.epochId);
            }
            if (state.ownerToken != null && !ownerToken.equals(state.ownerToken) && state.leaseUntil > nowMillis) {
                return new Claim(ClaimStatus.BUSY, state.generation, state.leaseUntil, state.membershipVersion,
                        state.joinedVersion, state.userId, state.epochId);
            }
            state.ownerToken = ownerToken;
            state.generation++;
            state.leaseUntil = nowMillis + leaseMillis;
            return new Claim(ClaimStatus.ACQUIRED, state.generation, state.leaseUntil, state.membershipVersion,
                    state.joinedVersion, state.userId, state.epochId);
        }

        @Override
        public synchronized boolean checkpoint(
                String jobId,
                String ownerToken,
                long generation,
                long joinedVersion,
                String userId,
                String epochId,
                long leaseUntil) {
            JobState state = jobs.get(jobId);
            if (state == null || !ownerToken.equals(state.ownerToken) || state.generation != generation) {
                return false;
            }
            state.joinedVersion = joinedVersion;
            state.userId = userId;
            state.epochId = epochId;
            state.leaseUntil = leaseUntil;
            return true;
        }

        @Override
        public synchronized boolean complete(String jobId, String ownerToken, long generation, long completedAtMillis) {
            JobState state = jobs.get(jobId);
            if (state == null || !ownerToken.equals(state.ownerToken) || state.generation != generation) {
                return false;
            }
            state.completed = true;
            state.ownerToken = null;
            return true;
        }

        @Override
        public synchronized void release(String jobId, String ownerToken, long generation) {
            JobState state = jobs.get(jobId);
            if (state != null && ownerToken.equals(state.ownerToken) && state.generation == generation) {
                state.ownerToken = null;
                state.leaseUntil = 0L;
            }
        }

        private static final class JobState {
            final long membershipVersion;
            String ownerToken;
            long generation;
            long leaseUntil;
            long joinedVersion = Long.MIN_VALUE;
            String userId = "";
            String epochId = "";
            boolean completed;

            JobState(long membershipVersion) {
                this.membershipVersion = membershipVersion;
            }
        }
    }

    /** 与 postbook ConversationSettingsMutationService 等价语义的有状态服务端替身，用于核对业务闭环与调用计数。 */
    private static final class StatefulConversationService implements ConversationService {
        private final StatefulConversationStateStore stateStore;
        private final ConcurrentHashMap<String, UserConversation> views = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<String, AtomicInteger> insertLogs = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<String, Long> persistedMaxSeq = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<String, Long> persistedMinSeq = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<String, Long> persistedDeletedSeq = new ConcurrentHashMap<>();
        final AtomicInteger ensureSingleRpcCalls = new AtomicInteger();
        final AtomicInteger ensureGroupRpcCalls = new AtomicInteger();
        final AtomicInteger lastEnsureSingleBatchSize = new AtomicInteger();
        final AtomicInteger dbQueryCount = new AtomicInteger();
        final AtomicInteger dbWriteCount = new AtomicInteger();
        final AtomicInteger totalInsertLogs = new AtomicInteger();
        final AtomicBoolean failBeforeWriteOnce = new AtomicBoolean(false);
        final AtomicBoolean failAfterWriteOnce = new AtomicBoolean(false);
        final AtomicInteger failGroupOnCallNumber = new AtomicInteger(0);
        volatile CountDownLatch ensureBarrier;

        StatefulConversationService(StatefulConversationStateStore stateStore) {
            this.stateStore = stateStore;
        }

        void resetCounters() {
            ensureSingleRpcCalls.set(0);
            ensureGroupRpcCalls.set(0);
            lastEnsureSingleBatchSize.set(0);
            dbQueryCount.set(0);
            dbWriteCount.set(0);
            totalInsertLogs.set(0);
        }

        UserConversation seedView(String owner, String convId, int chatType, String targetId) {
            UserConversation c = new UserConversation();
            c.setOwnerUserId(owner);
            c.setConversationId(convId);
            c.setChatType(chatType);
            c.setTargetId(targetId);
            views.put(key(owner, convId), c);
            return c;
        }

        void recordPersistedMaxSeq(String owner, String convId, long maxSeq) {
            persistedMaxSeq.merge(key(owner, convId), maxSeq, Math::max);
        }

        void setMinSeq(String owner, String convId, long minSeq) {
            persistedMinSeq.put(key(owner, convId), minSeq);
        }

        long getMinSeq(String owner, String convId) {
            return persistedMinSeq.getOrDefault(key(owner, convId), 0L);
        }

        int insertLogCount(String owner, String convId) {
            AtomicInteger c = insertLogs.get(key(owner, convId));
            return c == null ? 0 : c.get();
        }

        private boolean insertIfAbsent(String owner, String convId, int chatType, String targetId) {
            UserConversation candidate = new UserConversation();
            candidate.setOwnerUserId(owner);
            candidate.setConversationId(convId);
            candidate.setChatType(chatType);
            candidate.setTargetId(targetId);
            boolean created = views.putIfAbsent(key(owner, convId), candidate) == null;
            if (created) {
                dbWriteCount.incrementAndGet();
                insertLogs.computeIfAbsent(key(owner, convId), ignored -> new AtomicInteger()).incrementAndGet();
                totalInsertLogs.incrementAndGet();
            }
            return created;
        }

        private long floorSeq(String owner, String convId) {
            long deletedSeq = persistedDeletedSeq.getOrDefault(key(owner, convId), 0L);
            long minSeq = persistedMinSeq.getOrDefault(key(owner, convId), 0L);
            return Math.max(deletedSeq, minSeq);
        }

        @Override
        public UserConversation getConversation(String ownerUserId, String conversationId) {
            return views.get(key(ownerUserId, conversationId));
        }

        @Override
        public List<UserConversation> getConversations(String ownerUserId, List<String> conversationIds) {
            return conversationIds.stream()
                    .map(id -> views.get(key(ownerUserId, id)))
                    .filter(c -> c != null)
                    .toList();
        }

        @Override
        public List<UserConversation> getAllConversations(String ownerUserId) {
            return views.values().stream()
                    .filter(c -> ownerUserId.equals(c.getOwnerUserId()))
                    .toList();
        }

        @Override
        public List<String> getConversationIds(String ownerUserId) {
            return getAllConversations(ownerUserId).stream()
                    .map(UserConversation::getConversationId)
                    .toList();
        }

        @Override
        public long getConversationIdsHash(String ownerUserId) {
            return 0;
        }

        @Override
        public List<String> getNotNotifyConversationIds(String ownerUserId) {
            return List.of();
        }

        @Override
        public List<String> getPinnedConversationIds(String ownerUserId) {
            return List.of();
        }

        @Override
        public ConversationIncrementalSyncResult syncConversations(
                String ownerUserId,
                String versionId,
                long version,
                long idHash) {
            return new ConversationIncrementalSyncResult();
        }

        @Override
        public int getReceiveOption(String ownerUserId, String conversationId) {
            return 0;
        }

        @Override
        public List<String> getOfflinePushUserIds(String conversationId, List<String> candidateUserIds) {
            return candidateUserIds;
        }

        @Override
        public Set<String> ensureSingleChatConversations(List<EnsureSingleConversationRequest> requests) {
            ensureSingleRpcCalls.incrementAndGet();
            lastEnsureSingleBatchSize.set(requests == null ? 0 : requests.size());
            if (failBeforeWriteOnce.compareAndSet(true, false)) {
                throw new IllegalStateException("Injected ensureSingleChatConversations RPC failure");
            }
            CountDownLatch barrier = ensureBarrier;
            if (barrier != null) {
                barrier.countDown();
                try {
                    barrier.await(2, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
            dbQueryCount.incrementAndGet();
            Set<String> confirmed = new LinkedHashSet<>();
            for (EnsureSingleConversationRequest req : requests) {
                if (req.getTriggerSeq() <= 0L) {
                    throw new IllegalArgumentException("triggerSeq must be positive: " + req.getTriggerSeq());
                }
                List<String[]> pairs = req.getConversationType() == ChatType.PRIVATE.getCode()
                        ? List.of(
                                new String[]{req.getSenderId(), req.getReceiverId()},
                                new String[]{req.getReceiverId(), req.getSenderId()})
                        : List.<String[]>of(new String[]{req.getReceiverId(), req.getSenderId()});
                boolean allReady = true;
                for (String[] pair : pairs) {
                    String owner = pair[0];
                    String target = pair[1];
                    if (views.containsKey(key(owner, req.getConversationId()))) {
                        continue;
                    }
                    long floor = floorSeq(owner, req.getConversationId());
                    if (req.getTriggerSeq() <= floor) {
                        allReady = false;
                        continue;
                    }
                    insertIfAbsent(owner, req.getConversationId(), req.getConversationType(), target);
                }
                if (allReady) {
                    confirmed.add(req.getConversationId());
                }
            }
            if (failAfterWriteOnce.compareAndSet(true, false)) {
                throw new IllegalStateException("Injected RPC response lost after DB commit");
            }
            return confirmed;
        }

        @Override
        public boolean ensureGroupChatConversations(
                String groupId,
                String conversationId,
                List<String> userIds,
                long triggerSeq) {
            if (triggerSeq <= 0L) {
                throw new IllegalArgumentException("triggerSeq must be positive: " + triggerSeq);
            }
            int callNo = ensureGroupRpcCalls.incrementAndGet();
            if (failGroupOnCallNumber.get() > 0 && callNo == failGroupOnCallNumber.get()) {
                failGroupOnCallNumber.set(0);
                throw new IllegalStateException("Injected group ensure failure on call " + callNo);
            }
            dbQueryCount.incrementAndGet();
            boolean allReady = true;
            for (String userId : userIds) {
                if (views.containsKey(key(userId, conversationId))) {
                    continue;
                }
                if (triggerSeq <= floorSeq(userId, conversationId)) {
                    allReady = false;
                    continue;
                }
                insertIfAbsent(userId, conversationId, ChatType.GROUP.getCode(), groupId);
            }
            return allReady;
        }

        @Override
        public void setConversations(List<String> userIds, SetConversationRequest request) {
        }

        @Override
        public void deleteConversation(String ownerUserId, String conversationId) {
            long watermark = persistedMaxSeq.getOrDefault(key(ownerUserId, conversationId), 0L);
            Long hotUser = stateStore.getUserMaxSeq(ownerUserId, conversationId);
            if (hotUser != null && hotUser > watermark) {
                watermark = hotUser;
            }
            stateStore.markConversationViewDeletePending(conversationId);
            views.remove(key(ownerUserId, conversationId));
            persistedDeletedSeq.merge(key(ownerUserId, conversationId), watermark, Math::max);
            stateStore.invalidateConversationViewReady(conversationId);
        }

        private static String key(String owner, String convId) {
            return owner + "\0" + convId;
        }
    }
}
