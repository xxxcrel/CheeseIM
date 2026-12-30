package com.cheeseocean.im.postoffice.connection;

import com.cheeseocean.im.common.core.concurrent.DaemonThreadFactory;
import com.cheeseocean.im.common.core.concurrent.HashMix;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import com.cheeseocean.im.common.core.store.login.LoginLeaseRenewal;
import com.cheeseocean.im.common.core.store.login.LoginLeaseStore;
import com.cheeseocean.im.common.core.store.route.OnlineRouteService;
import com.cheeseocean.im.common.core.store.route.RouteUnregister;
import org.slf4j.Logger;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/**
 * 断连远端状态（在线路由与全局登录租约）分片有界微批清理器。
 *
 * <p>每个分片独占一条守护工作线程与有界队列，将突发性断连风暴聚拢为不超过 500 条的批量 Redis
 * 注销与租约释放调用，从而将断连清理对 Lettuce 连接池的并发占用硬性封顶在分片线程数以内；
 * 队列仅承载轻量值对象，绝不持有 {@link UserConnection} 或 Netty {@code Channel} 引用。</p>
 *
 * @author xxxcrel
 */
public final class RemoteConnectionCleanupBatcher {

    private static final Logger log = CommonLoggers.POSTOFFICE;
    private static final int MAX_REDIS_CHUNK_SIZE = 500;
    private static final long DEFAULT_SHUTDOWN_TIMEOUT_MS = 5_000L;

    private final int shardCount;
    private final int perShardCapacity;
    private final int batchSize;
    private final long lingerMs;
    private final OnlineRouteService onlineRouteService;
    private final LoginLeaseStore loginLeaseStore;
    private final boolean loginLeaseEnforced;
    private final Function<String, DetachedCleanupPayload> deferredDetacher;
    private final List<ShardWorker> workers;
    private final AtomicBoolean running = new AtomicBoolean(true);
    private final AtomicBoolean shutdownAborted = new AtomicBoolean(false);

    /**
     * 延迟本地摘除后提取出的远端清理载荷，不包含任何连接或通道对象引用。
     */
    public record DetachedCleanupPayload(
            RouteUnregister route,
            LoginLeaseRenewal lease) {

        public boolean isEmpty() {
            return route == null && lease == null;
        }
    }

    /**
     * 轻量断连清理项，区分已本地摘除项与锁竞争延迟摘除项，不保留连接或通道句柄。
     */
    public record RemoteCleanupItem(
            String connectionId,
            String shardKey,
            RouteUnregister route,
            LoginLeaseRenewal lease,
            boolean deferredDetach) {

        /** 构造已完成本地摘除的远端清理项。 */
        public static RemoteCleanupItem detached(
                String connectionId,
                RouteUnregister route,
                LoginLeaseRenewal lease) {
            String shardKey = resolveShardKey(connectionId, route, lease);
            return new RemoteCleanupItem(connectionId, shardKey, route, lease, false);
        }

        /** 构造锁竞争时延迟到工作线程执行本地摘除并合批清理的清理项。 */
        public static RemoteCleanupItem deferredDetach(String connectionId) {
            return new RemoteCleanupItem(connectionId, connectionId, null, null, true);
        }

        private static String resolveShardKey(
                String connectionId,
                RouteUnregister route,
                LoginLeaseRenewal lease) {
            if (route != null && route.userId() != null && !route.userId().isBlank()) {
                return route.userId();
            }
            if (lease != null && lease.userId() != null && !lease.userId().isBlank()) {
                return lease.userId();
            }
            return connectionId;
        }
    }

    private record MergedCleanup(
            RouteUnregister route,
            LoginLeaseRenewal lease) {
    }

