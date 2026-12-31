package com.cheeseocean.im.common.core.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.Timer;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * CheeseIM 主链路指标统一入口。
 *
 * <p>使用 Micrometer global registry；没有 MeterRegistry 时所有调用安全退化为空操作。
 * 标签值必须来自有限枚举或固定 topic/provider，禁止传 userId、conversationId 等高基数字段。</p>
 *
 * @author xxxcrel
 */
public final class ImMetrics {

    private static final Map<String, AtomicLong> GAUGES = new ConcurrentHashMap<>();
    private static final Map<String, AtomicReference<Supplier<Number>>> SUPPLIER_GAUGES = new ConcurrentHashMap<>();
    private static final Duration[] STAGE_SLO_BUCKETS = new Duration[]{
            Duration.ofMillis(5),
            Duration.ofMillis(10),
            Duration.ofMillis(25),
            Duration.ofMillis(50),
            Duration.ofMillis(100),
            Duration.ofMillis(250),
            Duration.ofMillis(500),
            Duration.ofSeconds(1),
            Duration.ofMillis(2_500),
            Duration.ofSeconds(5),
            Duration.ofSeconds(10)
    };

    private ImMetrics() {
    }

    public static long startTimer() {
        return System.nanoTime();
    }

    public static void queuePublish(String backend, String topic, boolean success, long startedAtNanos) {
        count("cheeseim.queue.publish", "backend", backend, "topic", topic, "result", result(success));
        time("cheeseim.queue.publish.latency", System.nanoTime() - startedAtNanos,
                "backend", backend, "topic", topic);
    }

    /**
     * 记录 {@code INGRESS} 批消费故障保护触发的分区暂停次数与当前受保护暂停分区数。
     *
     * <p>{@code topic} 与 {@code reason} 仅允许低基数固定枚举值。</p>
     */
    public static void ingressPartitionPaused(String topic, String reason, int pausedPartitionCount) {
        count("cheeseim.queue.ingress.pause", "topic", topic, "reason", reason);
        ingressPausedPartitions(topic, pausedPartitionCount);
    }

    /**
     * 更新 {@code INGRESS} 批消费当前处于故障保护暂停状态的分区数。
     */
    public static void ingressPausedPartitions(String topic, int pausedPartitionCount) {
        setGauge("queue:ingress:paused_partitions:" + topic,
                "cheeseim.queue.ingress.paused.partitions",
                Math.max(0L, pausedPartitionCount),
                "topic", topic);
    }

    public static void ingressBatch(boolean success, int size, long startedAtNanos) {
        count("cheeseim.ingress.batch", "result", result(success));
        count("cheeseim.ingress.messages", Math.max(0, size), "result", result(success));
        time("cheeseim.ingress.batch.latency", System.nanoTime() - startedAtNanos, "result", result(success));
    }

    public static void nodeQueueDepth(String node, String state, long size) {
        String key = node + ':' + state;
        AtomicLong value = GAUGES.computeIfAbsent("node:" + key, ignored -> {
            AtomicLong holder = new AtomicLong();
            Gauge.builder("cheeseim.node.queue.depth", holder, AtomicLong::get)
                    .tag("node", node).tag("state", state).register(Metrics.globalRegistry);
            return holder;
        });
        value.set(Math.max(0, size));
    }

    public static void nodeRetry(String result) {
        count("cheeseim.node.queue.retry", "result", result);
    }

    public static void route(String result) {
        count("cheeseim.online.route.lookup", "result", result);
    }

    public static void dedup(String status) {
        count("cheeseim.delivery.dedup.claim", "status", status);
    }

    public static void readAdvance(String result) {
        count("cheeseim.read.advance", "result", result);
    }

    public static void writer(String writer, String result) {
        count("cheeseim.writer.operation", "writer", writer, "result", result);
    }

