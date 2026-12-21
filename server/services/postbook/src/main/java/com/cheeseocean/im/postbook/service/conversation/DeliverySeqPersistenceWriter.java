package com.cheeseocean.im.postbook.service.conversation;

import com.cheeseocean.im.common.core.business.repository.DeviceConversationDeliveryRepository;
import com.cheeseocean.im.common.core.business.repository.DeviceConversationDeliveryRepository.DeliveredSeqUpdate;
import com.cheeseocean.im.common.core.concurrent.ShardedAsyncBatchWriter;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.node.DrainParticipant;
import com.cheeseocean.im.common.core.ops.OpsConstants;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * deliveredSeq 按 userId 分桶的多 worker 有界批量 write-behind 写入器。
 *
 * <p>恢复依据：按 {@code (userId, deviceId, conversationId)} 隔离持久化设备送达水位，
 * 实例崩溃后由持久设备送达表与客户端显式送达 ACK 幂等重放恢复，跨设备不串用。</p>
 *
 * @author xxxcrel
 */
@Component
public class DeliverySeqPersistenceWriter implements DrainParticipant {

    private static final Logger log = CommonLoggers.POSTBOOK;
    private static final int DEFAULT_WORKER_COUNT = 4;
    private static final int DEFAULT_QUEUE_CAPACITY_PER_WORKER = 20_000;
    private static final int DRAIN_BATCH_SIZE = 500;

    record Entry(String userId, String deviceId, String conversationId, long seq) {
        Entry(String userId, String deviceId, String conversationId, long seq, int ignoredAttempts) {
            this(userId, deviceId, conversationId, seq);
        }
    }

    private final DeviceConversationDeliveryRepository repository;
    private final ShardedAsyncBatchWriter<String, Entry> writer;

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

    DeliverySeqPersistenceWriter(
            DeviceConversationDeliveryRepository repository,
            int workerCount,
            int queueCapacityPerWorker,
            boolean startWorkers) {
        this.repository = repository;
        this.writer = new ShardedAsyncBatchWriter<>(
                "delivery_seq",
                "delivery-seq-drain-",
                log,
                workerCount,
                queueCapacityPerWorker,
                DRAIN_BATCH_SIZE,
                startWorkers,
                entry -> entry.userId() + '\0' + entry.deviceId() + '\0' + entry.conversationId(),
                (left, right) -> left.seq() >= right.seq() ? left : right,
                this::persistBatch,
                this::persistSingle);
    }

    public boolean enqueue(String userId, String deviceId, String conversationId, long seq) {
        writer.enqueue(userId, new Entry(userId, deviceId, conversationId, seq));
        return true;
    }

    int bucketIndex(String userId) {
        return writer.bucketIndex(userId);
    }

    void persist(List<Entry> entries) {
        writer.persistDirect(entries, Entry::userId, true);
    }

    int pendingRetryCount() {
        return writer.pendingRetryCount();
    }

    @Override
    public String name() {
        return OpsConstants.DRAIN_DELIVERY_SEQ_WRITER;
    }

    @Override
    public int order() {
        return 150;
    }

    @Override
    public void awaitFlush(Duration timeout) {
        writer.shutdown(timeout);
    }

    @PreDestroy
    public void shutdown() {
        writer.shutdown();
    }

    private void persistBatch(List<Entry> aggregated) {
        List<DeliveredSeqUpdate> batch = new ArrayList<>(aggregated.size());
        for (Entry entry : aggregated) {
            batch.add(new DeliveredSeqUpdate(
                    entry.userId(), entry.deviceId(), entry.conversationId(), entry.seq()));
        }
        repository.updateDeliveredSeqBatch(batch);
    }

    private void persistSingle(Entry entry) {
        repository.updateDeliveredSeq(entry.userId(), entry.deviceId(), entry.conversationId(), entry.seq());
    }
}
