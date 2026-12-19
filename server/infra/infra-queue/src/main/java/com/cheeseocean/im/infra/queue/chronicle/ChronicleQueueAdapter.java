package com.cheeseocean.im.infra.queue.chronicle;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.event.HistoryEvent;
import com.cheeseocean.im.common.api.event.OfflinePushEvent;
import com.cheeseocean.im.common.api.protocol.ProtoHistoryEventMapper;
import com.cheeseocean.im.common.api.protocol.ProtoMessageMapper;
import com.cheeseocean.im.common.api.protocol.ProtoOfflinePushEventMapper;
import com.cheeseocean.im.common.api.protocol.proto.ProtoHistoryEvent;
import com.cheeseocean.im.common.api.protocol.proto.ProtoMessage;
import com.cheeseocean.im.common.api.protocol.proto.ProtoOfflinePushEvent;
import com.cheeseocean.im.common.core.concurrent.HashMix;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import com.cheeseocean.im.common.core.queue.KeyedMessage;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import com.cheeseocean.im.common.core.queue.QueueMessageHandler;
import com.cheeseocean.im.common.core.queue.Subscription;
import com.cheeseocean.im.infra.queue.config.QueueProperties;
import com.cheeseocean.im.infra.queue.processor.InFlightTracker;
import com.fasterxml.jackson.databind.ObjectMapper;
import net.openhft.chronicle.queue.ChronicleQueue;
import net.openhft.chronicle.queue.ExcerptAppender;
import net.openhft.chronicle.queue.ExcerptTailer;
import net.openhft.chronicle.wire.DocumentContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

/**
 * 基于 Chronicle Queue 的单机本地队列适配器。
 *
 * <p>支持按 topic 拆分为多个本地分片（{@code cheeseim.queue.chronicle.partitions}）：
 * 同一 {@code key} 经稳定哈希固定路由到同一分片并由固定工作线程串行消费，保证同会话严格 FIFO；
 * 不同分片按 {@code concurrency} 并行消费，并通过写入侧事件唤醒消除空队列固定长睡眠与凑批忙等。</p>
 *
 * @author xxxcrel
 */
public class ChronicleQueueAdapter implements QueueAdapter {

    private static final Logger logger = LoggerFactory.getLogger(ChronicleQueueAdapter.class);
    private static final long MIN_IDLE_PARK_NANOS = TimeUnit.MICROSECONDS.toNanos(200);
    private static final long BATCH_WAIT_STEP_NANOS = TimeUnit.MICROSECONDS.toNanos(200);

    private final ObjectMapper objectMapper;
    private final QueueProperties queueProperties;
    private final Map<TopicPartition, ChronicleQueue> queues = new ConcurrentHashMap<>();
    private final Map<TopicPartition, ThreadLocal<ExcerptAppender>> appenders = new ConcurrentHashMap<>();
    private final Map<TopicPartition, CopyOnWriteArrayList<Thread>> partitionWaiters = new ConcurrentHashMap<>();
    private final AtomicInteger roundRobinPartition = new AtomicInteger();

    public ChronicleQueueAdapter(ObjectMapper objectMapper) {
        this(objectMapper, new QueueProperties());
    }

    public ChronicleQueueAdapter(ObjectMapper objectMapper, QueueProperties queueProperties) {
        this.objectMapper = objectMapper;
        this.queueProperties = queueProperties;
    }

    @Override
    public void send(String topic, String key, byte[] message) {
        long started = ImMetrics.startTimer();
        TopicPartition tp = new TopicPartition(topic, resolvePartition(key));
        ExcerptAppender appender = appender(tp);
        try (DocumentContext context = appender.writingDocument()) {
            context.wire().write("key").text(key);
            context.wire().write("payload").bytes(message);
            ImMetrics.queuePublish("chronicle", topic, true, started);
        } catch (Exception e) {
            ImMetrics.queuePublish("chronicle", topic, false, started);
            throw new IllegalStateException("Failed to write Chronicle queue message", e);
        }
        signalWaiters(tp);
    }

