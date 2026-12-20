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
import com.cheeseocean.im.common.api.event.GroupFanoutEvent;
import com.cheeseocean.im.common.api.group.GroupMemberPage;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionDecision;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionResult;
import com.cheeseocean.im.common.api.protocol.ProtoMessageMapper;
import com.cheeseocean.im.common.api.protocol.proto.ProtoMessage;
import com.cheeseocean.im.common.core.constants.TopicNames;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.queue.KeyedMessage;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.common.core.store.fanout.GroupFanoutJobStore;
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
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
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
 * P0-02 第二轮整改：普通群版本化 {@code conv:view_ready=R:<membershipVersion>} 语义验证与
 * 路径复杂度/调用次数对照基准（注：数据为本地仿真调用次数统计，非生产集群 QPS 压测值）。
 *
 * @author xxxcrel
 */
class P002Round2GroupAndPerfTest {

    private static final long FIXED_SEND_TIME = 1_735_000_000_000L;

    // ======================== D1：版本化 conv:view_ready (R:<v>) ========================

    @Test
    void v1DelayedFanoutCompletionCannotOverwriteV2ReadyMarker() {
        Harness h = new Harness(500);
        h.groupMembersByVersion.put(1L, List.of("u1", "u2"));
        h.groupMembersByVersion.put(2L, List.of("u1", "u2", "u3"));
        h.currentGroupVersion.set(2L);

        // 先正常完成 V2 fanout，写入 R:2。
        GroupFanoutEvent v2Event = fanoutEvent("job-v2", "crew", "g:crew", 2L, 2L, true);
        h.fanoutListener.handle(v2Event);
        assertEquals("R:2", h.stateStore.getConversationViewReadyToken("g:crew"));

        // 延迟到达的 V1 fanout（即使带 createConversation=true）完成后尝试 CAS 写 R:1，必须被 Lua 降级保护拒绝。
        GroupFanoutEvent delayedV1Event = fanoutEvent("job-v1", "crew", "g:crew", 1L, 1L, true);
        h.fanoutListener.handle(delayedV1Event);
        assertEquals("R:2", h.stateStore.getConversationViewReadyToken("g:crew"),
                "延迟完成的 V1 fanout 不得将 R:2 回退覆盖为 R:1");
    }

    @Test
    void v1ReadyMarkerCannotProveV2ReadyAndRollbackSafelyReconfirms() {
        Harness h = new Harness(500);
        h.groupMembersByVersion.put(1L, List.of("u1", "u2"));
        h.groupMembersByVersion.put(2L, List.of("u1", "u2", "u3"));
        h.currentGroupVersion.set(1L);

        // V1 首次发送，收敛为 R:1。
        h.ingressListener.onMessage(List.of(groupMessage("m1", "u1", "crew")));
        h.drainFanouts();
        assertEquals("R:1", h.stateStore.getConversationViewReadyToken("g:crew"));
        assertEquals(1, h.conversationService.groupEnsureRpcCalls.get());

        // V1 稳态第二条消息：命中 R:1，零 ensureGroupChatConversations RPC。
        h.ingressListener.onMessage(List.of(groupMessage("m2", "u1", "crew")));
        assertFalse(h.emittedFanouts.get(h.emittedFanouts.size() - 1).isCreateConversation());
        h.drainFanouts();
        assertEquals(1, h.conversationService.groupEnsureRpcCalls.get());

        // 成员升级至 V2（新增 u3）：缓存仍为 R:1，绝不能证明 V2 就绪，必须触发 V2 确认并推进至 R:2。
        h.bumpGroupVersion(2L);
        h.ingressListener.onMessage(List.of(groupMessage("m3", "u1", "crew")));
        assertTrue(h.emittedFanouts.get(h.emittedFanouts.size() - 1).isCreateConversation());
        h.drainFanouts();
        assertEquals("R:2", h.stateStore.getConversationViewReadyToken("g:crew"));
        assertNotNull(h.conversationService.views.get("u3\0g:crew"));
        assertEquals(2, h.conversationService.groupEnsureRpcCalls.get());

        // 模拟缓存回退（R:2 回退为 R:1 或淘汰为 null）：后续消息必须安全重新确认并回到 R:2。
        h.stateStore.viewReady.put("g:crew", "R:1");
        h.ingressListener.onMessage(List.of(groupMessage("m4", "u1", "crew")));
        h.drainFanouts();
        assertEquals("R:2", h.stateStore.getConversationViewReadyToken("g:crew"));

        h.stateStore.viewReady.remove("g:crew");
        h.ingressListener.onMessage(List.of(groupMessage("m5", "u1", "crew")));
        h.drainFanouts();
        assertEquals("R:2", h.stateStore.getConversationViewReadyToken("g:crew"));
    }