    /**
     * 记录 write-behind 当前积压和最老等待时长。
     *
     * <p>writer/state 必须是代码内固定值。传入最老入队毫秒时间戳，
     * 采集时动态计算等待时长，依赖卡死后时长持续增长。</p>
     */
    public static void writerBacklog(String writer, String state, long depth, long oldestQueuedAtMillis) {
        setGauge("writer:depth:" + writer + ':' + state,
                "cheeseim.writer.backlog.depth", Math.max(0, depth),
                "writer", writer, "state", state);
        String key = "writer:oldest:" + writer + ':' + state;
        AtomicLong holder = GAUGES.computeIfAbsent(key, ignored -> {
            AtomicLong gauge = new AtomicLong();
            Gauge.builder("cheeseim.writer.backlog.oldest.age.milliseconds", gauge,
                            timestamp -> timestamp.get() <= 0
                                    ? 0D
                                    : (double) Math.max(0L, System.currentTimeMillis() - timestamp.get()))
                    .tags("writer", writer, "state", state)
                    .register(Metrics.globalRegistry);
            return gauge;
        });
        holder.set(Math.max(0, oldestQueuedAtMillis));
    }

    public static void typing(String result) {
        count("cheeseim.typing.signal", "result", result);
    }

    /**
     * 记录超级大群轻量水位提示（SEQ_NUDGE）的派发与异常计数。
     */
    public static void superGroupNudge(String result) {
        count("cheeseim.supergroup.nudge", "result", result);
    }

    /**
     * 记录普通群写扩散实际生成的投递记录数与编码字节数，用于评估写放大成本与 500 人分界阈值。
     */
    public static void groupFanoutAmplification(long records, long encodedBytes) {
        if (records > 0L) {
            Counter.builder("cheeseim.group.fanout.records")
                    .register(Metrics.globalRegistry)
                    .increment(records);
        }
        if (encodedBytes > 0L) {
            Counter.builder("cheeseim.group.fanout.bytes")
                    .register(Metrics.globalRegistry)
                    .increment(encodedBytes);
        }
    }

    /**
     * 记录厂商离线推送调用结果与延迟。provider/result 仅允许低基数枚举值。
     */
    public static void offlinePush(String provider, String result, long startedAtNanos) {
        count("cheeseim.offline.push", "provider", provider, "result", result);
        time("cheeseim.offline.push.latency", System.nanoTime() - startedAtNanos,
                "provider", provider, "result", result);
    }

    /**
     * 记录进入厂商调用前的离线推送结果（suppressed/no_provider/rejected/timeout）。
     */
    public static void offlinePushOutcome(String provider, String result) {
        count("cheeseim.offline.push", "provider", provider, "result", result);
    }

    /**
     * 记录低频 DLT 运维操作。topic 只能传 {@code TopicNames} 中的固定值。
     */
    public static void dltOperation(
            String operation,
            String topic,
            boolean success,
            long startedAtNanos) {
        count("cheeseim.dlt.operation",
                "operation", operation,
                "topic", topic,
                "result", result(success));
        time("cheeseim.dlt.operation.latency",
                System.nanoTime() - startedAtNanos,
                "operation", operation,
                "topic", topic,
                "result", result(success));
    }

    /**
     * API 入口限流结果。result 仅允许 allowed/rejected/unavailable。
     */
    public static void apiRateLimit(String result) {
        count("cheeseim.api.rate_limit", "result", result);
    }

    /**
     * 记录网关活跃连接/在线用户水位。state 仅允许固定低基数值（如 total/online_users）。
     */
    public static void gatewayConnections(String state, long count) {
        setGauge("gateway:conn:" + state, "cheeseim.gateway.connections", Math.max(0L, count), "state", state);
    }

    /**
     * 记录网关关键高并发事件（如 heartbeat_fastpath/auth_timeout/cleanup_overflow/business_queue_full/
     * send_prepare_queue_full/send_prepare_queue_timeout）。
     */
    public static void gatewayEvent(String event) {
        count("cheeseim.gateway.event", "event", event);
    }

    /**
     * 网关直连推流结果与耗时。result 仅允许 delivered/no_conn/unwritable/fallback/rejected/failed。
     */
    public static void directPush(String result, long startedAtNanos) {
        count("cheeseim.gateway.direct_push", "result", result);
        time("cheeseim.gateway.direct_push.latency", System.nanoTime() - startedAtNanos, "result", result);
    }

