package com.cheeseocean.im.postbook.service.conversation;

import com.cheeseocean.im.postbook.config.ReadSeqPersistenceWriterProperties;
import com.cheeseocean.im.common.core.business.repository.UserConversationRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.common.core.concurrent.ShardedAsyncBatchWriter;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.node.DrainParticipant;
import com.cheeseocean.im.common.core.ops.OpsConstants;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * readSeq 异步持久化写后缓冲（write-behind buffer）。
 *
 * <p>Redis 在热路径同步推进单调水位；持久层经 {@link ShardedAsyncBatchWriter} 按 userId 分桶异步聚合批写
 * {@link UserConversationSyncPointRepository}，并在已追平时清零 {@link UserConversationRepository} 未读快照。
 * 恢复依据：消息历史不能证明用户已读，崩溃丢失未落盘缓冲后由持久同步位点与客户端幂等已读 ACK 重放恢复。</p>
 *
 * @author xxxcrel
 */
@Component
public class ReadSeqPersistenceWriter implements DrainParticipant {

    private static final Logger log = CommonLoggers.POSTBOOK;
    private static final int DRAIN_BATCH_SIZE = 100;

    record ReadSeqEntry(String userId, String conversationId, long readSeq, boolean resetUnreadCount) {
    }

    public record WriterStats(long accepted, long overflowFallbacks, long retryScheduled, long exhaustedFailures) {
    }

    private final UserConversationSyncPointRepository offsetRepository;
    private final UserConversationRepository stateRepository;
    private final ShardedAsyncBatchWriter<String, ReadSeqEntry> writer;

    @Autowired
    public ReadSeqPersistenceWriter(
            UserConversationSyncPointRepository offsetRepository,
            UserConversationRepository stateRepository,
            ReadSeqPersistenceWriterProperties properties) {
        this(offsetRepository, stateRepository, properties.getWorkerCount(),
                properties.getQueueCapacityPerWorker(), true);
    }

    ReadSeqPersistenceWriter(
            UserConversationSyncPointRepository offsetRepository,
            UserConversationRepository stateRepository,
            int workerCount,
            int queueCapacityPerWorker,
            boolean startWorkers) {
        this.offsetRepository = offsetRepository;
        this.stateRepository = stateRepository;
        this.writer = new ShardedAsyncBatchWriter<>(
                "read_seq",
                "read-seq-drain-",
                log,
                workerCount,
                queueCapacityPerWorker,
                DRAIN_BATCH_SIZE,
                startWorkers,
                entry -> entry.userId() + ":" + entry.conversationId(),
                ReadSeqPersistenceWriter::mergeEntries,
                this::persistBatch,
                this::persistSingle);
    }

    /** 将一条已追平的 readSeq 更新入队；两级有界队列均满时同步落 Mongo。 */
    public void enqueue(String userId, String conversationId, long readSeq) {
        enqueue(userId, conversationId, readSeq, true);
    }

    /** 将一条 readSeq 更新入队；仅当 {@code resetUnreadCount} 为 true（已追平）时清零会话未读快照。 */
    public void enqueue(String userId, String conversationId, long readSeq, boolean resetUnreadCount) {
        writer.enqueue(userId, new ReadSeqEntry(userId, conversationId, readSeq, resetUnreadCount));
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
        return OpsConstants.DRAIN_READ_SEQ_WRITER;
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

    private static ReadSeqEntry mergeEntries(ReadSeqEntry existing, ReadSeqEntry incoming) {
        if (incoming.readSeq() > existing.readSeq()) {
            return incoming;
        }
        if (incoming.readSeq() == existing.readSeq()) {
            boolean resetUnread = existing.resetUnreadCount() && incoming.resetUnreadCount();
            return new ReadSeqEntry(existing.userId(), existing.conversationId(), existing.readSeq(), resetUnread);
        }
        return existing;
    }

    private void persistBatch(List<ReadSeqEntry> batch) {
        List<UserConversationSyncPointRepository.ReadSeqUpdate> readUpdates = new ArrayList<>(batch.size());
        List<UserConversationRepository.ConversationKey> conversationKeys = new ArrayList<>(batch.size());
        for (ReadSeqEntry entry : batch) {
            readUpdates.add(new UserConversationSyncPointRepository.ReadSeqUpdate(
                    entry.userId(), entry.conversationId(), entry.readSeq()));
            if (entry.resetUnreadCount()) {
                conversationKeys.add(new UserConversationRepository.ConversationKey(
                        entry.userId(), entry.conversationId()));
            }
        }
        offsetRepository.updateReadSeqBatch(readUpdates);
        if (!conversationKeys.isEmpty()) {
            stateRepository.resetUnreadCountBatch(conversationKeys);
        }
    }

    private void persistSingle(ReadSeqEntry entry) {
        offsetRepository.updateReadSeq(entry.userId(), entry.conversationId(), entry.readSeq());
        if (entry.resetUnreadCount()) {
            Map<String, Object> fields = new HashMap<>();
            fields.put("unreadCount", 0);
            stateRepository.updateFields(entry.userId(), entry.conversationId(), fields);
        }
    }
}