    @Test
    void gAndNgUseIndependentConversationIdentitiesAndReadyTokens() {
        Harness h = new Harness(500);
        h.groupMembersByVersion.put(1L, List.of("u1", "u2"));
        h.currentGroupVersion.set(1L);

        h.ingressListener.onMessage(List.of(groupMessage("m-chat", "u1", "crew")));
        h.drainFanouts();
        assertEquals("R:1", h.stateStore.getConversationViewReadyToken("g:crew"));
        assertNull(h.stateStore.getConversationViewReadyToken("ng:crew"),
                "g:crew 就绪不得污染或替代 ng:crew 的就绪标记");

        Message groupNotification = groupNotificationMessage("m-notif", "u1", "crew");
        h.ingressListener.onMessage(List.of(groupNotification));
        assertTrue(h.emittedFanouts.get(h.emittedFanouts.size() - 1).isCreateConversation());
        assertEquals("ng:crew", h.emittedFanouts.get(h.emittedFanouts.size() - 1).getConversationId());
        h.drainFanouts();

        assertEquals("R:1", h.stateStore.getConversationViewReadyToken("ng:crew"));
        assertNotNull(h.conversationService.views.get("u1\0ng:crew"));
        assertNotNull(h.conversationService.views.get("u2\0ng:crew"));
    }

    @Test
    void multiPageCheckpointResumeMustNotMarkGroupViewReady() {
        Harness h = new Harness(2);
        h.groupMembersByVersion.put(1L, List.of("u1", "u2", "u3", "u4"));
        h.currentGroupVersion.set(1L);

        // 模拟断点续跑：第一页 (u1, u2) 已 checkpoint，worker 重启后从第 2 页 (u3, u4) 接续。
        GroupFanoutJobStore.Claim resumedClaim = new GroupFanoutJobStore.Claim(
                GroupFanoutJobStore.ClaimStatus.ACQUIRED,
                1L,
                System.currentTimeMillis() + 60_000L,
                1L,
                1L,
                "u2",
                "ep-u2");
        when(h.fanoutJobStore.claim(anyString(), anyLong(), anyString(), anyLong(), anyLong()))
                .thenReturn(resumedClaim);
        when(h.fanoutJobStore.complete(anyString(), anyString(), anyLong(), anyLong()))
                .thenReturn(true);

        GroupFanoutEvent event = fanoutEvent("job-resume", "crew", "g:crew", 1L, 10L, true);
        h.fanoutListener.handle(event);

        // 仅确认了第 2 页成员 u3/u4，不得写入 R:1，避免第一页遗漏成员被永久跳过。
        assertNotNull(h.conversationService.views.get("u3\0g:crew"));
        assertNotNull(h.conversationService.views.get("u4\0g:crew"));
        assertNull(h.conversationService.views.get("u1\0g:crew"));
        String token = h.stateStore.getConversationViewReadyToken("g:crew");
        assertTrue(token == null || !token.equals("R:1"),
                "分页断点续跑未从头确认全部页，绝不可写入 R:1");
    }

    @Test
    void superGroupSendAndReplayProduceZeroViewDiffusion() {
        Harness h = new Harness(500);
        h.currentGroupType.set(GroupTypeEnum.SUPER_GROUP);
        h.currentGroupVersion.set(1L);

        h.ingressListener.onMessage(List.of(groupMessage("sg-1", "u1", "big_group")));
        h.ingressListener.onMessage(List.of(groupMessage("sg-2", "u1", "big_group")));

        assertTrue(h.emittedFanouts.isEmpty(), "SUPER_GROUP 保持读扩散，不得投递 GROUP_FANOUT");
        assertEquals(0, h.conversationService.groupEnsureRpcCalls.get());
        assertEquals(0, h.conversationService.singleEnsureRpcCalls.get());
        assertTrue(h.conversationService.views.isEmpty());
    }

    // ======================== 第九节：性能与复杂度调用次数复验 ========================

