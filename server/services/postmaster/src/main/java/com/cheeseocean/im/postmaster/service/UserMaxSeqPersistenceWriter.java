package com.cheeseocean.im.postmaster.service;

import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.common.core.concurrent.ShardedAsyncBatchWriter;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.node.DrainParticipant;
import com.cheeseocean.im.common.core.ops.OpsConstants;
import com.cheeseocean.im.postmaster.config.UserMaxSeqPersistenceWriterProperties;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

/**
 * user maxSeq 异步持久化写后缓冲，按 userId 分桶聚合批写同步位点。
 *
 * <p>恢复依据：若实例崩溃导致未落盘缓冲丢失且热缓存失效，个人最高可见进度可由持久消息历史
 * 结合群成员生命周期区间重新计算，不依赖本内存缓冲作为唯一真相源。</p>
 *
 * @author xxxcrel
 */
@Component
public class UserMaxSeqPersistenceWriter implements DrainParticipant {

    private static final Logger log = CommonLoggers.POSTMASTER;
    private static final int DRAIN_BATCH_SIZE = 200;

    record UserMaxSeqEntry(String userId, String conversationId, long maxSeq) {
    }

    public record WriterStats(long accepted, long overflowFallbacks, long retryScheduled, long exhaustedFailures) {
    }

    private final UserConversationSyncPointRepository syncPointRepository;
    private final ShardedAsyncBatchWriter<String, UserMaxSeqEntry> writer;

    @Autowired
    public UserMaxSeqPersistenceWriter(
            UserConversationSyncPointRepository syncPointRepository,
            UserMaxSeqPersistenceWriterProperties properties) {
        this(syncPointRepository, properties.getWorkerCount(),
                properties.getQueueCapacityPerWorker(), true);
    }

    UserMaxSeqPersistenceWriter(
            UserConversationSyncPointRepository syncPointRepository,
            int workerCount,
            int queueCapacityPerWorker,
            boolean startWorkers) {
        this.syncPointRepository = syncPointRepository;
        this.writer = new ShardedAsyncBatchWriter<>(
                "user_max_seq",
                "user-max-seq-drain-",
                log,
                workerCount,
                queueCapacityPerWorker,
                DRAIN_BATCH_SIZE,
                startWorkers,
                entry -> entry.userId() + ":" + entry.conversationId(),
                (existing, incoming) -> incoming.maxSeq() > existing.maxSeq() ? incoming : existing,
                this::persistBatch,
                this::persistSingle);
    }

    /** 将一条 user maxSeq 更新入队；两级有界队列均满时同步落 Mongo，失败明确抛错。 */
    public void enqueue(String userId, String conversationId, long maxSeq) {
        writer.enqueue(userId, new UserMaxSeqEntry(userId, conversationId, maxSeq));
    }

    public WriterStats stats() {
        ShardedAsyncBatchWriter.Stats stats = writer.stats();
        return new WriterStats(
                stats.accepted(), stats.overflowFallbacks(), stats.retryScheduled(), stats.exhaustedFailures());
    }

    int bucketIndex(String userId) {
        return writer.bucketIndex(userId);
    }

    @Override
    public String name() {
        return OpsConstants.DRAIN_USER_MAX_SEQ_WRITER;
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

    private void persistBatch(List<UserMaxSeqEntry> compacted) {
        syncPointRepository.updateMaxSeqBatch(compacted.stream()
                .map(entry -> new UserConversationSyncPointRepository.MaxSeqUpdate(
                        entry.userId(), entry.conversationId(), entry.maxSeq()))
                .toList());
    }

    private void persistSingle(UserMaxSeqEntry entry) {
        syncPointRepository.updateMaxSeq(entry.userId(), entry.conversationId(), entry.maxSeq());
    }
}
