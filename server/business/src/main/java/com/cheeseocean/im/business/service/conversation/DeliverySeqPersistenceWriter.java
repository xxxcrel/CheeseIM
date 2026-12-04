package com.cheeseocean.im.business.service.conversation;

import com.cheeseocean.im.common.core.business.repository.DeviceConversationDeliveryRepository;
import com.cheeseocean.im.common.core.business.repository.DeviceConversationDeliveryRepository.DeliveredSeqUpdate;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * deliveredSeq 按 userId 分桶的多 worker 有界批量 write-behind。
 *
 * <p>为什么改用多分桶 + Mongo BulkWrite：百万在线下送达回执高频涌入，
 * 单线程逐条 upsert 的 Mongo RTT 上界无法承压；按 userId 分桶保持单用户有序聚合，
 * 并通过 {@code updateDeliveredSeqBatch} 将每批最多 500 条收敛为 1 次无序 BulkWrite。</p>
 */
@Component
public class DeliverySeqPersistenceWriter {

    private static final Logger log = CommonLoggers.SOCIAL;
    private static final int DEFAULT_WORKER_COUNT = 4;
    private static final int DEFAULT_QUEUE_CAPACITY_PER_WORKER = 20_000;
    private static final int DRAIN_BATCH_SIZE = 500;
    private static final int MAX_RETRY_ATTEMPTS = 3;
    private static final long SHUTDOWN_JOIN_TIMEOUT_MS = 30_000L;

    record Entry(String userId, String deviceId, String conversationId, long seq, int attempts,
                 long queuedAtMillis) {
        Entry(String userId, String deviceId, String conversationId, long seq, int attempts) {
            this(userId, deviceId, conversationId, seq, attempts, System.currentTimeMillis());
        }
    }

    private final DeviceConversationDeliveryRepository repository;
    private final List<LinkedBlockingQueue<Entry>> queues;
    private final List<LinkedBlockingQueue<Entry>> fallbackQueues;
    private final List<Thread> workers;
    private final AtomicLong inFlight = new AtomicLong();
    private final AtomicLong inFlightOldestQueuedAtMillis = new AtomicLong();
    private final AtomicLong nextBacklogObservationMillis = new AtomicLong();
    private volatile boolean running = true;

    @Autowired
    public DeliverySeqPersistenceWriter(
            DeviceConversationDeliveryRepository repository,
            @Value("${cheeseim.delivery-state.writer-workers:4}") int workerCount,
            @Value("${cheeseim.delivery-state.writer-queue-capacity:20000}") int queueCapacityPerWorker) {
        this(repository, Math.max(1, workerCount), Math.max(1, queueCapacityPerWorker), true);
    }

    public DeliverySeqPersistenceWriter(DeviceConversationDeliveryRepository repository) {
        this(repository, DEFAULT_WORKER_COUNT, DEFAULT_QUEUE_CAPACITY_PER_WORKER, true);
    }

    DeliverySeqPersistenceWriter(DeviceConversationDeliveryRepository repository, boolean startWorkers) {
        this(repository, 1, DEFAULT_QUEUE_CAPACITY_PER_WORKER, startWorkers);
    }

    DeliverySeqPersistenceWriter(DeviceConversationDeliveryRepository repository, int queueCapacity, boolean startWorkers) {
        this(repository, 1, queueCapacity, startWorkers);
    }

    DeliverySeqPersistenceWriter(DeviceConversationDeliveryRepository repository,
                                 int workerCount,
                                 int queueCapacityPerWorker,
                                 boolean startWorkers) {
        if (workerCount <= 0) {
            throw new IllegalArgumentException("workerCount must be positive");
        }
        if (queueCapacityPerWorker <= 0) {
            throw new IllegalArgumentException("queueCapacity must be positive");
        }
        this.repository = repository;
        this.queues = new ArrayList<>(workerCount);
        this.fallbackQueues = new ArrayList<>(workerCount);
        this.workers = new ArrayList<>(workerCount);
        for (int index = 0; index < workerCount; index++) {
            LinkedBlockingQueue<Entry> queue = new LinkedBlockingQueue<>(queueCapacityPerWorker);
            LinkedBlockingQueue<Entry> fallbackQueue = new LinkedBlockingQueue<>(queueCapacityPerWorker);
            queues.add(queue);
            fallbackQueues.add(fallbackQueue);
            Thread worker = new Thread(() -> drainLoop(queue, fallbackQueue), "delivery-seq-drain-" + index);
            worker.setDaemon(true);
            workers.add(worker);
            if (startWorkers) {
                worker.start();
            }
        }
    }