    public RemoteConnectionCleanupBatcher(
            int shardCount,
            int totalQueueCapacity,
            int batchSize,
            long lingerMs,
            OnlineRouteService onlineRouteService,
            LoginLeaseStore loginLeaseStore,
            boolean loginLeaseEnforced,
            Function<String, DetachedCleanupPayload> deferredDetacher) {
        this.shardCount = Math.max(1, shardCount);
        int normalizedCapacity = Math.max(1, totalQueueCapacity);
        this.perShardCapacity = Math.max(1, (normalizedCapacity + this.shardCount - 1) / this.shardCount);
        this.batchSize = Math.max(1, batchSize);
        this.lingerMs = Math.max(0L, lingerMs);
        this.onlineRouteService = onlineRouteService;
        this.loginLeaseStore = loginLeaseStore;
        this.loginLeaseEnforced = loginLeaseEnforced;
        this.deferredDetacher = deferredDetacher;
        this.workers = new ArrayList<>(this.shardCount);

        DaemonThreadFactory threadFactory = new DaemonThreadFactory("postoffice-connection-cleanup-");
        for (int i = 0; i < this.shardCount; i++) {
            ArrayBlockingQueue<RemoteCleanupItem> queue = new ArrayBlockingQueue<>(this.perShardCapacity);
            ShardWorker worker = new ShardWorker(queue);
            Thread thread = threadFactory.newThread(() -> runShard(worker));
            worker.attachThread(thread);
            this.workers.add(worker);
            thread.start();
        }
        ImMetrics.registerCleanupQueueGauges(this::totalQueued, this::totalCapacity);
    }

    /**
     * 入队已完成本地摘除的远端清理项；队列已满或批处理器已停机时返回 {@code false}。
     */
    public boolean enqueueDetached(String connectionId, RouteUnregister route, LoginLeaseRenewal lease) {
        if (connectionId == null || connectionId.isBlank() || (route == null && lease == null)) {
            return false;
        }
        return enqueue(RemoteCleanupItem.detached(connectionId, route, lease));
    }

    /**
     * 入队锁竞争场景下的延迟摘除清理项；队列已满或批处理器已停机时返回 {@code false}。
     */
    public boolean enqueueDeferredDetach(String connectionId) {
        if (connectionId == null || connectionId.isBlank()) {
            return false;
        }
        return enqueue(RemoteCleanupItem.deferredDetach(connectionId));
    }

    /**
     * 按分片键将轻量清理项非阻塞入队；队列满载或停机状态返回 {@code false}。
     */
    public boolean enqueue(RemoteCleanupItem item) {
        if (!running.get() || item == null || item.connectionId() == null || item.connectionId().isBlank()) {
            return false;
        }
        String key = item.shardKey() != null && !item.shardKey().isBlank()
                ? item.shardKey()
                : item.connectionId();
        int shardIndex = HashMix.shardIndex(key, shardCount);
        return workers.get(shardIndex).queue.offer(item);
    }

    /** 返回所有分片当前积压的待清理条目总数。 */
    public int totalQueued() {
        int total = 0;
        for (ShardWorker worker : workers) {
            total += worker.queue.size();
        }
        return total;
    }

    /** 返回所有分片队列总容量（向上取整分片配额后不小于配置容量）。 */
    public int totalCapacity() {
        return perShardCapacity * shardCount;
    }

    /** 返回当前生效的分片工作线程数。 */
    public int shardCount() {
        return shardCount;
    }

