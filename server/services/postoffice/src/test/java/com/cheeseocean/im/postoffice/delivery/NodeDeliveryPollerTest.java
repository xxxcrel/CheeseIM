package com.cheeseocean.im.postoffice.delivery;

import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageReq;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageResp;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchResult;
import com.cheeseocean.im.common.api.dto.route.NodeQueueMessage;
import com.cheeseocean.im.common.api.dto.user.KickoffCommand;
import com.cheeseocean.im.common.api.enums.NodeQueueMessageType;
import com.cheeseocean.im.common.core.constants.RedisKeys;
import com.cheeseocean.im.common.core.queue.NodeQueueRedisScripts;
import com.cheeseocean.im.postoffice.api.OnlineDispatcherImpl;
import com.cheeseocean.im.postoffice.config.NodeIdentityProvider;
import com.cheeseocean.im.postoffice.config.ServerProperties;
import com.cheeseocean.im.postoffice.connection.ConnectionManager;
import com.cheeseocean.im.postoffice.kickoff.NodeCommandPublisher;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.ListOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 单元测试覆盖 {@link NodeDeliveryPoller} 的批量优先领取与多 worker 分片并发消费逻辑：
 * <ul>
 *   <li>CLAIM_BATCH 优先消费 control 队列，再消费 ready 队列，投递成功后 ACK processing</li>
 *   <li>慢客户端投递不阻塞独立 controlWorker 的 KICKOFF 以及其他分片用户的并行投递</li>
 *   <li>本地投递失败 → 从 processing 放回原队列重试</li>
 *   <li>非法 JSON → 移入死信队列</li>
 *   <li>shutdown → 轮询与工作线程池平稳退出</li>
 * </ul>
 */
class NodeDeliveryPollerTest {

    private StringRedisTemplate redisTemplate;
    @SuppressWarnings("unchecked")
    private ListOperations<String, String> listOps;
    @SuppressWarnings("unchecked")
    private HashOperations<String, Object, Object> hashOps;
    private ObjectMapper objectMapper;
    private OnlineDispatcherImpl onlineDispatcher;
    private ConnectionManager connectionManager;
    private NodeIdentityProvider nodeIdentityProvider;
    private NodeDeliveryOutcomeProducer outcomeProducer;
    private NodeDeliveryPoller poller;

    private String control;
    private String ready;
    private String processing;
    private String leases;
    private String dead;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        redisTemplate = mock(StringRedisTemplate.class);
        listOps = mock(ListOperations.class);
        hashOps = mock(HashOperations.class);
        objectMapper = new ObjectMapper();
        onlineDispatcher = mock(OnlineDispatcherImpl.class);
        connectionManager = mock(ConnectionManager.class);
        nodeIdentityProvider = mock(NodeIdentityProvider.class);
        outcomeProducer = mock(NodeDeliveryOutcomeProducer.class);

        when(redisTemplate.opsForList()).thenReturn(listOps);
        when(redisTemplate.opsForHash()).thenReturn(hashOps);
        when(redisTemplate.execute(eq(NodeQueueRedisScripts.RECOVER_EXPIRED), anyList(), any(Object[].class)))
                .thenReturn(0L);
        when(redisTemplate.execute(eq(NodeQueueRedisScripts.ACK), anyList(), any(Object[].class))).thenReturn(1L);
        when(redisTemplate.execute(eq(NodeQueueRedisScripts.COMPLETE), anyList(), any(Object[].class))).thenReturn(1L);
        when(nodeIdentityProvider.getNodeId()).thenReturn("test-node-1");