    /**
     * postdesk 鉴权路径统计。mode 仅允许 local_hit/local_rejected。
     */
    public static void apiAuth(String mode) {
        count("cheeseim.api.auth", "mode", mode);
    }

    /**
     * 绑定 Netty PooledByteBufAllocator 堆外与堆内内存水位。
     */
    public static void registerNettyMemoryGauges(Supplier<Number> usedDirectBytes, Supplier<Number> usedHeapBytes) {
        registerSupplierGauge("netty:mem:direct", "cheeseim.netty.memory.used.bytes", usedDirectBytes, "area", "direct");
        registerSupplierGauge("netty:mem:heap", "cheeseim.netty.memory.used.bytes", usedHeapBytes, "area", "heap");
    }

    /**
     * 绑定网关分片业务执行器队列深度与容量水位。
     */
    public static void registerBusinessExecutorGauges(
            Supplier<Number> totalQueued,
            Supplier<Number> maxShardQueued,
            Supplier<Number> totalCapacity) {
        registerSupplierGauge("gateway:biz:total", "cheeseim.gateway.business_executor.queue", totalQueued, "stat", "total");
        registerSupplierGauge("gateway:biz:max_shard", "cheeseim.gateway.business_executor.queue", maxShardQueued, "stat", "max_shard");
        registerSupplierGauge("gateway:biz:capacity", "cheeseim.gateway.business_executor.queue", totalCapacity, "stat", "capacity");
    }

    /**
     * 绑定网关分片业务执行器及状态池、认证池的队列深度与容量水位。
     */
    public static void registerBusinessExecutorGauges(
            Supplier<Number> totalQueued,
            Supplier<Number> maxShardQueued,
            Supplier<Number> totalCapacity,
            Supplier<Number> statusQueued,
            Supplier<Number> statusCapacity,
            Supplier<Number> authQueued,
            Supplier<Number> authCapacity) {
        registerBusinessExecutorGauges(totalQueued, maxShardQueued, totalCapacity);
        registerSupplierGauge("gateway:biz:status_queued", "cheeseim.gateway.business_executor.queue", statusQueued, "stat", "status_queued");
        registerSupplierGauge("gateway:biz:status_capacity", "cheeseim.gateway.business_executor.queue", statusCapacity, "stat", "status_capacity");
        registerSupplierGauge("gateway:biz:auth_queued", "cheeseim.gateway.business_executor.queue", authQueued, "stat", "auth_queued");
        registerSupplierGauge("gateway:biz:auth_capacity", "cheeseim.gateway.business_executor.queue", authCapacity, "stat", "auth_capacity");
    }

    /**
     * 绑定网关 {@code send-prepare} 线程池队列当前积压与容量水位。
     */
    public static void registerSendPrepareQueueGauges(
            Supplier<Number> queuedSupplier,
            Supplier<Number> capacitySupplier) {
        registerSupplierGauge("gateway:send_prepare:queued",
                "cheeseim.gateway.send.prepare.queue", queuedSupplier, "stat", "queued");
        registerSupplierGauge("gateway:send_prepare:capacity",
                "cheeseim.gateway.send.prepare.queue", capacitySupplier, "stat", "capacity");
    }

    /**
     * 记录网关 {@code send-prepare} 线程池排队等待耗时（统一 SLO Histogram 桶）。
     */
    public static void sendPrepareQueueWait(long waitNanos) {
        Timer.builder("cheeseim.gateway.send.prepare.wait")
                .serviceLevelObjectives(STAGE_SLO_BUCKETS)
                .register(Metrics.globalRegistry)
                .record(Math.max(0L, waitNanos), TimeUnit.NANOSECONDS);
    }

    /**
     * 绑定 Netty EventLoop 待执行任务数与线程数水位。
     */
    public static void registerEventLoopGauges(
            String transportMode,
            Supplier<Number> workerThreads,
            Supplier<Number> pendingTasks) {
        registerSupplierGauge("gateway:eventloop:workers:" + transportMode,
                "cheeseim.gateway.eventloop.workers", workerThreads, "transport", transportMode);
        registerSupplierGauge("gateway:eventloop:pending:" + transportMode,
                "cheeseim.gateway.eventloop.pending_tasks", pendingTasks, "transport", transportMode);
    }