    public boolean enqueue(String userId, String deviceId, String conversationId, long seq) {
        int bucket = bucketIndex(userId);
        Entry entry = new Entry(userId, deviceId, conversationId, seq, 0);
        if (queues.get(bucket).offer(entry)) {
            observeBacklog(false);
            return true;
        }
        if (fallbackQueues.get(bucket).offer(entry)) {
            ImMetrics.writer("delivery_seq", "fallback");
            observeBacklog(false);
            return true;
        }
        persistSynchronously(entry);
        ImMetrics.writer("delivery_seq", "sync_backpressure");
        return true;
    }

    int bucketIndex(String userId) {
        return Math.floorMod(userId == null ? 0 : userId.hashCode(), queues.size());
    }

    private void drainLoop(LinkedBlockingQueue<Entry> queue, LinkedBlockingQueue<Entry> fallbackQueue) {
        while (running) {
            try {
                Entry first = fallbackQueue.poll();
                if (first == null) {
                    first = queue.poll(1, TimeUnit.SECONDS);
                }
                if (first == null) {
                    continue;
                }
                List<Entry> entries = new ArrayList<>(DRAIN_BATCH_SIZE);
                entries.add(first);
                fallbackQueue.drainTo(entries, DRAIN_BATCH_SIZE - 1);
                if (entries.size() < DRAIN_BATCH_SIZE) {
                    queue.drainTo(entries, DRAIN_BATCH_SIZE - entries.size());
                }
                beginInFlight(entries);
                try {
                    persist(entries, fallbackQueue, true);
                } finally {
                    endInFlight(entries.size());
                    observeBacklog(true);
                }
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                break;
            } catch (RuntimeException exception) {
                log.error("deliveredSeq write-behind drain 异常", exception);
            }
        }
    }

    void persist(List<Entry> entries) {
        persist(entries, null, true);
    }

    private void persist(List<Entry> entries, LinkedBlockingQueue<Entry> shardFallbackQueue, boolean allowRetry) {
        Map<String, Entry> maxByDeviceConversation = new LinkedHashMap<>();
        for (Entry entry : entries) {
            String key = entry.userId() + '\0' + entry.deviceId() + '\0' + entry.conversationId();
            maxByDeviceConversation.merge(key, entry, (left, right) -> left.seq() >= right.seq() ? left : right);
        }
        if (maxByDeviceConversation.isEmpty()) {
            return;
        }
        List<Entry> aggregated = new ArrayList<>(maxByDeviceConversation.values());
        List<DeliveredSeqUpdate> batch = new ArrayList<>(aggregated.size());
        for (Entry entry : aggregated) {
            batch.add(new DeliveredSeqUpdate(
                    entry.userId(), entry.deviceId(), entry.conversationId(), entry.seq()));
        }
        try {
            repository.updateDeliveredSeqBatch(batch);
        } catch (RuntimeException exception) {
            for (Entry entry : aggregated) {
                LinkedBlockingQueue<Entry> targetFallback = shardFallbackQueue != null
                        ? shardFallbackQueue
                        : fallbackQueues.get(bucketIndex(entry.userId()));
                if (allowRetry && entry.attempts() < MAX_RETRY_ATTEMPTS && targetFallback.offer(new Entry(
                        entry.userId(), entry.deviceId(), entry.conversationId(), entry.seq(),
                        entry.attempts() + 1, entry.queuedAtMillis()))) {
                    ImMetrics.writer("delivery_seq", "retry");
                    log.warn("deliveredSeq 持久化失败，已进入重试队列：userId={} deviceId={} convId={} attempt={}",
                            entry.userId(), entry.deviceId(), entry.conversationId(), entry.attempts() + 1, exception);
                } else if (allowRetry) {
                    putReliably(targetFallback, new Entry(entry.userId(), entry.deviceId(), entry.conversationId(),
                            entry.seq(), 0, entry.queuedAtMillis()));
                    ImMetrics.writer("delivery_seq", "retry_exhausted_backpressure");
                } else {
                    ImMetrics.writer("delivery_seq", "shutdown_drop");
                    log.error("deliveredSeq 停机 drain 最终失败：userId={} deviceId={} convId={} seq={}",
                            entry.userId(), entry.deviceId(), entry.conversationId(), entry.seq(), exception);
                }
            }
        }
    }