    @Override
    public void sendBatch(String topic, List<KeyedMessage<byte[]>> messages) {
        if (messages == null || messages.isEmpty()) {
            return;
        }
        int partitions = partitionCount();
        BitSet touched = new BitSet(partitions);
        long started = ImMetrics.startTimer();
        try {
            for (KeyedMessage<byte[]> message : messages) {
                if (message == null) {
                    continue;
                }
                int partition = resolvePartition(message.key());
                ExcerptAppender appender = appender(new TopicPartition(topic, partition));
                try (DocumentContext context = appender.writingDocument()) {
                    context.wire().write("key").text(message.key());
                    context.wire().write("payload").bytes(message.payload());
                }
                touched.set(partition);
            }
            ImMetrics.queuePublish("chronicle", topic, true, started);
        } catch (Exception e) {
            ImMetrics.queuePublish("chronicle", topic, false, started);
            throw new IllegalStateException("Failed to write Chronicle queue message batch", e);
        }
        for (int p = touched.nextSetBit(0); p >= 0; p = touched.nextSetBit(p + 1)) {
            signalWaiters(new TopicPartition(topic, p));
        }
    }

    @Override
    public <T> Subscription subscribe(
            String topic,
            String group,
            int concurrency,
            Class<T> payloadType,
            QueueMessageHandler<T> handler) {
        int partitions = partitionCount();
        int workerCount = Math.min(Math.max(1, concurrency), partitions);
        AtomicBoolean running = new AtomicBoolean(true);
        AtomicBoolean paused = new AtomicBoolean(false);
        InFlightTracker inFlight = new InFlightTracker();
        List<Thread> workerThreads = new CopyOnWriteArrayList<>();
        AtomicInteger threadIndex = new AtomicInteger();
        ExecutorService poller = Executors.newFixedThreadPool(workerCount, runnable -> {
            int idx = threadIndex.getAndIncrement();
            Thread thread = new Thread(runnable, buildPollerThreadName(topic, workerCount, idx));
            thread.setDaemon(false);
            return thread;
        });

        for (int worker = 0; worker < workerCount; worker++) {
            int workerIndex = worker;
            poller.submit(() -> {
                List<PartitionTailer> assigned = assignTailers(topic, group, workerIndex, workerCount, partitions);
                runSingleWorker(topic, assigned, payloadType, handler, running, paused, inFlight, workerThreads);
            });
        }
        return new ChronicleControlledSubscription(
                group, topic, poller, running, paused, inFlight, workerThreads);
    }

    @Override
    public <T> Subscription subscribeBatch(
            String topic,
            String group,
            int concurrency,
            int batchSize,
            long batchIntervalMs,
            Class<T> payloadType,
            QueueMessageHandler<List<KeyedMessage<T>>> handler) {
        int partitions = partitionCount();
        int workerCount = Math.min(Math.max(1, concurrency), partitions);
        int effectiveBatchSize = Math.max(1, batchSize);
        long effectiveBatchIntervalMs = Math.max(1L, batchIntervalMs);
        AtomicBoolean running = new AtomicBoolean(true);
        AtomicBoolean paused = new AtomicBoolean(false);
        InFlightTracker inFlight = new InFlightTracker();
        List<Thread> workerThreads = new CopyOnWriteArrayList<>();
        AtomicInteger threadIndex = new AtomicInteger();
        ExecutorService poller = Executors.newFixedThreadPool(workerCount, runnable -> {
            int idx = threadIndex.getAndIncrement();
            Thread thread = new Thread(runnable, buildPollerThreadName(topic, workerCount, idx));
            thread.setDaemon(false);
            return thread;
        });

        for (int worker = 0; worker < workerCount; worker++) {
            int workerIndex = worker;
            poller.submit(() -> {
                List<PartitionTailer> assigned = assignTailers(topic, group, workerIndex, workerCount, partitions);
                runBatchWorker(
                        topic,
                        assigned,
                        effectiveBatchSize,
                        effectiveBatchIntervalMs,
                        payloadType,
                        handler,
                        running,
                        paused,
                        inFlight,
                        workerThreads);
            });
        }
        return new ChronicleControlledSubscription(
                group, topic, poller, running, paused, inFlight, workerThreads);
    }

    private final class ChronicleControlledSubscription implements Subscription {

        private final String listenerId;
        private final String topic;
        private final ExecutorService poller;
        private final AtomicBoolean running;
        private final AtomicBoolean paused;
        private final InFlightTracker inFlight;
        private final List<Thread> workerThreads;

