package com.cheeseocean.im.common.core.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.Timer;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * CheeseIM 主链路指标统一入口。
 *
 * <p>使用 Micrometer global registry；没有 MeterRegistry 时所有调用安全退化为空操作。
 * 标签值必须来自有限枚举或固定 topic/provider，禁止传 userId、conversationId 等高基数字段。</p>
 */
public final class ImMetrics {

    private static final Map<String, AtomicLong> GAUGES = new ConcurrentHashMap<>();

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
     * <p>writer/state 必须是代码内固定值。传入最老入队 epoch millis，
     * gauge 在 scrape 时动态计算 age，依赖调用卡死后时长仍会继续增长。</p>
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
     * 记录网关关键高并发事件（如 heartbeat_fastpath/auth_timeout/cleanup_overflow/business_queue_full）。
     */
    public static void gatewayEvent(String event) {
        count("cheeseim.gateway.event", "event", event);
    }

    /**
     * 节点投递 poller 单次批量拉取统计。
     */
    public static void nodeDeliveryBatch(int size) {
        count("cheeseim.node.delivery.batch", "bucket", size <= 1 ? "single" : "multi");
        count("cheeseim.node.delivery.messages", Math.max(0, size));
    }

    /**
     * 网关直连推流结果与耗时。result 仅允许 delivered/no_conn/unwritable/fallback/rejected/failed。
     */
    public static void directPush(String result, long startedAtNanos) {
        count("cheeseim.gateway.direct_push", "result", result);
        time("cheeseim.gateway.direct_push.latency", System.nanoTime() - startedAtNanos, "result", result);
    }

    /**
     * api-server 鉴权路径统计。mode 仅允许 local_hit/local_rejected/dubbo_fallback。
     */
    public static void apiAuth(String mode) {
        count("cheeseim.api.auth", "mode", mode);
    }

    /**
     * 绑定 Netty PooledByteBufAllocator 堆外与堆内内存水位。
     */
    public static void registerNettyMemoryGauges(Supplier<Number> usedDirectBytes, Supplier<Number> usedHeapBytes) {
        Gauge.builder("cheeseim.netty.memory.used.bytes", usedDirectBytes, s -> s.get().doubleValue())
                .tags("area", "direct")
                .register(Metrics.globalRegistry);
        Gauge.builder("cheeseim.netty.memory.used.bytes", usedHeapBytes, s -> s.get().doubleValue())
                .tags("area", "heap")
                .register(Metrics.globalRegistry);
    }

    /**
     * 绑定网关分片业务执行器队列深度与容量水位。
     */
    public static void registerBusinessExecutorGauges(
            Supplier<Number> totalQueued,
            Supplier<Number> maxShardQueued,
            Supplier<Number> totalCapacity) {
        Gauge.builder("cheeseim.gateway.business_executor.queue", totalQueued, s -> s.get().doubleValue())
                .tags("stat", "total")
                .register(Metrics.globalRegistry);
        Gauge.builder("cheeseim.gateway.business_executor.queue", maxShardQueued, s -> s.get().doubleValue())
                .tags("stat", "max_shard")
                .register(Metrics.globalRegistry);
        Gauge.builder("cheeseim.gateway.business_executor.queue", totalCapacity, s -> s.get().doubleValue())
                .tags("stat", "capacity")
                .register(Metrics.globalRegistry);
    }

    /**
     * 绑定 Netty EventLoop 待执行任务数与线程数水位。
     */
    public static void registerEventLoopGauges(
            String transportMode,
            Supplier<Number> workerThreads,
            Supplier<Number> pendingTasks) {
        Gauge.builder("cheeseim.gateway.eventloop.workers", workerThreads, s -> s.get().doubleValue())
                .tags("transport", transportMode)
                .register(Metrics.globalRegistry);
        Gauge.builder("cheeseim.gateway.eventloop.pending_tasks", pendingTasks, s -> s.get().doubleValue())
                .tags("transport", transportMode)
                .register(Metrics.globalRegistry);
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
}