    @Test
    void benchmarkHotSingleChat1_50_200_500Messages() {
        for (int total : new int[]{1, 50, 200, 500}) {
            Harness h = new Harness(500);
            for (int i = 1; i <= total; i++) {
                h.ingressListener.onMessage(List.of(privateMessage("hot-" + total + "-" + i, "u1", "u2")));
            }
            assertEquals(1, h.conversationService.singleEnsureRpcCalls.get(),
                    "热单聊 " + total + " 条消息全生命周期仅允许首次 1 次建会话 RPC");
            assertEquals(2, h.conversationService.insertLogCount.get(),
                    "热单聊仅首次写入双方各 1 条 INSERT 版本日志");
            assertEquals(1, h.stateStore.probeClaimBatchCalls.get(),
                    "冷探针仅在首条冷未命中时触发 1 次");
            assertEquals(1, h.stateStore.casBatchCalls.get(),
                    "CAS 写入 R 仅首次触发 1 次");
            assertEquals(total, h.stateStore.readyGetBatchCalls.get(),
                    "每批仅 1 次批量读 conv:view_ready");
            System.out.printf(
                    "[P0-02-SIM] hot_single_chat=%d | ensureRpc=%d | readyGetBatches=%d | probeBatches=%d | casBatches=%d | dbInsertLogs=%d%n",
                    total,
                    h.conversationService.singleEnsureRpcCalls.get(),
                    h.stateStore.readyGetBatchCalls.get(),
                    h.stateStore.probeClaimBatchCalls.get(),
                    h.stateStore.casBatchCalls.get(),
                    h.conversationService.insertLogCount.get());
        }
    }

    @Test
    void benchmark500MessagesAcross10And500Conversations() {
        // 500 条消息跨 10 个会话（按 10 批每批 50 条）
        Harness h10 = new Harness(500);
        for (int b = 0; b < 10; b++) {
            List<Message> batch = new ArrayList<>(50);
            for (int j = 0; j < 50; j++) {
                int idx = b * 50 + j;
                int convIdx = idx % 10;
                batch.add(privateMessage("c10-" + idx, "u" + convIdx, "p" + convIdx));
            }
            h10.ingressListener.onMessage(batch);
        }
        assertEquals(1, h10.conversationService.singleEnsureRpcCalls.get(),
                "跨 10 会话 500 条消息首批合并 1 次批量 RPC，后续 9 批零建会话 RPC");
        assertEquals(20, h10.conversationService.insertLogCount.get());

        // 500 条消息跨 500 个全新会话（按 10 批每批 50 条）
        Harness h500 = new Harness(500);
        for (int b = 0; b < 10; b++) {
            List<Message> batch = new ArrayList<>(50);
            for (int j = 0; j < 50; j++) {
                int idx = b * 50 + j;
                batch.add(privateMessage("c500-" + idx, "u" + idx, "p" + idx));
            }
            h500.ingressListener.onMessage(batch);
        }
        assertEquals(10, h500.conversationService.singleEnsureRpcCalls.get(),
                "500 个全新会话分 10 批处理，每批仅 1 次批量 RPC（非逐条 500 次）");
        assertEquals(1_000, h500.conversationService.insertLogCount.get());

        // Redis 缓存集中失效恢复成本：清空 500 个已建会话的 conv:view_ready，再次发送 500 条消息。
        h500.stateStore.viewReady.clear();
        int rpcBeforeCold = h500.conversationService.singleEnsureRpcCalls.get();
        int logsBeforeCold = h500.conversationService.insertLogCount.get();
        for (int b = 0; b < 10; b++) {
            List<Message> batch = new ArrayList<>(50);
            for (int j = 0; j < 50; j++) {
                int idx = b * 50 + j;
                batch.add(privateMessage("c500-warm-" + idx, "u" + idx, "p" + idx));
            }
            h500.ingressListener.onMessage(batch);
        }
        assertEquals(10, h500.conversationService.singleEnsureRpcCalls.get() - rpcBeforeCold,
                "500 会话缓存集中失效后按批恢复共 10 次只读确认 RPC");
        assertEquals(logsBeforeCold, h500.conversationService.insertLogCount.get(),
                "视图已存在时冷缓存恢复写事务与新增版本日志数量必须为 0");

        System.out.printf(
                "[P0-02-SIM] 500msgs_10convs: ensureRpc=%d logs=%d | 500msgs_500newConvs: ensureRpc=%d logs=%d | 500_cold_recover: ensureRpc=%d newLogs=%d%n",
                h10.conversationService.singleEnsureRpcCalls.get(),
                h10.conversationService.insertLogCount.get(),
                rpcBeforeCold,
                logsBeforeCold,
                h500.conversationService.singleEnsureRpcCalls.get() - rpcBeforeCold,
                h500.conversationService.insertLogCount.get() - logsBeforeCold);
    }