        private ChronicleControlledSubscription(
                String listenerId,
                String topic,
                ExecutorService poller,
                AtomicBoolean running,
                AtomicBoolean paused,
                InFlightTracker inFlight,
                List<Thread> workerThreads) {
            this.listenerId = listenerId;
            this.topic = topic;
            this.poller = poller;
            this.running = running;
            this.paused = paused;
            this.inFlight = inFlight;
            this.workerThreads = workerThreads;
        }

        @Override
        public void unsubscribe() {
            stopPoller(poller, running, workerThreads, topic, listenerId);
        }

        @Override
        public String listenerId() {
            return listenerId;
        }

        @Override
        public String topic() {
            return topic;
        }

        @Override
        public String backend() {
            return "chronicle";
        }

        @Override
        public boolean supportsPause() {
            return true;
        }

        @Override
        public void pause() {
            paused.set(true);
        }

        @Override
        public void resume() {
            if (paused.compareAndSet(true, false)) {
                for (Thread worker : workerThreads) {
                    LockSupport.unpark(worker);
                }
            }
        }

        @Override
        public boolean isPaused() {
            return paused.get();
        }

        @Override
        public int inFlight() {
            return inFlight.current();
        }

        @Override
        public boolean awaitInFlight(Duration timeout) {
            return inFlight.awaitZero(timeout);
        }
    }

    protected ExcerptAppender createAppender(ChronicleQueue queue) {
        return queue.createAppender();
    }

    private int partitionCount() {
        return Math.max(1, queueProperties.getChronicle().getPartitions());
    }

    private int resolvePartition(String key) {
        int partitions = partitionCount();
        if (partitions <= 1) {
            return 0;
        }
        if (key == null || key.isEmpty()) {
            return Math.floorMod(roundRobinPartition.getAndIncrement(), partitions);
        }
        return HashMix.shardIndex(key, partitions);
    }

    private ChronicleQueue queue(TopicPartition tp) {
        return queues.computeIfAbsent(tp, key ->
                ChronicleQueue.singleBuilder(queueProperties.partitionDir(key.topic(), key.partition()).toFile())
                        .build());
    }

    private ExcerptAppender appender(TopicPartition tp) {
        return appenders.computeIfAbsent(tp, key ->
                ThreadLocal.withInitial(() -> createAppender(queue(key)))).get();
    }

    private List<PartitionTailer> assignTailers(
            String topic,
            String group,
            int workerIndex,
            int workerCount,
            int partitions) {
        List<PartitionTailer> assigned = new ArrayList<>();
        for (int p = workerIndex; p < partitions; p += workerCount) {
            TopicPartition tp = new TopicPartition(topic, p);
            assigned.add(new PartitionTailer(tp, queue(tp).createTailer(group)));
        }
        return assigned;
    }

    private void registerWaiters(List<PartitionTailer> assigned, Thread current, List<Thread> workerThreads) {
        workerThreads.add(current);
        for (PartitionTailer pt : assigned) {
            partitionWaiters.computeIfAbsent(pt.topicPartition(), ignored -> new CopyOnWriteArrayList<>())
                    .add(current);
        }
    }

    private void unregisterWaiters(List<PartitionTailer> assigned, Thread current, List<Thread> workerThreads) {
        workerThreads.remove(current);
        for (PartitionTailer pt : assigned) {
            CopyOnWriteArrayList<Thread> waiters = partitionWaiters.get(pt.topicPartition());
            if (waiters != null) {
                waiters.remove(current);
            }
        }
    }

    private void signalWaiters(TopicPartition tp) {
        CopyOnWriteArrayList<Thread> waiters = partitionWaiters.get(tp);
        if (waiters == null || waiters.isEmpty()) {
            return;
        }
        for (Thread waiter : waiters) {
            LockSupport.unpark(waiter);
        }
    }