    int pendingRetryCount() {
        int total = 0;
        for (LinkedBlockingQueue<Entry> fallbackQueue : fallbackQueues) {
            total += fallbackQueue.size();
        }
        return total;
    }

    private void putReliably(LinkedBlockingQueue<Entry> targetFallback, Entry entry) {
        try {
            targetFallback.put(entry);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("deliveredSeq retry interrupted", exception);
        }
    }

    private void persistSynchronously(Entry entry) {
        try {
            repository.updateDeliveredSeq(entry.userId(), entry.deviceId(), entry.conversationId(), entry.seq());
        } catch (RuntimeException exception) {
            ImMetrics.writer("delivery_seq", "sync_failed");
            throw new IllegalStateException("deliveredSeq 有界缓冲已满且同步持久化失败", exception);
        }
    }

    @PreDestroy
    public void shutdown() {
        running = false;
        for (Thread worker : workers) {
            worker.interrupt();
        }
        awaitWorkers();
        List<Entry> remaining = new ArrayList<>();
        for (LinkedBlockingQueue<Entry> queue : queues) {
            queue.drainTo(remaining);
        }
        for (LinkedBlockingQueue<Entry> fallbackQueue : fallbackQueues) {
            fallbackQueue.drainTo(remaining);
        }
        if (!remaining.isEmpty()) {
            beginInFlight(remaining);
            try {
                persist(remaining, null, false);
            } finally {
                endInFlight(remaining.size());
            }
        }
        observeBacklog(true);
    }

    private void awaitWorkers() {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(SHUTDOWN_JOIN_TIMEOUT_MS);
        for (Thread worker : workers) {
            long remainingMillis = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (remainingMillis <= 0L) {
                break;
            }
            try {
                worker.join(remainingMillis);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                ImMetrics.writer("delivery_seq", "shutdown_interrupted");
                return;
            }
        }
        if (workers.stream().anyMatch(Thread::isAlive)) {
            ImMetrics.writer("delivery_seq", "shutdown_timeout");
            log.error("deliveredSeq 停机等待 drain 超时，仍有持久化线程未退出");
        }
    }

    private void beginInFlight(List<Entry> entries) {
        long oldestQueuedAt = entries.stream()
                .mapToLong(Entry::queuedAtMillis)
                .min()
                .orElse(0L);
        inFlight.addAndGet(entries.size());
        inFlightOldestQueuedAtMillis.updateAndGet(existing ->
                existing <= 0 ? oldestQueuedAt : Math.min(existing, oldestQueuedAt));
        ImMetrics.writerBacklog("delivery_seq", "inflight", inFlight.get(), inFlightOldestQueuedAtMillis.get());
    }

    private void endInFlight(int count) {
        long remaining = inFlight.addAndGet(-count);
        if (remaining <= 0) {
            inFlight.set(0);
            inFlightOldestQueuedAtMillis.set(0);
        }
        ImMetrics.writerBacklog("delivery_seq", "inflight", inFlight.get(), inFlightOldestQueuedAtMillis.get());
    }

    private void observeBacklog(boolean force) {
        long now = System.currentTimeMillis();
        if (!force) {
            long next = nextBacklogObservationMillis.get();
            if (now < next || !nextBacklogObservationMillis.compareAndSet(next, now + 1_000L)) {
                return;
            }
        } else {
            nextBacklogObservationMillis.set(now + 1_000L);
        }
        long depth = 0L;
        long oldestQueuedAt = Long.MAX_VALUE;
        for (LinkedBlockingQueue<Entry> queue : queues) {
            depth += queue.size();
            Entry head = queue.peek();
            if (head != null) {
                oldestQueuedAt = Math.min(oldestQueuedAt, head.queuedAtMillis());
            }
        }
        for (LinkedBlockingQueue<Entry> fallbackQueue : fallbackQueues) {
            depth += fallbackQueue.size();
            Entry head = fallbackQueue.peek();
            if (head != null) {
                oldestQueuedAt = Math.min(oldestQueuedAt, head.queuedAtMillis());
            }
        }
        ImMetrics.writerBacklog("delivery_seq", "queued", depth,
                oldestQueuedAt == Long.MAX_VALUE ? 0L : oldestQueuedAt);
    }
}