    /**
     * 绑定 postmaster 在线投递分片队列当前总深度与总容量水位。
     */
    public static void registerOnlineDeliveryQueueGauges(
            Supplier<Number> depthSupplier,
            Supplier<Number> capacitySupplier) {
        registerSupplierGauge("postmaster:online_delivery:depth",
                "cheeseim.postmaster.online.delivery.queue.depth", depthSupplier);
        registerSupplierGauge("postmaster:online_delivery:capacity",
                "cheeseim.postmaster.online.delivery.queue.capacity", capacitySupplier);
    }

    /**
     * 绑定 postoffice 断连批清理队列当前总深度与总容量水位。
     */
    public static void registerCleanupQueueGauges(
            Supplier<Number> depthSupplier,
            Supplier<Number> capacitySupplier) {
        registerSupplierGauge("postoffice:cleanup:depth",
                "cheeseim.postoffice.cleanup.queue.depth", depthSupplier);
        registerSupplierGauge("postoffice:cleanup:capacity",
                "cheeseim.postoffice.cleanup.queue.capacity", capacitySupplier);
    }

    /**
     * 记录 postoffice 断连批清理单批执行次数、条目数与耗时。{@code kind} 仅允许低基数枚举值（如 {@code route}/{@code lease}）。
     */
    public static void cleanupBatch(String kind, int size, long startedAtNanos) {
        String safeKind = kind == null || kind.isBlank() ? "unknown" : kind;
        count("cheeseim.postoffice.cleanup.batch", "kind", safeKind);
        count("cheeseim.postoffice.cleanup.items", Math.max(0, size), "kind", safeKind);
        time("cheeseim.postoffice.cleanup.batch.latency", System.nanoTime() - startedAtNanos, "kind", safeKind);
    }

    /**
     * 绑定网关状态确认（如 {@code delivery}/{@code read}）批处理器队列深度、容量与在途批次数水位。
     */
    public static void registerStatusBatcherGauges(
            String kind,
            Supplier<Number> queuedSupplier,
            Supplier<Number> capacitySupplier,
            Supplier<Number> inflightBatchesSupplier) {
        String safeKind = kind == null || kind.isBlank() ? "unknown" : kind;
        registerSupplierGauge("gateway:status_batcher:queued:" + safeKind,
                "cheeseim.gateway.status.batcher.queue", queuedSupplier, "kind", safeKind, "stat", "queued");
        registerSupplierGauge("gateway:status_batcher:capacity:" + safeKind,
                "cheeseim.gateway.status.batcher.queue", capacitySupplier, "kind", safeKind, "stat", "capacity");
        registerSupplierGauge("gateway:status_batcher:inflight:" + safeKind,
                "cheeseim.gateway.status.batcher.inflight", inflightBatchesSupplier, "kind", safeKind);
    }

    /**
     * 记录网关状态确认单批执行次数、条目数与耗时。{@code kind} 仅允许低基数枚举值（如 {@code delivery}/{@code read}）。
     */
    public static void statusBatch(String kind, int size, long startedAtNanos) {
        String safeKind = kind == null || kind.isBlank() ? "unknown" : kind;
        count("cheeseim.gateway.status.batch", "kind", safeKind);
        count("cheeseim.gateway.status.batch.items", Math.max(0, size), "kind", safeKind);
        time("cheeseim.gateway.status.batch.latency", System.nanoTime() - startedAtNanos, "kind", safeKind);
    }