    /**
     * 有界优雅停机：停止接收新任务，唤醒空闲分片线程并在超时窗口内排空剩余队列；
     * 若超时仍有残余则强制终止并记录未排空条数，远端残余状态由 Redis TTL 自然收敛。
     */
    public void shutdown(Duration timeout) {
        long timeoutMs = timeout == null ? DEFAULT_SHUTDOWN_TIMEOUT_MS : Math.max(0L, timeout.toMillis());
        running.set(false);
        for (ShardWorker worker : workers) {
            worker.wakeIfAwaitingQueue();
        }
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        boolean interrupted = false;
        for (ShardWorker worker : workers) {
            long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
            if (remainingMs <= 0L) {
                break;
            }
            try {
                worker.thread.join(remainingMs);
            } catch (InterruptedException exception) {
                interrupted = true;
                break;
            }
        }
        int aliveWorkers = 0;
        for (ShardWorker worker : workers) {
            if (worker.thread.isAlive()) {
                aliveWorkers++;
            }
        }
        int undrained = totalQueued();
        if (aliveWorkers > 0 || undrained > 0 || interrupted) {
            shutdownAborted.set(true);
            for (ShardWorker worker : workers) {
                if (worker.thread.isAlive()) {
                    worker.thread.interrupt();
                }
            }
            log.warn("event=connection_cleanup_shutdown_incomplete timeoutMs={} undrainedCount={} aliveWorkers={}",
                    timeoutMs, undrained, aliveWorkers);
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private void runShard(ShardWorker worker) {
        ArrayBlockingQueue<RemoteCleanupItem> queue = worker.queue;
        List<RemoteCleanupItem> batch = new ArrayList<>(Math.min(batchSize, MAX_REDIS_CHUNK_SIZE));
        while (!shutdownAborted.get() && (running.get() || !queue.isEmpty())) {
            batch.clear();
            try {
                RemoteCleanupItem first = takeOrPollFirst(worker);
                if (first == null) {
                    if (!running.get()) {
                        break;
                    }
                    continue;
                }
                batch.add(first);
                if (batch.size() < batchSize) {
                    queue.drainTo(batch, batchSize - batch.size());
                }
                if (batch.size() < batchSize && lingerMs > 0L && running.get()) {
                    collectWithinLingerWindow(worker, batch);
                }
            } catch (InterruptedException interrupted) {
                if (shutdownAborted.get()) {
                    break;
                }
                if (!running.get() && batch.size() < batchSize) {
                    queue.drainTo(batch, batchSize - batch.size());
                }
                if (batch.isEmpty()) {
                    continue;
                }
            }
            if (!shutdownAborted.get()) {
                // 清除从队列等待返回瞬间可能残留的停机唤醒中断位，避免误打断排空期 Redis 批刷。
                Thread.interrupted();
                if (!batch.isEmpty()) {
                    flushBatch(batch);
                }
            }
        }
    }

    private RemoteCleanupItem takeOrPollFirst(ShardWorker worker) throws InterruptedException {
        if (!running.get()) {
            return worker.queue.poll();
        }
        worker.awaitingQueue.set(true);
        try {
            if (!running.get()) {
                return worker.queue.poll();
            }
            return worker.queue.take();
        } finally {
            worker.awaitingQueue.set(false);
        }
    }

    private void collectWithinLingerWindow(
            ShardWorker worker,
            List<RemoteCleanupItem> batch) throws InterruptedException {
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(lingerMs);
        while (batch.size() < batchSize && running.get()) {
            long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos <= 0L) {
                break;
            }
            RemoteCleanupItem next;
            worker.awaitingQueue.set(true);
            try {
                if (!running.get()) {
                    break;
                }
                next = worker.queue.poll(remainingNanos, TimeUnit.NANOSECONDS);
            } finally {
                worker.awaitingQueue.set(false);
            }
            if (next == null) {
                break;
            }
            batch.add(next);
            if (batch.size() < batchSize) {
                worker.queue.drainTo(batch, batchSize - batch.size());
            }
        }
    }

    private void flushBatch(List<RemoteCleanupItem> rawBatch) {
        Map<String, MergedCleanup> dedup = new LinkedHashMap<>(rawBatch.size());
        for (RemoteCleanupItem item : rawBatch) {
            if (item == null || item.connectionId() == null) {
                continue;
            }
            RouteUnregister route;
            LoginLeaseRenewal lease;
            if (item.deferredDetach()) {
                if (deferredDetacher == null) {
                    continue;
                }
                DetachedCleanupPayload detached;
                try {
                    detached = deferredDetacher.apply(item.connectionId());
                } catch (Exception exception) {
                    log.warn("event=deferred_connection_detach_failed connectionId={}",
                            item.connectionId(), SafeLogSanitizer.sanitizeThrowable(exception));
                    continue;
                }
                if (detached == null || detached.isEmpty()) {
                    continue;
                }
                route = detached.route();
                lease = detached.lease();
            } else {
                route = item.route();
                lease = item.lease();
            }
            if (route == null && lease == null) {
                continue;
            }
            RouteUnregister resolvedRoute = route;
            LoginLeaseRenewal resolvedLease = lease;
            dedup.compute(item.connectionId(), (ignored, existing) -> {
                if (existing == null) {
                    return new MergedCleanup(resolvedRoute, resolvedLease);
                }
                return new MergedCleanup(
                        resolvedRoute != null ? resolvedRoute : existing.route(),
                        resolvedLease != null ? resolvedLease : existing.lease());
            });
        }
        if (dedup.isEmpty()) {
            return;
        }
        List<RouteUnregister> routes = new ArrayList<>(dedup.size());
        List<LoginLeaseRenewal> leases = new ArrayList<>(dedup.size());
        for (MergedCleanup entry : dedup.values()) {
            if (entry.route() != null) {
                routes.add(entry.route());
            }
            if (entry.lease() != null) {
                leases.add(entry.lease());
            }
        }
        flushRoutes(routes);
        flushLeases(leases);
    }

    private void flushRoutes(List<RouteUnregister> routes) {
        if (routes.isEmpty() || onlineRouteService == null) {
            return;
        }
        for (int start = 0; start < routes.size(); start += MAX_REDIS_CHUNK_SIZE) {
            int end = Math.min(start + MAX_REDIS_CHUNK_SIZE, routes.size());
            List<RouteUnregister> chunk = (start == 0 && end == routes.size())
                    ? routes
                    : new ArrayList<>(routes.subList(start, end));
            long startedAtNanos = ImMetrics.startTimer();
            try {
                onlineRouteService.unregisterBatch(chunk);
            } catch (Exception exception) {
                log.warn("event=online_route_batch_unregister_failed batchSize={}",
                        chunk.size(), SafeLogSanitizer.sanitizeThrowable(exception));
            } finally {
                ImMetrics.cleanupBatch("route", chunk.size(), startedAtNanos);
            }
        }
    }

    private void flushLeases(List<LoginLeaseRenewal> leases) {
        if (!loginLeaseEnforced || loginLeaseStore == null || leases.isEmpty()) {
            return;
        }
        if (leases.size() == 1) {
            LoginLeaseRenewal single = leases.get(0);
            long startedAtNanos = ImMetrics.startTimer();
            try {
                loginLeaseStore.release(single);
            } catch (Exception exception) {
                log.warn("event=login_lease_release_failed connectionId={}",
                        single.connectionId(), SafeLogSanitizer.sanitizeThrowable(exception));
            } finally {
                ImMetrics.cleanupBatch("lease", 1, startedAtNanos);
            }
            return;
        }
        for (int start = 0; start < leases.size(); start += MAX_REDIS_CHUNK_SIZE) {
            int end = Math.min(start + MAX_REDIS_CHUNK_SIZE, leases.size());
            List<LoginLeaseRenewal> chunk = (start == 0 && end == leases.size())
                    ? leases
                    : new ArrayList<>(leases.subList(start, end));
            long startedAtNanos = ImMetrics.startTimer();
            try {
                loginLeaseStore.releaseBatch(chunk);
            } catch (Exception exception) {
                log.warn("event=login_lease_batch_release_failed batchSize={}",
                        chunk.size(), SafeLogSanitizer.sanitizeThrowable(exception));
            } finally {
                ImMetrics.cleanupBatch("lease", chunk.size(), startedAtNanos);
            }
        }
    }

    private static final class ShardWorker {

        private final ArrayBlockingQueue<RemoteCleanupItem> queue;
        private final AtomicBoolean awaitingQueue = new AtomicBoolean(false);
        private volatile Thread thread;

        private ShardWorker(ArrayBlockingQueue<RemoteCleanupItem> queue) {
            this.queue = queue;
        }

        private void attachThread(Thread thread) {
            this.thread = thread;
        }

        private void wakeIfAwaitingQueue() {
            Thread target = this.thread;
            if (target != null && awaitingQueue.get()) {
                target.interrupt();
            }
        }
    }
}
