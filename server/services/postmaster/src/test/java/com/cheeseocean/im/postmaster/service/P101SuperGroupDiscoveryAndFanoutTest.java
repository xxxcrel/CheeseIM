package com.cheeseocean.im.postmaster.service;

import com.cheeseocean.im.common.api.dto.dispatch.ControlNotificationReq;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.group.GroupMemberPage;
import com.cheeseocean.im.common.api.dispatch.ControlNotificationDispatcher;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import com.cheeseocean.im.common.core.queue.KeyedMessage;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import com.cheeseocean.im.postmaster.delivery.OnlineDeliveryDispatcher;
import com.cheeseocean.im.postmaster.sender.MessageProducer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * P1-01 群扩散与超级群尾部成员发现测试：验证单条消息静默后跨多页超级群自动受控续跑至尾部成员、
 * 节流窗内新序号合并补发（不丢最新水位），以及普通群写扩散字节与投递记录计量。
 *
 * @author xxxcrel
 */
class P101SuperGroupDiscoveryAndFanoutTest {

    @Test
    void singleMessageInMultiPageSuperGroupMustContinueBoundedSlicesUntilTailMemberIsReached() throws Exception {
        GroupMembershipFacade membershipFacade = mock(GroupMembershipFacade.class);
        ControlNotificationDispatcher dispatcher = mock(ControlNotificationDispatcher.class);

        // 模拟 6 页成员（单轮上限 2 页，需要自动续跑 3 轮才能覆盖尾部第 6 页成员 tail-member）
        when(membershipFacade.loadGroupMembersPage(eq("mega"), eq(1L), anyLong(), anyString(), anyString(), anyInt()))
                .thenAnswer(inv -> {
                    String afterUser = inv.getArgument(3);
                    int pageNo = afterUser.isEmpty() ? 1 : Integer.parseInt(afterUser.substring(1)) + 1;
                    GroupMemberPage page = new GroupMemberPage();
                    if (pageNo <= 6) {
                        page.setUserIds(List.of(pageNo == 6 ? "tail-member" : "u" + pageNo));
                        page.setHasMore(pageNo < 6);
                        page.setNextJoinedVersion(1L);
                        page.setNextUserId("p" + pageNo);
                        page.setNextEpochId("e" + pageNo);
                    } else {
                        page.setUserIds(List.of());
                        page.setHasMore(false);
                    }
                    return page;
                });

        Set<String> nudgedUsers = new LinkedHashSet<>();
        CountDownLatch reachedTail = new CountDownLatch(1);
        when(dispatcher.dispatchBatch(anyList())).thenAnswer(inv -> {
            List<ControlNotificationReq> batch = inv.getArgument(0);
            synchronized (nudgedUsers) {
                for (ControlNotificationReq req : batch) {
                    nudgedUsers.add(req.getUserId());
                    if ("tail-member".equals(req.getUserId())) {
                        reachedTail.countDown();
                    }
                }
            }
            return batch.stream().map(ignored -> Boolean.TRUE).toList();
        });

        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        SuperGroupSeqNudgeService service = new SuperGroupSeqNudgeService(
                membershipFacade, dispatcher, true, 50L, 2, Runnable::run, scheduler);
        try {
            // 仅发送一条消息后完全静默，不再触发第二次 nudgeIfDue
            service.nudgeIfDue("mega", "g:mega", 1L, 1L);

            assertTrue(reachedTail.await(3, TimeUnit.SECONDS),
                    "单条消息后超级群必须自动受控续跑余页，尾部成员 tail-member 不能永久漏提示");
            assertTrue(nudgedUsers.containsAll(List.of("u1", "u2", "u3", "u4", "u5", "tail-member")));
        } finally {
            service.shutdown();
            scheduler.shutdownNow();
        }
    }

    @Test
    void higherSeqArrivingInsideThrottleWindowMustCoalesceAndDrainAfterWindow() throws Exception {
        GroupMembershipFacade membershipFacade = mock(GroupMembershipFacade.class);
        ControlNotificationDispatcher dispatcher = mock(ControlNotificationDispatcher.class);
        GroupMemberPage singlePage = new GroupMemberPage();
        singlePage.setUserIds(List.of("u1"));
        singlePage.setHasMore(false);
        when(membershipFacade.loadGroupMembersPage(eq("hot-sg"), eq(3L), anyLong(), anyString(), anyString(), anyInt()))
                .thenReturn(singlePage);

        List<Long> observedSeqs = new CopyOnWriteArrayList<>();
        CountDownLatch sawLatest = new CountDownLatch(1);
        when(dispatcher.dispatchBatch(anyList())).thenAnswer(inv -> {
            List<ControlNotificationReq> batch = inv.getArgument(0);
            for (ControlNotificationReq req : batch) {
                String deliveryId = req.getDeliveryId();
                // deliveryId = nudge:g:hot-sg:<seq>:u1
                String[] parts = deliveryId.split(":");
                long seq = Long.parseLong(parts[3]);
                observedSeqs.add(seq);
                if (seq == 105L) {
                    sawLatest.countDown();
                }
            }
            return List.of(true);
        });

        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        SuperGroupSeqNudgeService service = new SuperGroupSeqNudgeService(
                membershipFacade, dispatcher, true, 80L, 10, Runnable::run, scheduler);
        try {
            service.nudgeIfDue("hot-sg", "g:hot-sg", 101L, 3L);
            // 节流窗口内连续产生 102..105，随后静默
            service.nudgeIfDue("hot-sg", "g:hot-sg", 102L, 3L);
            service.nudgeIfDue("hot-sg", "g:hot-sg", 105L, 3L);

            // 节流窗口内不会立刻发第 2 次
            assertEquals(List.of(101L), observedSeqs);
            assertTrue(sawLatest.await(2, TimeUnit.SECONDS),
                    "节流窗口内到达的更高水位 105 必须合并并在窗口结束后补发，不能静默丢失");
            assertEquals(List.of(101L, 105L), observedSeqs);
        } finally {
            service.shutdown();
            scheduler.shutdownNow();
        }
    }

    @Test
    void normalGroupFanoutShouldRecordAmplificationRecordAndByteMetrics() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        io.micrometer.core.instrument.Metrics.addRegistry(registry);
        try {
            QueueAdapter queue = mock(QueueAdapter.class);
            MessageProducer producer = new MessageProducer(queue, new ObjectMapper(), mock(OnlineDeliveryDispatcher.class), 786432);

            Message msg = new Message();
            msg.setServerMsgId("srv-fanout-1");
            msg.setClientMsgId("cli-fanout-1");
            msg.setSenderId("u1");
            msg.setGroupId("normal-500");
            msg.setChatType(ChatType.GROUP);
            msg.setContentType(ContentType.TEXT);
            msg.setSeq(10L);
            msg.setContent("x".repeat(256).getBytes(StandardCharsets.UTF_8));

            List<KeyedMessage<String>> targets = new ArrayList<>();
            for (int i = 1; i <= 50; i++) {
                targets.add(new KeyedMessage<>("g:normal-500:u" + i, "u" + i));
            }
            producer.publishForTargets(List.of(msg), targets);

            assertEquals(50.0, registry.get("cheeseim.group.fanout.records").counter().count());
            assertEquals(50.0 * 256, registry.get("cheeseim.group.fanout.bytes").counter().count());
        } finally {
            io.micrometer.core.instrument.Metrics.removeRegistry(registry);
            registry.close();
        }
    }
}