    /**
     * 绑定网关单聊发送权限批处理器队列深度、容量与在途批次数水位。
     */
    public static void registerPermissionBatcherGauges(
            Supplier<Number> queuedSupplier,
            Supplier<Number> capacitySupplier,
            Supplier<Number> inflightBatchesSupplier) {
        registerSupplierGauge("gateway:permission_batcher:queued",
                "cheeseim.gateway.permission.batcher.queue", queuedSupplier, "stat", "queued");
        registerSupplierGauge("gateway:permission_batcher:capacity",
                "cheeseim.gateway.permission.batcher.queue", capacitySupplier, "stat", "capacity");
        registerSupplierGauge("gateway:permission_batcher:inflight",
                "cheeseim.gateway.permission.batcher.inflight", inflightBatchesSupplier);
    }

    /**
     * 记录网关单聊发送权限批处理单批执行次数、条目数与耗时。
     */
    public static void permissionBatch(int size, long startedAtNanos) {
        count("cheeseim.gateway.permission.batch");
        count("cheeseim.gateway.permission.batch.items", Math.max(0, size));
        time("cheeseim.gateway.permission.batch.latency", System.nanoTime() - startedAtNanos);
    }

    /**
     * 提交后缓存失效与补偿结果统计。region 为固定前缀，result 仅允许有限状态值。
     */
    public static void cacheInvalidation(String region, String result) {
        count("cheeseim.cache.invalidation",
                "region", region == null || region.isBlank() ? "unknown" : region,
                "result", result);
    }

    /**
     * 提交后缓存失效补偿队列深度与最老待补偿任务时长。
     */
    public static void cacheInvalidationBacklog(long depth, long oldestQueuedAtMillis) {
        setGauge("cache:invalidation:depth", "cheeseim.cache.invalidation.backlog.depth", Math.max(0L, depth));
        String key = "cache:invalidation:oldest";
        AtomicLong holder = GAUGES.computeIfAbsent(key, ignored -> {
            AtomicLong gauge = new AtomicLong();
            Gauge.builder("cheeseim.cache.invalidation.backlog.oldest.age.milliseconds", gauge,
                            timestamp -> timestamp.get() <= 0
                                    ? 0D
                                    : (double) Math.max(0L, System.currentTimeMillis() - timestamp.get()))
                    .register(Metrics.globalRegistry);
            return gauge;
        });
        holder.set(Math.max(0L, oldestQueuedAtMillis));
    }

    /**
     * 记录消息在集群流转各分段耗时（统一 SLO Histogram 桶，支持平均耗时与 P50/P95/P99 分位查询）。
     *
     * <p>{@code stage} 必须为低基数固定值：{@code gateway_ingress}、{@code ingress_queue_wait}、
     * {@code seq_allocate}、{@code postmaster_orchestrate}、{@code delivery_queue_wait}、
     * {@code route_and_direct_push}、{@code gateway_socket_write}、{@code history_persist}、
     * {@code group_fanout}、{@code offline_push}、{@code e2e_online_approx}。</p>
     */
    public static void messageStageLatency(String stage, long durationNanos) {
        Timer.builder("cheeseim.message.stage.latency")
                .tag("stage", stage)
                .serviceLevelObjectives(STAGE_SLO_BUCKETS)
                .register(Metrics.globalRegistry)
                .record(Math.max(0L, durationNanos), TimeUnit.NANOSECONDS);
    }

    /**
     * 记录跨节点时间戳差值（毫秒）；当 {@code deltaMs < 0}（时钟偏差）时钳制为 0 并递增偏差计数器。
     */
    public static void messageStageDeltaMs(String stage, long deltaMs) {
        long clamped = deltaMs;
        if (clamped < 0L) {
            clamped = 0L;
            count("cheeseim.clock.skew.clamp", "stage", stage);
        }
        Timer.builder("cheeseim.message.stage.latency")
                .tag("stage", stage)
                .serviceLevelObjectives(STAGE_SLO_BUCKETS)
                .register(Metrics.globalRegistry)
                .record(clamped, TimeUnit.MILLISECONDS);
    }

    /**
     * 记录上行消息发送受理结果（accepted/content_blocked/permission_denied/invalid_param/timeout/queue_failed/internal_error）。
     */
    public static void chatSend(String result) {
        count("cheeseim.chat.send", "result", result);
    }

    public static void chatSendFirstAccepted() {
        count("cheeseim.chat.send.first.accepted");
    }

