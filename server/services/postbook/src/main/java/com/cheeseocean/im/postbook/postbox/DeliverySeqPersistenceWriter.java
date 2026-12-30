package com.cheeseocean.im.postbook.postbox;

import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository.DeliveredSeqUpdate;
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
 * <p>恢复依据：按 {@code (userId, conversationId)} 合并持久化会话级送达水位到
 * {@code im_user_conversation_sync_point.delivered_seq}，实例崩溃后由持久同步位点与客户端显式送达 ACK 幂等重放恢复。</p>
 *
 * @author xxxcrel
 */
@Component
public class DeliverySeqPersistenceWriter implements DrainParticipant {

    private static final Logger log = CommonLoggers.POSTBOOK;
    private static final int DRAIN_BATCH_SIZE = 500;

    record Entry(String userId, String conversationId, long seq) {
        Entry(String userId, String conversationId, long seq, int ignoredAttempts) {
            this(userId, conversationId, seq);
        }
    }

    private final UserConversationSyncPointRepository syncPointRepository;
    private final ShardedAsyncBatchWriter<String, Entry> writer;

    @Autowired
    public DeliverySeqPersistenceWriter(
            UserConversationSyncPointRepository syncPointRepository,
            @Value("${cheeseim.delivery-state.writer-workers:4}") int workerCount,
            @Value("${cheeseim.delivery-state.writer-queue-capacity:20000}") int queueCapacityPerWorker) {
        this(syncPointRepository, Math.max(1, workerCount), Math.max(1, queueCapacityPerWorker), true);
    }

    DeliverySeqPersistenceWriter(
            UserConversationSyncPointRepository syncPointRepository,
            int workerCount,
            int queueCapacityPerWorker,
            boolean startWorkers) {
        this.syncPointRepository = syncPointRepository;
        this.writer = new ShardedAsyncBatchWriter<>(
                "delivery_seq",
                "delivery-seq-drain-",
                log,
                workerCount,
                queueCapacityPerWorker,
                DRAIN_BATCH_SIZE,
                startWorkers,
                entry -> entry.userId() + '\0' + entry.conversationId(),
                (left, right) -> left.seq() >= right.seq() ? left : right,
                this::persistBatch,
                this::persistSingle);
    }

    public boolean enqueue(String userId, String conversationId, long seq) {
        writer.enqueue(userId, new Entry(userId, conversationId, seq));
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
                    entry.userId(), entry.conversationId(), entry.seq()));
        }
        syncPointRepository.updateDeliveredSeqBatch(batch);
    }

    private void persistSingle(Entry entry) {
        syncPointRepository.updateDeliveredSeqBatch(
                List.of(new DeliveredSeqUpdate(entry.userId(), entry.conversationId(), entry.seq())));
    }
}