    @Test
    void benchmark500MemberNormalGroupContinuousSendAndPostMemberJoin() {
        Harness h = new Harness(500);
        List<String> v1Members = new ArrayList<>(500);
        for (int i = 1; i <= 500; i++) {
            v1Members.add(String.format("m%03d", i));
        }
        List<String> v2Members = new ArrayList<>(v1Members);
        v2Members.add("m501");
        h.groupMembersByVersion.put(1L, v1Members);
        h.groupMembersByVersion.put(2L, v2Members);
        h.currentGroupVersion.set(1L);

        // 连续发送 50 条普通群消息：仅首条确认 V1 并写 R:1，后续 49 条零 ensureGroupChatConversations RPC。
        for (int i = 1; i <= 50; i++) {
            h.ingressListener.onMessage(List.of(groupMessage("g500-" + i, "m001", "grp500")));
            h.drainFanouts();
        }
        assertEquals("R:1", h.stateStore.getConversationViewReadyToken("g:grp500"));
        assertEquals(1, h.conversationService.groupEnsureRpcCalls.get());
        assertEquals(500, h.conversationService.insertLogCount.get());

        // 新增第 501 个成员（V1 -> V2）：首条消息触发 1 次 V2 确认（仅补建缺失者 m501），随后再发 20 条零 RPC。
        h.bumpGroupVersion(2L);
        int rpcBeforeJoin = h.conversationService.groupEnsureRpcCalls.get();
        int logsBeforeJoin = h.conversationService.insertLogCount.get();
        for (int i = 51; i <= 71; i++) {
            h.ingressListener.onMessage(List.of(groupMessage("g500-" + i, "m001", "grp500")));
            h.drainFanouts();
        }
        assertEquals("R:2", h.stateStore.getConversationViewReadyToken("g:grp500"));
        assertEquals(2, h.conversationService.groupEnsureRpcCalls.get() - rpcBeforeJoin,
                "501 人按 500 页大小分 2 页确认 1 次即收敛至 R:2，后续 20 条零 RPC");
        assertEquals(1, h.conversationService.insertLogCount.get() - logsBeforeJoin,
                "仅新增成员 m501 写入 1 条 INSERT 日志");

        System.out.printf(
                "[P0-02-SIM] 500member_group_50msgs: ensureRpc=%d logs=%d | after_join_21msgs: ensureRpc=%d newLogs=%d%n",
                rpcBeforeJoin,
                logsBeforeJoin,
                h.conversationService.groupEnsureRpcCalls.get() - rpcBeforeJoin,
                h.conversationService.insertLogCount.get() - logsBeforeJoin);
    }