    public static void messageStageSample(String stage, String result) {
        count("cheeseim.message.stage.samples", "stage", stage, "result", result);
    }

    /**
     * 记录网关认证结果与断连原因（低基数枚举标签）。
     */
    public static void gatewayAuth(String platform, String result) {
        count("cheeseim.gateway.auth",
                "platform", platform == null || platform.isBlank() ? "unknown" : platform,
                "result", result);
    }

    public static void gatewayDisconnect(String reason) {
        count("cheeseim.gateway.disconnect", "reason", reason == null || reason.isBlank() ? "unknown" : reason);
    }

    /**
     * 记录 postmaster 按目标网关节点维度的直推结果与耗时，用于快速定位劣化网关节点。
     */
    public static void postmasterPushByTarget(String targetNode, String result, long startedAtNanos) {
        String safeNode = targetNode == null || targetNode.isBlank() ? "unknown" : targetNode;
        count("cheeseim.postmaster.push.by_target", "target_node", safeNode, "result", result);
        Timer.builder("cheeseim.postmaster.push.by_target.latency")
                .tags("target_node", safeNode, "result", result)
                .serviceLevelObjectives(STAGE_SLO_BUCKETS)
                .register(Metrics.globalRegistry)
                .record(Math.max(0L, System.nanoTime() - startedAtNanos), TimeUnit.NANOSECONDS);
    }

    /**
     * 记录投递失败后的重投/兜底去向，用于区分定向重投、整批重放、离线兜底与多端局部缺口。
     */
    public static void deliveryRetry(String reason, String action) {
        count("cheeseim.delivery.retry",
                "reason", reason == null || reason.isBlank() ? "unknown" : reason,
                "action", action == null || action.isBlank() ? "unknown" : action);
    }

    /**
     * 记录同步补拉单次请求保护结果（completed/truncated_conversations/truncated_messages/truncated_bytes）。
     */
    public static void syncPull(String outcome) {
        count("cheeseim.sync.pull",
                "outcome", outcome == null || outcome.isBlank() ? "unknown" : outcome);
    }

    /**
     * 记录冷缓存未读重算校准结果（exact/budget_deferred/stale_skipped）。
     */
    public static void coldUnreadCalibration(String outcome) {
        count("cheeseim.sync.cold_unread",
                "outcome", outcome == null || outcome.isBlank() ? "unknown" : outcome);
    }

    private static String result(boolean success) {
        return success ? "success" : "failure";
    }

    private static void count(String name, String... tags) {
        Counter.builder(name).tags(tags).register(Metrics.globalRegistry).increment();
    }

    private static void count(String name, double amount, String... tags) {
        Counter.builder(name).tags(tags).register(Metrics.globalRegistry).increment(amount);
    }

    private static void time(String name, long nanos, String... tags) {
        Timer.builder(name).tags(tags).publishPercentileHistogram()
                .register(Metrics.globalRegistry).record(Math.max(0, nanos), TimeUnit.NANOSECONDS);
    }

    private static void setGauge(String key, String name, long value, String... tags) {
        AtomicLong holder = GAUGES.computeIfAbsent(key, ignored -> {
            AtomicLong gauge = new AtomicLong();
            Gauge.builder(name, gauge, AtomicLong::get)
                    .tags(tags)
                    .register(Metrics.globalRegistry);
            return gauge;
        });
        holder.set(value);
    }

    private static void registerSupplierGauge(
            String key,
            String name,
            Supplier<Number> supplier,
            String... tags) {
        AtomicReference<Supplier<Number>> holder = SUPPLIER_GAUGES.computeIfAbsent(key, ignored -> {
            AtomicReference<Supplier<Number>> ref = new AtomicReference<>(supplier);
            Gauge.builder(name, ref, current -> {
                        Supplier<Number> active = current.get();
                        Number number = active == null ? null : active.get();
                        return number == null ? 0D : number.doubleValue();
                    })
                    .strongReference(true)
                    .tags(tags)
                    .register(Metrics.globalRegistry);
            return ref;
        });
        holder.set(supplier);
    }
}
