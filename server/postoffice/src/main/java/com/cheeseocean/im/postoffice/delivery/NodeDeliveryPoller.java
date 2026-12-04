package com.cheeseocean.im.postoffice.delivery;

import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageReq;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageResp;
import com.cheeseocean.im.common.api.dto.route.NodeQueueMessage;
import com.cheeseocean.im.common.api.dto.user.KickoffCommand;
import com.cheeseocean.im.common.api.enums.DispatchResultCode;
import com.cheeseocean.im.common.api.enums.NodeDeliveryOutcomeCode;
import com.cheeseocean.im.common.api.enums.NodeQueueMessageType;
import com.cheeseocean.im.common.core.constants.RedisKeys;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import com.cheeseocean.im.common.core.queue.NodeQueueRedisScripts;
import com.cheeseocean.im.postoffice.api.OnlineDispatcherImpl;
import com.cheeseocean.im.postoffice.config.NodeIdentityProvider;
import com.cheeseocean.im.postoffice.config.ServerProperties;
import com.cheeseocean.im.postoffice.connection.ConnectionManager;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * 节点投递队列消费者：批量优先领取（控制队列优先于聊天队列）+ 自适应退避 + 按用户分片并发投递。
 *
 * <p>为什么从单线程单条轮询升级为批量分片并发：
 * <ol>
 *   <li>百万在线下每秒数万条在线投递若走单线程单条 Lua + 同步等待 writeFuture，
 *       1 个慢客户端触发 writeTimeout 就会阻塞整个网关节点所有用户的消息下发。</li>
 *   <li>通过 {@link NodeQueueRedisScripts#CLAIM_BATCH} 单 RTT 批量领取最多 64 条，
 *       优先消费 {@code control} 队列中的 {@code KICKOFF} 并交给独立控制线程执行，彻底消除踢线队头阻塞。</li>
 *   <li>普通投递按 {@code userId} 哈希到单线程分片 worker，同一用户严格保序，不同用户并行投递，
 *       并由 {@code Semaphore(maxInFlight)} 提供背压防止慢客户端撑爆堆内存。</li>
 *   <li>空闲轮询采用 {@code 1->2->5->10->20ms} 自适应退避，替代固定 100ms 休眠，显著降低消息端到端延迟。</li>
 * </ol>
 */
@Component
public class NodeDeliveryPoller {

    private static final Logger log = CommonLoggers.POSTOFFICE;
    private static final int MAX_RETRY_COUNT = 5;
    private static final long[] IDLE_BACKOFF_MILLIS = {1L, 2L, 5L, 10L, 20L};
    private static final long FAILURE_BACKOFF_MILLIS = 500L;
    private static final long RECOVERY_INTERVAL_MILLIS = 5_000L;
    private static final int MAX_RECOVERY_BATCH = 100;

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final OnlineDispatcherImpl onlineDispatcher;
    private final ConnectionManager connectionManager;
    private final NodeDeliveryOutcomeProducer outcomeProducer;
    private final String controlQueueKey;
    private final String queueKey;
    private final String processingQueueKey;
    private final String processingLeaseKey;
    private final String deadLetterQueueKey;
    private final String nodeId;
    private final int batchSize;
    private final Semaphore inFlightPermits;
    private final ExecutorService controlWorker;
    private final ExecutorService[] deliveryWorkers;
    private final Thread pollerThread;
    private volatile boolean running = true;
    private volatile long lastDepthSampleAt;
    private volatile long lastRecoveryAt;

    @Autowired
    public NodeDeliveryPoller(StringRedisTemplate redisTemplate,
                              ObjectMapper objectMapper,
                              OnlineDispatcherImpl onlineDispatcher,
                              ConnectionManager connectionManager,
                              NodeIdentityProvider nodeIdentityProvider,
                              NodeDeliveryOutcomeProducer outcomeProducer,
                              ServerProperties serverProperties) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.onlineDispatcher = onlineDispatcher;
        this.connectionManager = connectionManager;
        this.outcomeProducer = outcomeProducer;
        this.nodeId = nodeIdentityProvider.getNodeId();
        this.controlQueueKey = RedisKeys.deliveryNodeControlQueue(nodeId);
        this.queueKey = RedisKeys.deliveryNodeQueue(nodeId);
        this.processingQueueKey = RedisKeys.deliveryNodeProcessingQueue(nodeId);
        this.processingLeaseKey = processingQueueKey + ":leases";
        this.deadLetterQueueKey = RedisKeys.deliveryNodeDeadLetterQueue(nodeId);

        ServerProperties.DeliveryConfig deliveryConfig = serverProperties.getDelivery();
        this.batchSize = Math.max(1, deliveryConfig.getPollerBatchSize());
        int workerCount = Math.max(1, deliveryConfig.getActualPollerWorkers());
        int maxInFlight = Math.max(batchSize, deliveryConfig.getPollerMaxInFlight());
        this.inFlightPermits = new Semaphore(maxInFlight);
        this.controlWorker = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "node-delivery-control");
            thread.setDaemon(true);
            return thread;
        });
        this.deliveryWorkers = new ExecutorService[workerCount];
        for (int index = 0; index < workerCount; index++) {
            final int shard = index;
            this.deliveryWorkers[index] = Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "node-delivery-worker-" + shard);
                thread.setDaemon(true);
                return thread;
            });
        }
        this.pollerThread = new Thread(this::pollLoop, "node-delivery-poller");
        this.pollerThread.setDaemon(true);
    }

    /** 兼容测试与不传 ServerProperties 的构造入口，采用默认百万级配置。 */
    public NodeDeliveryPoller(StringRedisTemplate redisTemplate,
                              ObjectMapper objectMapper,
                              OnlineDispatcherImpl onlineDispatcher,
                              ConnectionManager connectionManager,
                              NodeIdentityProvider nodeIdentityProvider,
                              NodeDeliveryOutcomeProducer outcomeProducer) {
        this(redisTemplate, objectMapper, onlineDispatcher, connectionManager,
                nodeIdentityProvider, outcomeProducer, new ServerProperties());
    }

    @PostConstruct
    void start() {
        pollerThread.start();
        log.info("NodeDeliveryPoller started, queueKey={}, controlQueueKey={}, workers={}, batchSize={}",
                queueKey, controlQueueKey, deliveryWorkers.length, batchSize);
    }

    @PreDestroy
    void stop() {
        running = false;
        pollerThread.interrupt();
        controlWorker.shutdown();
        for (ExecutorService worker : deliveryWorkers) {
            worker.shutdown();
        }
        log.info("NodeDeliveryPoller stopping, queueKey={}", queueKey);
    }

    private void pollLoop() {
        log.info("NodeDeliveryPoller poll loop started, queueKey={}", queueKey);
        int emptyPolls = 0;
        while (running && !Thread.currentThread().isInterrupted()) {
            try {
                recoverExpiredMessagesIfDue();
                int budget = acquirePollBudget();
                if (budget <= 0) {
                    continue;
                }
                String batchPrefix = UUID.randomUUID().toString();
                List<?> claimed = redisTemplate.execute(NodeQueueRedisScripts.CLAIM_BATCH,
                        List.of(controlQueueKey, queueKey, processingQueueKey, processingLeaseKey),
                        batchPrefix,
                        Long.toString(System.currentTimeMillis() + NodeQueueRedisScripts.PROCESSING_LEASE_MILLIS),
                        Long.toString(NodeQueueRedisScripts.MAX_PROCESSING_SIZE),
                        Long.toString(NodeQueueRedisScripts.QUEUE_TTL_SECONDS),
                        Integer.toString(budget));
                int itemCount = claimed == null ? 0 : claimed.size() / 2;
                if (itemCount > 0) {
                    emptyPolls = 0;
                    ImMetrics.nodeDeliveryBatch(itemCount);
                    dispatchClaimedBatch(claimed, itemCount);
                } else {
                    long sleepMs = IDLE_BACKOFF_MILLIS[Math.min(emptyPolls, IDLE_BACKOFF_MILLIS.length - 1)];
                    if (emptyPolls < IDLE_BACKOFF_MILLIS.length - 1) {
                        emptyPolls++;
                    }
                    TimeUnit.MILLISECONDS.sleep(sleepMs);
                }
                sampleQueueDepth();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                log.error("NodeDeliveryPoller error, queueKey={}", queueKey, e);
                try {
                    TimeUnit.MILLISECONDS.sleep(FAILURE_BACKOFF_MILLIS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        log.info("NodeDeliveryPoller poll loop stopped, queueKey={}", queueKey);
    }

    private int acquirePollBudget() throws InterruptedException {
        int available = inFlightPermits.availablePermits();
        if (available > 0) {
            return Math.min(batchSize, available);
        }
        if (inFlightPermits.tryAcquire(1, 5, TimeUnit.MILLISECONDS)) {
            inFlightPermits.release(1);
            return Math.min(batchSize, Math.max(1, inFlightPermits.availablePermits()));
        }
        return 0;
    }

    private void dispatchClaimedBatch(List<?> claimed, int itemCount) throws InterruptedException {
        for (int index = 0; index < itemCount; index++) {
            String claimId = asString(claimed.get(index * 2));
            String json = asString(claimed.get(index * 2 + 1));
            if (claimId == null || json == null) {
                continue;
            }
            inFlightPermits.acquire();
            try {
                routeToWorker(claimId, json);
            } catch (RuntimeException exception) {
                inFlightPermits.release();
                throw exception;
            }
        }
    }

    private void routeToWorker(String claimId, String json) {
        NodeQueueMessage message;
        try {
            message = objectMapper.readValue(json, NodeQueueMessage.class);
        } catch (Exception malformed) {
            // 非法 JSON 交由控制线程快速转入死信，避免占满普通投递分片
            submitTask(controlWorker, () -> moveMalformedToDeadLetter(claimId, json, malformed));
            return;
        }
        NodeQueueMessageType type;
        try {
            type = NodeQueueMessageType.fromCode(message.getType());
        } catch (RuntimeException unsupported) {
            submitTask(controlWorker, () -> retryOrDeadLetter(claimId, json, message, unsupported));
            return;
        }
        if (type == NodeQueueMessageType.KICKOFF) {
            submitTask(controlWorker, () -> consumeKickoff(claimId, json, message));
            return;
        }
        if (type == NodeQueueMessageType.DELIVERY) {
            DispatchMessageReq req;
            try {
                req = objectMapper.readValue(message.getPayload(), DispatchMessageReq.class);
            } catch (Exception malformedPayload) {
                submitTask(deliveryWorkers[0], () -> retryOrDeadLetter(claimId, json, message, malformedPayload));
                return;
            }
            int shard = shardForUser(req.getUserId());
            submitTask(deliveryWorkers[shard], () -> consumeDelivery(claimId, json, message, req));
            return;
        }
        submitTask(controlWorker, () -> retryOrDeadLetter(
                claimId, json, message,
                new IllegalArgumentException("Unsupported node queue message type: " + message.getType())));
    }

    private void submitTask(ExecutorService worker, Runnable task) {
        worker.execute(() -> {
            try {
                task.run();
            } finally {
                inFlightPermits.release();
            }
        });
    }

    private int shardForUser(String userId) {
        if (deliveryWorkers.length <= 1 || userId == null) {
            return 0;
        }
        int hash = userId.hashCode();
        hash ^= (hash >>> 16);
        return Math.floorMod(hash, deliveryWorkers.length);
    }

    private void recoverExpiredMessagesIfDue() {
        long now = System.currentTimeMillis();
        if (now - lastRecoveryAt < RECOVERY_INTERVAL_MILLIS) {
            return;
        }
        lastRecoveryAt = now;
        int count = 0;
        for (int i = 0; i < MAX_RECOVERY_BATCH; i++) {
            Long result = redisTemplate.execute(NodeQueueRedisScripts.RECOVER_EXPIRED,
                    List.of(processingQueueKey, processingLeaseKey, queueKey),
                    Long.toString(now), Long.toString(NodeQueueRedisScripts.MAX_QUEUE_SIZE),
                    Long.toString(NodeQueueRedisScripts.QUEUE_TTL_SECONDS),
                    Long.toString(now + NodeQueueRedisScripts.PROCESSING_LEASE_MILLIS));
            if (result == null || result == 0L || result == -1L) {
                break;
            }
            if (result == 1L) {
                count++;
            }
        }
        if (count > 0) {
            log.warn("Recovered unacknowledged node messages, queueKey={}, count={}", queueKey, count);
        }
    }

    private void consumeKickoff(String claimId, String json, NodeQueueMessage message) {
        try {
            executeKickoff(message.getPayload());
            ackClaim(claimId);
        } catch (Exception exception) {
            retryOrDeadLetter(claimId, json, message, exception);
        }
    }

    private void consumeDelivery(String claimId, String json, NodeQueueMessage message, DispatchMessageReq req) {
        try {
            dispatchMessage(req);
            ackClaim(claimId);
        } catch (DeliveryPendingException pending) {
            // 保留 processing claim，等待租约回收后再验证 dedup 终态，避免快速重试耗尽次数。
            log.debug("Node delivery still pending, claimId={}, queueKey={}", claimId, queueKey);
        } catch (Exception exception) {
            retryOrDeadLetter(claimId, json, message, exception);
        }
    }

    private void ackClaim(String claimId) {
        Long acknowledged = redisTemplate.execute(NodeQueueRedisScripts.ACK,
                List.of(processingQueueKey, processingLeaseKey), claimId);
        if (!Long.valueOf(1L).equals(acknowledged)) {
            throw new IllegalStateException("Node processing claim disappeared before ACK");
        }
    }

    private void moveMalformedToDeadLetter(String claimId, String json, Exception malformed) {
        try {
            completeClaim(claimId, json, deadLetterQueueKey, true);
            ImMetrics.nodeRetry("malformed");
            log.error("Malformed node message moved to dead letter queue, queueKey={}", queueKey, malformed);
        } catch (Exception infrastructureFailure) {
            ImMetrics.nodeRetry("infrastructure_error");
            log.error("Failed to move malformed node claim to dead letter, queueKey={}, claimId={}",
                    queueKey, claimId, infrastructureFailure);
        }
    }

    private void retryOrDeadLetter(String claimId, String json, NodeQueueMessage message, Exception cause) {
        message.setRetryCount(message.getRetryCount() + 1);
        try {
            boolean dead = message.getRetryCount() >= MAX_RETRY_COUNT;
            if (dead) {
                publishFinalFailure(message, cause);
            }
            String retriedJson = objectMapper.writeValueAsString(message);
            String retryQueueKey = isKickoff(message) ? controlQueueKey : queueKey;
            Long result = completeClaim(claimId, retriedJson, dead ? deadLetterQueueKey : retryQueueKey, dead);
            if (Long.valueOf(-1L).equals(result)) {
                ImMetrics.nodeRetry("ready_overflow");
                log.error("Node ready queue full; claim retained with renewed lease, queueKey={}", queueKey, cause);
            } else if (dead) {
                ImMetrics.nodeRetry("dead");
                log.error("Node message moved to bounded dead letter queue, queueKey={}, retryCount={}",
                        queueKey, message.getRetryCount(), cause);
            } else {
                ImMetrics.nodeRetry("requeued");
                log.warn("Node message requeued, queueKey={}, retryCount={}", queueKey, message.getRetryCount(), cause);
            }
        } catch (Exception infrastructureFailure) {
            ImMetrics.nodeRetry("infrastructure_error");
            log.error("Failed to move node processing claim; lease recovery will retry, queueKey={}, claimId={}",
                    queueKey, claimId, infrastructureFailure);
        }
    }

    private boolean isKickoff(NodeQueueMessage message) {
        try {
            return NodeQueueMessageType.fromCode(message.getType()) == NodeQueueMessageType.KICKOFF;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private void sampleQueueDepth() {
        long now = System.currentTimeMillis();
        if (now - lastDepthSampleAt < 1_000L) {
            return;
        }
        lastDepthSampleAt = now;
        updateDepth("control", controlQueueKey);
        updateDepth("ready", queueKey);
        updateDepth("processing", processingQueueKey);
        updateDepth("dead", deadLetterQueueKey);
    }

    private void updateDepth(String state, String key) {
        Long size = state.equals("processing")
                ? redisTemplate.opsForHash().size(key)
                : redisTemplate.opsForList().size(key);
        ImMetrics.nodeQueueDepth(nodeId, state, size == null ? 0 : size);
    }

    private Long completeClaim(String claimId, String targetJson, String targetQueueKey, boolean deadLetter) {
        long capacity = deadLetter ? NodeQueueRedisScripts.MAX_DEAD_LETTER_SIZE : NodeQueueRedisScripts.MAX_QUEUE_SIZE;
        Long moved = redisTemplate.execute(NodeQueueRedisScripts.COMPLETE,
                List.of(processingQueueKey, processingLeaseKey, targetQueueKey), claimId, targetJson,
                Long.toString(capacity), Long.toString(NodeQueueRedisScripts.QUEUE_TTL_SECONDS),
                deadLetter ? "1" : "0",
                Long.toString(System.currentTimeMillis() + NodeQueueRedisScripts.PROCESSING_LEASE_MILLIS));
        if (!Long.valueOf(1L).equals(moved)) {
            if (Long.valueOf(-1L).equals(moved)) {
                return moved;
            }
            throw new IllegalStateException("Node processing message disappeared before atomic move");
        }
        return moved;
    }

    private void dispatchMessage(DispatchMessageReq req) throws Exception {
        DispatchMessageResp resp = onlineDispatcher.dispatchMessage(req);
        if (resp == null || resp.getResults() == null || resp.getResults().isEmpty()) {
            throw new IllegalStateException("Local dispatch returned no result for userId=" + req.getUserId());
        }
        boolean anyDelivered = false;
        for (var result : resp.getResults()) {
            if (result == null) {
                throw new IllegalStateException("Local dispatch returned null connection result");
            }
            if (result.isSuccess()) {
                anyDelivered = true;
                continue;
            }
            DispatchResultCode code = DispatchResultCode.fromCode(result.getCode());
            if (code == DispatchResultCode.CONNECTION_NOT_FOUND) {
                // 路由已陈旧属于当前节点的终态，postman 会按用户级结果决定离线推送。
                continue;
            }
            if (code == DispatchResultCode.DELIVERY_IN_PROGRESS
                    || code == DispatchResultCode.WRITE_PENDING) {
                throw new DeliveryPendingException();
            }
            throw new IllegalStateException(
                    "Local dispatch failed, userId=" + req.getUserId() + ", code=" + result.getCode());
        }
        outcomeProducer.publish(
                nodeId,
                req,
                anyDelivered
                        ? NodeDeliveryOutcomeCode.DELIVERED
                        : NodeDeliveryOutcomeCode.NO_ACTIVE_CONNECTION,
                resp,
                null);
    }

    private void executeKickoff(String json) throws Exception {
        KickoffCommand command = objectMapper.readValue(json, KickoffCommand.class);
        if (command.getConnectionId() != null && !command.getConnectionId().isBlank()) {
            connectionManager.kickConnectionById(
                    command.getConnectionId(),
                    command.getLoginLeaseGeneration(),
                    command.getReason());
        } else if (command.getDeviceId() != null && !command.getDeviceId().isBlank()
                && command.getUserId() != null && !command.getUserId().isBlank()) {
            connectionManager.kickDeviceConnections(command.getUserId(), command.getDeviceId(), command.getReason());
        } else if (command.getSessionId() != null && !command.getSessionId().isBlank()) {
            connectionManager.kickSessionConnections(command.getSessionId(), command.getReason());
        } else if (command.getUserId() != null && !command.getUserId().isBlank()) {
            connectionManager.kickUserConnections(command.getUserId(), command.getReason());
        }
    }

    private void publishFinalFailure(NodeQueueMessage message, Exception cause) throws Exception {
        if (NodeQueueMessageType.fromCode(message.getType()) != NodeQueueMessageType.DELIVERY) {
            return;
        }
        DispatchMessageReq request = objectMapper.readValue(message.getPayload(), DispatchMessageReq.class);
        outcomeProducer.publish(
                nodeId,
                request,
                NodeDeliveryOutcomeCode.FAILED_FINAL,
                null,
                cause == null ? "node delivery retry exhausted" : cause.getClass().getSimpleName());
    }

    private static String asString(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof byte[] bytes) {
            return new String(bytes, StandardCharsets.UTF_8);
        }
        return String.valueOf(value);
    }

    private static final class DeliveryPendingException extends Exception {
    }
}