    @Test
    void benchmarkSingleUserConcurrentMultiConversationCreation() throws Exception {
        Harness h = new Harness(500);
        int convCount = 20;
        ExecutorService pool = Executors.newFixedThreadPool(8);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<?>> futures = new ArrayList<>(convCount);
            for (int i = 1; i <= convCount; i++) {
                final int idx = i;
                futures.add(pool.submit(() -> {
                    try {
                        start.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(ex);
                    }
                    h.ingressListener.onMessage(List.of(
                            privateMessage("conc-" + idx, "hot_user", "peer_" + idx)));
                }));
            }
            start.countDown();
            for (Future<?> f : futures) {
                f.get(10, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals(convCount * 2, h.conversationService.views.size());
        assertEquals(convCount * 2, h.conversationService.insertLogCount.get());
        System.out.printf(
                "[P0-02-SIM] single_user_concurrent_%d_convs: ensureRpc=%d views=%d logs=%d%n",
                convCount,
                h.conversationService.singleEnsureRpcCalls.get(),
                h.conversationService.views.size(),
                h.conversationService.insertLogCount.get());
    }

    // ======================== 测试夹具 ========================

    private static Message privateMessage(String serverMsgId, String senderId, String receiverId) {
        Message m = new Message();
        m.setServerMsgId(serverMsgId);
        m.setClientMsgId("cli-" + serverMsgId);
        m.setSenderId(senderId);
        m.setReceiverId(receiverId);
        m.setChatType(ChatType.PRIVATE);
        m.setContentType(ContentType.TEXT);
        m.setSendTime(FIXED_SEND_TIME);
        m.setContent(("hi-" + serverMsgId).getBytes());
        return m;
    }

    private static Message groupMessage(String serverMsgId, String senderId, String groupId) {
        Message m = new Message();
        m.setServerMsgId(serverMsgId);
        m.setClientMsgId("cli-" + serverMsgId);
        m.setSenderId(senderId);
        m.setGroupId(groupId);
        m.setChatType(ChatType.GROUP);
        m.setContentType(ContentType.TEXT);
        m.setSendTime(FIXED_SEND_TIME);
        m.setContent(("group-" + serverMsgId).getBytes());
        return m;
    }

    private static Message groupNotificationMessage(String serverMsgId, String senderId, String groupId) {
        Message m = groupMessage(serverMsgId, senderId, groupId);
        MessageOptions opts = new MessageOptions();
        opts.setNotification(true);
        m.setOptions(opts);
        return m;
    }

    private static GroupFanoutEvent fanoutEvent(
            String jobId,
            String groupId,
            String convId,
            long membershipVersion,
            long seq,
            boolean createConversation) {
        Message m = groupMessage("srv-" + jobId, "u1", groupId);
        m.setSeq(seq);
        GroupFanoutEvent event = new GroupFanoutEvent();
        event.setJobId(jobId);
        event.setGroupId(groupId);
        event.setConversationId(convId);
        event.setMembershipVersion(membershipVersion);
        event.setCreateConversation(createConversation);
        event.setMessages(List.of(m));
        return event;
    }

    private static final class Harness {
        final QueueAdapter queue = mock(QueueAdapter.class);
        final GroupMembershipFacade membership = mock(GroupMembershipFacade.class);
        final ConversationSeqService seqService = mock(ConversationSeqService.class);
        final UserMaxSeqPersistenceWriter writer = mock(UserMaxSeqPersistenceWriter.class);
        final MessageHistoryRepository historyRepository = mock(MessageHistoryRepository.class);
        final GroupFanoutJobStore fanoutJobStore = mock(GroupFanoutJobStore.class);
        final ObjectMapper objectMapper = new ObjectMapper();
        final InstrumentedStateStore stateStore = new InstrumentedStateStore();
        final InstrumentedConversationService conversationService = new InstrumentedConversationService();
        final Map<String, AtomicLong> nextSeqByConv = new ConcurrentHashMap<>();
        final Map<Long, List<String>> groupMembersByVersion = new ConcurrentHashMap<>();
        final AtomicLong currentGroupVersion = new AtomicLong(1L);
        final AtomicReference<GroupTypeEnum> currentGroupType = new AtomicReference<>(GroupTypeEnum.NORMAL_GROUP);
        final List<GroupFanoutEvent> emittedFanouts = new ArrayList<>();
        int drainedFanoutIndex = 0;
        final IngressEventListener ingressListener;
        final GroupFanoutEventListener fanoutListener;

        @SuppressWarnings("unchecked")
        Harness(int memberPageSize) {
            doAnswer(inv -> {
                String topic = inv.getArgument(0);
                if (TopicNames.GROUP_FANOUT.equals(topic)) {
                    emittedFanouts.add(objectMapper.readValue((byte[]) inv.getArgument(2), GroupFanoutEvent.class));
                }
                return null;
            }).when(queue).send(anyString(), anyString(), any(byte[].class));
            doAnswer(inv -> {
                String topic = inv.getArgument(0);
                List<KeyedMessage<byte[]>> batch = inv.getArgument(1);
                if (TopicNames.GROUP_FANOUT.equals(topic)) {
                    for (KeyedMessage<byte[]> item : batch) {
                        emittedFanouts.add(objectMapper.readValue(item.payload(), GroupFanoutEvent.class));
                    }
                }
                return null;
            }).when(queue).sendBatch(anyString(), anyList());

            when(seqService.allocateBatch(anyString(), anyInt())).thenAnswer(inv -> {
                String convId = inv.getArgument(0);
                int count = inv.getArgument(1);
                AtomicLong counter = nextSeqByConv.computeIfAbsent(convId, ignored -> new AtomicLong(0L));
                long end = counter.addAndGet(count);
                long start = end - count + 1L;
                return new ConversationSeqService.SeqBatch(new SequenceRange(start, end));
            });
            when(seqService.allocateBatch(anyMap())).thenAnswer(inv -> {
                Map<String, Integer> counts = inv.getArgument(0);
                Map<String, ConversationSeqService.SeqBatch> out = new LinkedHashMap<>();
                for (Map.Entry<String, Integer> e : counts.entrySet()) {
                    AtomicLong counter = nextSeqByConv.computeIfAbsent(e.getKey(), ignored -> new AtomicLong(0L));
                    long end = counter.addAndGet(e.getValue());
                    long start = end - e.getValue() + 1L;
                    out.put(e.getKey(), new ConversationSeqService.SeqBatch(
                            new SequenceRange(start, end)));
                }
                return out;
            });

            when(membership.checkSendPermissions(anyString(), anyList())).thenAnswer(inv -> {
                String groupId = inv.getArgument(0);
                List<String> senders = inv.getArgument(1);
                GroupMessageSendPermissionResult res = new GroupMessageSendPermissionResult();
                res.setGroupId(groupId);
                res.setGroupType(currentGroupType.get());
                res.setMembershipVersion(currentGroupVersion.get());
                res.setDecisions(senders.stream()
                        .map(s -> GroupMessageSendPermissionDecision.of(s, GroupSendPermissionCode.ALLOWED, 0L))
                        .toList());
                return res;
            });

            when(membership.loadGroupMembersPage(anyString(), anyLong(), anyLong(), anyString(), anyString(), anyInt()))
                    .thenAnswer(inv -> {
                        long version = inv.getArgument(1);
                        String afterUserId = inv.getArgument(3);
                        int limit = inv.getArgument(5);
                        List<String> all = groupMembersByVersion.getOrDefault(version, List.of());
                        List<String> remaining = afterUserId == null || afterUserId.isEmpty()
                                ? all
                                : all.stream().filter(u -> u.compareTo(afterUserId) > 0).toList();
                        List<String> slice = remaining.size() <= limit ? remaining : remaining.subList(0, limit);
                        boolean hasMore = remaining.size() > limit;
                        String lastUser = slice.isEmpty() ? "" : slice.get(slice.size() - 1);
                        GroupMemberPage page = new GroupMemberPage();
                        page.setUserIds(slice);
                        page.setHasMore(hasMore);
                        page.setNextJoinedVersion(1L);
                        page.setNextUserId(lastUser);
                        page.setNextEpochId("ep-" + lastUser);
                        return page;
                    });

            when(fanoutJobStore.claim(anyString(), anyLong(), anyString(), anyLong(), anyLong()))
                    .thenAnswer(inv -> new GroupFanoutJobStore.Claim(
                            GroupFanoutJobStore.ClaimStatus.ACQUIRED,
                            1L,
                            System.currentTimeMillis() + 60_000L,
                            inv.getArgument(1),
                            Long.MIN_VALUE,
                            "",
                            ""));
            when(fanoutJobStore.checkpoint(anyString(), anyString(), anyLong(), anyLong(), anyString(), anyString(), anyLong()))
                    .thenReturn(true);
            when(fanoutJobStore.complete(anyString(), anyString(), anyLong(), anyLong()))
                    .thenReturn(true);

            IngressMessageInboxStore inbox = new SimpleInboxStore();
            HistoryEventProducer historyProducer = new HistoryEventProducer(queue);
            MessageProducer messageProducer = new MessageProducer(queue);
            GroupFanoutPlanner planner = new GroupFanoutPlanner(Math.min(200, memberPageSize), 50, 524_288);
            this.ingressListener = new IngressEventListener(
                    messageProducer,
                    historyProducer,
                    membership,
                    seqService,
                    new DefaultMessagePolicyEngine(),
                    planner,
                    stateStore,
                    writer,
                    inbox,
                    historyRepository,
                    true,
                    300_000L);
            ReflectionTestUtils.setField(this.ingressListener, "conversationService", conversationService);

            this.fanoutListener = new GroupFanoutEventListener(
                    objectMapper,
                    membership,
                    planner,
                    messageProducer,
                    stateStore,
                    writer,
                    fanoutJobStore,
                    memberPageSize,
                    60L);
            ReflectionTestUtils.setField(this.fanoutListener, "conversationService", conversationService);
        }

        void bumpGroupVersion(long nextVersion) {
            currentGroupVersion.set(nextVersion);
            ReflectionTestUtils.setField(
                    ingressListener,
                    "groupPermissionCache",
                    new com.cheeseocean.im.common.core.cache.BoundedLocalCache<String, Object>(10_000));
        }

        void drainFanouts() {
            while (drainedFanoutIndex < emittedFanouts.size()) {
                fanoutListener.handle(emittedFanouts.get(drainedFanoutIndex++));
            }
        }
    }

    private static final class SimpleInboxStore implements IngressMessageInboxStore {
        private final Map<String, Long> seqByKey = new ConcurrentHashMap<>();

        @Override
        public List<Claim> claimBatch(List<ClaimRequest> requests, String ownerToken, long nowMillis) {
            List<Claim> claims = new ArrayList<>(requests.size());
            for (ClaimRequest req : requests) {
                claims.add(new Claim(req.key(), ClaimStatus.ACQUIRED, seqByKey.getOrDefault(req.key(), 0L), nowMillis + 60_000L));
            }
            return claims;
        }

        @Override
        public Map<String, Long> bindSequences(List<SequenceBinding> bindings, String ownerToken) {
            Map<String, Long> out = new LinkedHashMap<>();
            for (SequenceBinding b : bindings) {
                long seq = seqByKey.computeIfAbsent(b.key(), ignored -> b.proposedSeq());
                out.put(b.key(), seq);
            }
            return out;
        }

        @Override
        public void completeBatch(List<String> keys, String ownerToken) {
        }

        @Override
        public void releaseBatch(List<String> keys, String ownerToken) {
        }
    }

    private static final class InstrumentedStateStore implements ConversationStateStore {
        final Map<String, String> viewReady = new ConcurrentHashMap<>();
        final AtomicInteger readyGetBatchCalls = new AtomicInteger();
        final AtomicInteger probeClaimBatchCalls = new AtomicInteger();
        final AtomicInteger casBatchCalls = new AtomicInteger();

        @Override
        public void setConversationMaxSeq(String conversationId, long seq) {
        }

        @Override
        public Long getConversationMaxSeq(String conversationId) {
            return null;
        }

        @Override
        public void setUserMaxSeq(String userId, String conversationId, long seq) {
        }

        @Override
        public void advanceUserMaxSeq(String userId, String conversationId, long maxSeq, int unreadDelta) {
        }

        @Override
        public Long getUserMaxSeq(String userId, String conversationId) {
            return null;
        }

        @Override
        public void setUserReadSeq(String userId, String conversationId, long readSeq) {
        }

        @Override
        public Long getUserReadSeq(String userId, String conversationId) {
            return null;
        }

        @Override
        public ReadState advanceReadState(
                String userId, String conversationId, long requestedReadSeq,
                long knownReadSeq, long knownMaxSeq) {
            return new ReadState(requestedReadSeq, 0, false);
        }

        @Override
        public ReadState advanceReadState(
                String userId, String conversationId, long requestedReadSeq,
                long knownReadSeq, long knownMaxSeq, Integer exactUnread) {
            return new ReadState(requestedReadSeq, 0, false);
        }

        @Override
        public int getUnread(String userId, String conversationId) {
            return 0;
        }

        @Override
        public void incrementUnread(String userId, String conversationId) {
        }

        @Override
        public void invalidateUnread(String userId, String conversationId) {
        }

        @Override
        public void setUnread(String userId, String conversationId, int unreadCount) {
        }

        @Override
        public String getConversationViewReadyToken(String conversationId) {
            return viewReady.get(conversationId);
        }

        @Override
        public Map<String, String> getConversationViewReadyTokens(Collection<String> conversationIds) {
            readyGetBatchCalls.incrementAndGet();
            Map<String, String> out = new LinkedHashMap<>();
            for (String id : conversationIds) {
                String tok = viewReady.get(id);
                if (tok != null) {
                    out.put(id, tok);
                }
            }
            return out;
        }

        @Override
        public String claimConversationViewProbeTokenIfAbsent(String conversationId) {
            return viewReady.computeIfAbsent(conversationId, ignored -> VIEW_PENDING_PROBE_PREFIX + UUID.randomUUID());
        }

        @Override
        public Map<String, String> claimConversationViewProbeTokensIfAbsent(Collection<String> conversationIds) {
            probeClaimBatchCalls.incrementAndGet();
            Map<String, String> out = new LinkedHashMap<>();
            for (String id : conversationIds) {
                out.put(id, claimConversationViewProbeTokenIfAbsent(id));
            }
            return out;
        }

        @Override
        public boolean markConversationViewReadyIfUnchanged(
                String conversationId,
                String expectedToken,
                String readyValue) {
            synchronized (viewReady) {
                String current = viewReady.get(conversationId);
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
                if (expectedToken == null) {
                    if (current != null) {
                        return false;
                    }
                    viewReady.put(conversationId, readyValue);
                    return true;
                }
                if (!expectedToken.equals(current)) {
                    return false;
                }
                viewReady.put(conversationId, readyValue);
                return true;
            }
        }

        @Override
        public void markConversationViewsReadyIfUnchanged(List<ViewReadyCasUpdate> updates) {
            casBatchCalls.incrementAndGet();
            for (ViewReadyCasUpdate u : updates) {
                markConversationViewReadyIfUnchanged(u.conversationId(), u.expectedToken(), u.readyValue());
            }
        }

        @Override
        public void invalidateConversationViewReady(String conversationId) {
            viewReady.put(conversationId, VIEW_DELETED_PREFIX + UUID.randomUUID());
        }
    }

    private static final class InstrumentedConversationService implements ConversationService {
        final Map<String, UserConversation> views = new ConcurrentHashMap<>();
        final AtomicInteger singleEnsureRpcCalls = new AtomicInteger();
        final AtomicInteger groupEnsureRpcCalls = new AtomicInteger();
        final AtomicInteger insertLogCount = new AtomicInteger();

        @Override
        public Set<String> ensureSingleChatConversations(List<EnsureSingleConversationRequest> requests) {
            singleEnsureRpcCalls.incrementAndGet();
            Set<String> confirmed = new LinkedHashSet<>();
            for (EnsureSingleConversationRequest req : requests) {
                if (req.getTriggerSeq() <= 0L) {
                    throw new IllegalArgumentException("triggerSeq must be positive");
                }
                insertView(req.getSenderId(), req.getConversationId());
                insertView(req.getReceiverId(), req.getConversationId());
                confirmed.add(req.getConversationId());
            }
            return confirmed;
        }

        @Override
        public boolean ensureGroupChatConversations(
                String groupId,
                String conversationId,
                List<String> userIds,
                long triggerSeq) {
            groupEnsureRpcCalls.incrementAndGet();
            if (triggerSeq <= 0L) {
                throw new IllegalArgumentException("triggerSeq must be positive");
            }
            for (String uid : userIds) {
                insertView(uid, conversationId);
            }
            return true;
        }

        private void insertView(String ownerId, String convId) {
            UserConversation c = new UserConversation();
            c.setOwnerUserId(ownerId);
            c.setConversationId(convId);
            if (views.putIfAbsent(ownerId + "\0" + convId, c) == null) {
                insertLogCount.incrementAndGet();
            }
        }

        @Override
        public UserConversation getConversation(String ownerUserId, String conversationId) {
            return views.get(ownerUserId + "\0" + conversationId);
        }

        @Override
        public List<UserConversation> getConversations(String ownerUserId, List<String> conversationIds) {
            return List.of();
        }

        @Override
        public List<UserConversation> getAllConversations(String ownerUserId) {
            return List.of();
        }

        @Override
        public List<String> getConversationIds(String ownerUserId) {
            return List.of();
        }

        @Override
        public long getConversationIdsHash(String ownerUserId) {
            return 0L;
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
                String ownerUserId, String versionId, long version, long idHash) {
            return new ConversationIncrementalSyncResult();
        }

        @Override
        public int getReceiveOption(String ownerUserId, String conversationId) {
            return 0;
        }

        @Override
        public List<String> getOfflinePushUserIds(String conversationId, List<String> candidateUserIds) {
            return List.of();
        }

        @Override
        public void setConversations(List<String> userIds, SetConversationRequest request) {
        }

        @Override
        public void deleteConversation(String ownerUserId, String conversationId) {
            views.remove(ownerUserId + "\0" + conversationId);
        }
    }
}