        control = RedisKeys.deliveryNodeControlQueue("test-node-1");
        ready = RedisKeys.deliveryNodeQueue("test-node-1");
        processing = RedisKeys.deliveryNodeProcessingQueue("test-node-1");
        leases = processing + ":leases";
        dead = RedisKeys.deliveryNodeDeadLetterQueue("test-node-1");
    }

    @AfterEach
    void tearDown() {
        if (poller != null) {
            poller.stop();
        }
    }

    @Test
    void pollLoopShouldDispatchWhenBatchClaimed() throws Exception {
        DispatchMessageReq req = new DispatchMessageReq();
        req.setUserId("userB");

        String json = objectMapper.writeValueAsString(NodeQueueMessage.of(
                NodeQueueMessageType.DELIVERY, objectMapper.writeValueAsString(req)));
        when(redisTemplate.execute(eq(NodeQueueRedisScripts.CLAIM_BATCH),
                eq(List.of(control, ready, processing, leases)), any(Object[].class)))
                .thenReturn(List.of("claim-1", json))
                .thenAnswer(invocation -> { poller.stop(); return List.of(); });

        DispatchMessageResp resp = new DispatchMessageResp();
        resp.setResults(List.of(new DispatchResult("conn-1", true, "OK", "delivered")));
        when(onlineDispatcher.dispatchMessage(any(DispatchMessageReq.class))).thenReturn(resp);

        poller = new NodeDeliveryPoller(redisTemplate, objectMapper, onlineDispatcher, connectionManager,
                nodeIdentityProvider, outcomeProducer);
        poller.start();

        verify(onlineDispatcher, timeout(3000)).dispatchMessage(any(DispatchMessageReq.class));
        verify(redisTemplate, timeout(3000)).execute(eq(NodeQueueRedisScripts.ACK),
                eq(List.of(processing, leases)), eq("claim-1"));
    }

    @Test
    void slowDeliveryMustNotBlockKickoffOrOtherShardDelivery() throws Exception {
        ServerProperties props = new ServerProperties();
        props.getDelivery().setPollerWorkers(4);

        String slowUser = "user-slow";
        String fastUser = findDifferentShardUser(slowUser, 4);

        DispatchMessageReq slowReq = new DispatchMessageReq();
        slowReq.setUserId(slowUser);
        DispatchMessageReq fastReq = new DispatchMessageReq();
        fastReq.setUserId(fastUser);
        KickoffCommand kickoff = new KickoffCommand();
        kickoff.setConnectionId("conn-old");
        kickoff.setReason("kicked");

        String slowJson = objectMapper.writeValueAsString(NodeQueueMessage.of(
                NodeQueueMessageType.DELIVERY, objectMapper.writeValueAsString(slowReq)));
        String fastJson = objectMapper.writeValueAsString(NodeQueueMessage.of(
                NodeQueueMessageType.DELIVERY, objectMapper.writeValueAsString(fastReq)));
        String kickoffJson = objectMapper.writeValueAsString(NodeQueueMessage.of(
                NodeQueueMessageType.KICKOFF, objectMapper.writeValueAsString(kickoff)));

        when(redisTemplate.execute(eq(NodeQueueRedisScripts.CLAIM_BATCH), anyList(), any(Object[].class)))
                .thenReturn(List.of("c-slow", slowJson, "c-kick", kickoffJson, "c-fast", fastJson))
                .thenAnswer(invocation -> { poller.stop(); return List.of(); });

        CountDownLatch slowEntered = new CountDownLatch(1);
        CountDownLatch releaseSlow = new CountDownLatch(1);
        DispatchMessageResp okResp = new DispatchMessageResp();
        okResp.setResults(List.of(new DispatchResult("conn-ok", true, "OK", "delivered")));

        when(onlineDispatcher.dispatchMessage(argThat(r -> r != null && slowUser.equals(r.getUserId()))))
                .thenAnswer(invocation -> {
                    slowEntered.countDown();
                    assertTrue(releaseSlow.await(5, TimeUnit.SECONDS));
                    return okResp;
                });
        when(onlineDispatcher.dispatchMessage(argThat(r -> r != null && fastUser.equals(r.getUserId()))))
                .thenReturn(okResp);

        poller = new NodeDeliveryPoller(redisTemplate, objectMapper, onlineDispatcher, connectionManager,
                nodeIdentityProvider, outcomeProducer, props);
        poller.start();

        try {
            assertTrue(slowEntered.await(3, TimeUnit.SECONDS), "慢用户投递应已开始");
            // 慢用户仍阻塞期间，同批 KICKOFF 与另一分片快用户必须立刻完成并 ACK！
            verify(connectionManager, timeout(3000)).kickConnectionById("conn-old", null, "kicked");
            verify(redisTemplate, timeout(3000)).execute(eq(NodeQueueRedisScripts.ACK),
                    eq(List.of(processing, leases)), eq("c-kick"));
            verify(redisTemplate, timeout(3000)).execute(eq(NodeQueueRedisScripts.ACK),
                    eq(List.of(processing, leases)), eq("c-fast"));
        } finally {
            releaseSlow.countDown();
        }
        verify(redisTemplate, timeout(3000)).execute(eq(NodeQueueRedisScripts.ACK),
                eq(List.of(processing, leases)), eq("c-slow"));
    }

    @Test
    void kickoffPublisherShouldEnqueueToDedicatedControlQueueAndClaimBatchPrioritizesIt() {
        NodeCommandPublisher publisher = new NodeCommandPublisher(redisTemplate, objectMapper);
        when(redisTemplate.execute(eq(NodeQueueRedisScripts.ENQUEUE), eq(List.of(control)), any(Object[].class)))
                .thenReturn(1L);

        KickoffCommand cmd = new KickoffCommand();
        cmd.setConnectionId("conn-1");
        assertTrue(publisher.publishKickoff("test-node-1", cmd));

        verify(redisTemplate).execute(eq(NodeQueueRedisScripts.ENQUEUE), eq(List.of(control)), any(Object[].class));
        String lua = NodeQueueRedisScripts.CLAIM_BATCH.getScriptAsString();
        assertTrue(lua.indexOf("RPOP', KEYS[1]") < lua.indexOf("RPOP', KEYS[2]"),
                "CLAIM_BATCH 必须先于普通队列排空 control 优先队列");
    }

    @Test
    void pollLoopShouldNotDispatchWhenEmpty() {
        when(redisTemplate.execute(eq(NodeQueueRedisScripts.CLAIM_BATCH), anyList(), any(Object[].class)))
                .thenAnswer(invocation -> {
                    poller.stop();
                    return List.of();
                });

        poller = new NodeDeliveryPoller(redisTemplate, objectMapper, onlineDispatcher, connectionManager,
                nodeIdentityProvider, outcomeProducer);
        poller.start();

        poller.stop();

        verify(onlineDispatcher, never()).dispatchMessage(any(DispatchMessageReq.class));
    }

    @Test
    void malformedJsonShouldMoveToDeadLetterQueue() {
        String invalid = "{invalid json";
        when(redisTemplate.execute(eq(NodeQueueRedisScripts.CLAIM_BATCH), anyList(), any(Object[].class)))
                .thenReturn(List.of("c-bad", invalid))
                .thenAnswer(invocation -> { poller.stop(); return List.of(); });

        poller = new NodeDeliveryPoller(redisTemplate, objectMapper, onlineDispatcher, connectionManager,
                nodeIdentityProvider, outcomeProducer);
        poller.start();

        verify(redisTemplate, timeout(3000)).execute(eq(NodeQueueRedisScripts.COMPLETE),
                eq(List.of(processing, leases, dead)), any(Object[].class));
        verify(onlineDispatcher, never()).dispatchMessage(any(DispatchMessageReq.class));
    }

    @Test
    void failedDispatchShouldRequeueWithIncrementedRetryCount() throws Exception {
        DispatchMessageReq req = new DispatchMessageReq();
        req.setUserId("userB");
        String json = objectMapper.writeValueAsString(NodeQueueMessage.of(
                NodeQueueMessageType.DELIVERY, objectMapper.writeValueAsString(req)));
        when(redisTemplate.execute(eq(NodeQueueRedisScripts.CLAIM_BATCH), anyList(), any(Object[].class)))
                .thenReturn(List.of("c-fail", json))
                .thenAnswer(invocation -> { poller.stop(); return List.of(); });
        when(onlineDispatcher.dispatchMessage(any())).thenThrow(new IllegalStateException("channel failed"));

        poller = new NodeDeliveryPoller(redisTemplate, objectMapper, onlineDispatcher, connectionManager,
                nodeIdentityProvider, outcomeProducer);
        poller.start();

        verify(redisTemplate, timeout(3000)).execute(eq(NodeQueueRedisScripts.COMPLETE),
                eq(List.of(processing, leases, ready)), any(Object[].class));
    }

    @Test
    void recoveryFailureShouldNotTerminatePoller() throws Exception {
        DispatchMessageReq req = new DispatchMessageReq();
        req.setUserId("user-after-redis-recovery");
        String json = objectMapper.writeValueAsString(NodeQueueMessage.of(
                NodeQueueMessageType.DELIVERY, objectMapper.writeValueAsString(req)));
        when(redisTemplate.execute(eq(NodeQueueRedisScripts.RECOVER_EXPIRED), anyList(), any(Object[].class)))
                .thenThrow(new IllegalStateException("redis unavailable"))
                .thenReturn(0L);
        when(redisTemplate.execute(eq(NodeQueueRedisScripts.CLAIM_BATCH), anyList(), any(Object[].class)))
                .thenReturn(List.of("c-rec", json))
                .thenAnswer(invocation -> { poller.stop(); return List.of(); });
        DispatchMessageResp response = new DispatchMessageResp();
        response.setResults(List.of(new DispatchResult("conn-1", true, "OK", "delivered")));
        when(onlineDispatcher.dispatchMessage(any())).thenReturn(response);

        poller = new NodeDeliveryPoller(redisTemplate, objectMapper, onlineDispatcher, connectionManager,
                nodeIdentityProvider, outcomeProducer);
        poller.start();

        verify(onlineDispatcher, timeout(3000)).dispatchMessage(any());
    }

    @Test
    void infrastructureMoveFailureShouldNotBeMisclassifiedAsMalformed() throws Exception {
        DispatchMessageReq req = new DispatchMessageReq();
        req.setUserId("userB");
        String json = objectMapper.writeValueAsString(NodeQueueMessage.of(
                NodeQueueMessageType.DELIVERY, objectMapper.writeValueAsString(req)));
        when(redisTemplate.execute(eq(NodeQueueRedisScripts.CLAIM_BATCH), anyList(), any(Object[].class)))
                .thenReturn(List.of("c-infra", json))
                .thenAnswer(invocation -> { poller.stop(); return List.of(); });
        when(onlineDispatcher.dispatchMessage(any())).thenThrow(new IllegalStateException("channel failed"));
        when(redisTemplate.execute(eq(NodeQueueRedisScripts.COMPLETE),
                eq(List.of(processing, leases, ready)), any(Object[].class)))
                .thenThrow(new IllegalStateException("redis unavailable"));

        poller = new NodeDeliveryPoller(redisTemplate, objectMapper, onlineDispatcher, connectionManager,
                nodeIdentityProvider, outcomeProducer);
        poller.start();

        verify(redisTemplate, timeout(3000)).execute(eq(NodeQueueRedisScripts.COMPLETE),
                eq(List.of(processing, leases, ready)), any(Object[].class));
        verify(redisTemplate, never()).execute(eq(NodeQueueRedisScripts.COMPLETE),
                eq(List.of(processing, leases, dead)), any(Object[].class));
    }

    @Test
    void readyOverflowShouldRetainClaimInsteadOfSendingToDeadLetter() throws Exception {
        DispatchMessageReq req = new DispatchMessageReq();
        req.setUserId("user-overflow");
        String json = objectMapper.writeValueAsString(NodeQueueMessage.of(
                NodeQueueMessageType.DELIVERY, objectMapper.writeValueAsString(req)));
        when(redisTemplate.execute(eq(NodeQueueRedisScripts.CLAIM_BATCH), anyList(), any(Object[].class)))
                .thenReturn(List.of("c-over", json))
                .thenAnswer(invocation -> { poller.stop(); return List.of(); });
        when(onlineDispatcher.dispatchMessage(any())).thenThrow(new IllegalStateException("channel failed"));
        when(redisTemplate.execute(eq(NodeQueueRedisScripts.COMPLETE),
                eq(List.of(processing, leases, ready)), any(Object[].class)))
                .thenReturn(-1L);

        poller = new NodeDeliveryPoller(redisTemplate, objectMapper, onlineDispatcher, connectionManager,
                nodeIdentityProvider, outcomeProducer);
        poller.start();

        verify(redisTemplate, timeout(3000)).execute(eq(NodeQueueRedisScripts.COMPLETE),
                eq(List.of(processing, leases, ready)), any(Object[].class));
        verify(redisTemplate, never()).execute(eq(NodeQueueRedisScripts.COMPLETE),
                eq(List.of(processing, leases, dead)), any(Object[].class));
    }

    @Test
    void shouldRecoverExpiredClaimBeforeClaimingNextMessage() {
        when(redisTemplate.execute(eq(NodeQueueRedisScripts.RECOVER_EXPIRED), anyList(), any(Object[].class)))
                .thenReturn(1L, 0L);
        when(redisTemplate.execute(eq(NodeQueueRedisScripts.CLAIM_BATCH), anyList(), any(Object[].class)))
                .thenAnswer(invocation -> { poller.stop(); return List.of(); });

        poller = new NodeDeliveryPoller(redisTemplate, objectMapper, onlineDispatcher, connectionManager,
                nodeIdentityProvider, outcomeProducer);
        poller.start();

        verify(redisTemplate, timeout(3000).times(2)).execute(eq(NodeQueueRedisScripts.RECOVER_EXPIRED),
                eq(List.of(processing, leases, ready)), any(Object[].class));
    }

    private static String findDifferentShardUser(String reference, int shards) {
        int refShard = shard(reference, shards);
        for (int i = 1; i < 1000; i++) {
            String candidate = "user-fast-" + i;
            if (shard(candidate, shards) != refShard) {
                return candidate;
            }
        }
        throw new IllegalStateException("Unable to find different shard user");
    }

    private static int shard(String userId, int shards) {
        int h = userId.hashCode();
        h ^= (h >>> 16);
        return Math.floorMod(h, shards);
    }
}