    private <T> void runSingleWorker(
            String topic,
            List<PartitionTailer> assigned,
            Class<T> payloadType,
            QueueMessageHandler<T> handler,
            AtomicBoolean running,
            AtomicBoolean paused,
            InFlightTracker inFlight,
            List<Thread> workerThreads) {
        Thread current = Thread.currentThread();
        registerWaiters(assigned, current, workerThreads);
        long idleBackoffNs = MIN_IDLE_PARK_NANOS;
        try {
            while (running.get()) {
                if (paused.get()) {
                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(50));
                    continue;
                }
                boolean consumedAny = false;
                for (PartitionTailer pt : assigned) {
                    if (!running.get() || paused.get()) {
                        break;
                    }
                    if (pollSingleOnce(topic, pt.tailer(), payloadType, handler, inFlight)) {
                        consumedAny = true;
                    }
                }
                if (consumedAny) {
                    idleBackoffNs = MIN_IDLE_PARK_NANOS;
                } else if (running.get()) {
                    idleBackoffNs = parkIdle(idleBackoffNs);
                }
            }
        } finally {
            unregisterWaiters(assigned, current, workerThreads);
        }
    }

    private <T> boolean pollSingleOnce(
            String topic,
            ExcerptTailer tailer,
            Class<T> payloadType,
            QueueMessageHandler<T> handler,
            InFlightTracker inFlight) {
        long index = tailer.index();
        String key = "";
        byte[] payload = null;
        T value = null;
        boolean present = false;
        try (DocumentContext context = tailer.readingDocument()) {
            if (context.isPresent()) {
                present = true;
                String readKey = context.wire().read("key").text();
                key = readKey == null ? "" : readKey;
                payload = readPayload(context);
                value = deserialize(payloadType, payload);
            }
        } catch (Exception e) {
            logger.error("Failed to read Chronicle Queue message; rewinding for supervised retry", e);
            tailer.moveToIndex(index);
            sleepQuietly(queueProperties.getPollIntervalMillis());
            return false;
        }
        if (!present) {
            return false;
        }
        final String deadLetterKey = key;
        final byte[] deadLetterPayload = payload;
        final T decodedValue = value;
        inFlight.enter();
        try {
            invokeWithRetry(() -> handler.handle(decodedValue),
                    () -> send(topic + ".DLT", deadLetterKey, deadLetterPayload));
        } catch (Exception e) {
            logger.error("Failed to consume Chronicle Queue message; rewinding for supervised retry", e);
            tailer.moveToIndex(index);
            sleepQuietly(queueProperties.getPollIntervalMillis());
        } finally {
            inFlight.exit();
        }
        return true;
    }

    private <T> void runBatchWorker(
            String topic,
            List<PartitionTailer> assigned,
            int batchSize,
            long batchIntervalMs,
            Class<T> payloadType,
            QueueMessageHandler<List<KeyedMessage<T>>> handler,
            AtomicBoolean running,
            AtomicBoolean paused,
            InFlightTracker inFlight,
            List<Thread> workerThreads) {
        Thread current = Thread.currentThread();
        registerWaiters(assigned, current, workerThreads);
        long batchIntervalNanos = TimeUnit.MILLISECONDS.toNanos(batchIntervalMs);
        long idleBackoffNs = MIN_IDLE_PARK_NANOS;
        try {
            while (running.get()) {
                if (paused.get()) {
                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(50));
                    continue;
                }
                boolean consumedAny = false;
                for (PartitionTailer pt : assigned) {
                    if (!running.get() || paused.get()) {
                        break;
                    }
                    if (pollBatchOnce(topic, pt.tailer(), batchSize, batchIntervalNanos, payloadType, handler, running, inFlight)) {
                        consumedAny = true;
                    }
                }
                if (consumedAny) {
                    idleBackoffNs = MIN_IDLE_PARK_NANOS;
                } else if (running.get()) {
                    idleBackoffNs = parkIdle(idleBackoffNs);
                }
            }
        } finally {
            unregisterWaiters(assigned, current, workerThreads);
        }
    }

    private <T> boolean pollBatchOnce(
            String topic,
            ExcerptTailer tailer,
            int batchSize,
            long batchIntervalNanos,
            Class<T> payloadType,
            QueueMessageHandler<List<KeyedMessage<T>>> handler,
            AtomicBoolean running,
            InFlightTracker inFlight) {
        long batchStartIndex = tailer.index();
        List<KeyedMessage<T>> batch = new ArrayList<>(Math.min(batchSize, 64));
        List<KeyedMessage<byte[]>> rawBatch = new ArrayList<>(Math.min(batchSize, 64));
        long deadline = 0L;

        while (running.get() && batch.size() < batchSize) {
            boolean read = false;
            try (DocumentContext context = tailer.readingDocument()) {
                if (context.isPresent()) {
                    read = true;
                    String key = context.wire().read("key").text();
                    byte[] payload = readPayload(context);
                    batch.add(new KeyedMessage<>(key, deserialize(payloadType, payload)));
                    rawBatch.add(new KeyedMessage<>(key, payload));
                    if (deadline == 0L) {
                        deadline = System.nanoTime() + batchIntervalNanos;
                    }
                }
            } catch (Exception e) {
                logger.error("Failed to read Chronicle queue batch; rewinding", e);
                tailer.moveToIndex(batchStartIndex);
                sleepQuietly(queueProperties.getPollIntervalMillis());
                return false;
            }
            if (!read) {
                if (batch.isEmpty()) {
                    return false;
                }
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0L) {
                    break;
                }
                LockSupport.parkNanos(Math.min(BATCH_WAIT_STEP_NANOS, remaining));
            }
        }

        if (batch.isEmpty()) {
            return false;
        }
        inFlight.enter();
        try {
            invokeWithRetry(() -> handler.handle(batch), () -> {
                for (KeyedMessage<byte[]> message : rawBatch) {
                    send(topic + ".DLT", message.key(), message.payload());
                }
            });
        } catch (Exception e) {
            logger.error("Failed to supervise Chronicle batch; rewinding", e);
            tailer.moveToIndex(batchStartIndex);
            sleepQuietly(queueProperties.getPollIntervalMillis());
        } finally {
            inFlight.exit();
        }
        return true;
    }

    private long parkIdle(long currentBackoffNs) {
        long maxParkNs = Math.max(MIN_IDLE_PARK_NANOS,
                TimeUnit.MILLISECONDS.toNanos(Math.max(1L, queueProperties.getPollIntervalMillis())));
        long parkNs = Math.min(currentBackoffNs, maxParkNs);
        LockSupport.parkNanos(parkNs);
        return Math.min(parkNs << 1, maxParkNs);
    }

    private void stopPoller(
            ExecutorService poller,
            AtomicBoolean running,
            List<Thread> workerThreads,
            String topic,
            String group) {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        for (Thread thread : workerThreads) {
            LockSupport.unpark(thread);
        }
        poller.shutdown();
        try {
            if (!poller.awaitTermination(30, TimeUnit.SECONDS)) {
                logger.warn("Chronicle queue poller stop timed out, topic={}, group={}", topic, group);
                poller.shutdownNow();
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            poller.shutdownNow();
        }
    }

    private void invokeWithRetry(ThrowingRunnable handler, ThrowingRunnable deadLetter) throws Exception {
        Exception lastFailure = null;
        int maxAttempts = queueProperties.getConsumer().getMaxAttempts();
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                handler.run();
                return;
            } catch (Exception e) {
                lastFailure = e;
                logger.warn("Chronicle handler failed, attempt={}/{}", attempt, maxAttempts, e);
                if (attempt < maxAttempts) {
                    long baseInterval = queueProperties.getConsumer().getRetryIntervalMillis();
                    long backoff = Math.min(baseInterval * attempt, baseInterval * 4L);
                    sleepQuietly(backoff);
                }
            }
        }
        deadLetter.run();
        logger.error("Chronicle handler exhausted retries; message moved to DLT", lastFailure);
    }

    private byte[] readPayload(DocumentContext context) {
        byte[] payload = context.wire().read("payload").bytes();
        return payload == null ? new byte[0] : payload;
    }

    @SuppressWarnings("unchecked")
    private <T> T deserialize(Class<T> payloadType, byte[] payload) throws Exception {
        if (payloadType == byte[].class) {
            return (T) payload;
        }
        if (payloadType == Message.class) {
            return (T) ProtoMessageMapper.fromProto(
                    ProtoMessage.parseFrom(payload));
        }
        if (payloadType == HistoryEvent.class) {
            return (T) ProtoHistoryEventMapper.fromProto(
                    ProtoHistoryEvent.parseFrom(payload));
        }
        if (payloadType == OfflinePushEvent.class) {
            return (T) ProtoOfflinePushEventMapper.fromProto(
                    ProtoOfflinePushEvent.parseFrom(payload));
        }
        return objectMapper.readValue(payload, payloadType);
    }

    private static String buildPollerThreadName(String topic, int workerCount, int index) {
        return workerCount == 1 ? "cq-" + topic : "cq-" + topic + "-" + index;
    }

    private void sleepQuietly(long millis) {
        try {
            Thread.sleep(Math.max(1L, millis));
        } catch (InterruptedException interruptedException) {
            Thread.currentThread().interrupt();
        }
    }

    private record TopicPartition(String topic, int partition) {
    }

    private record PartitionTailer(TopicPartition topicPartition, ExcerptTailer tailer) {
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }
}
