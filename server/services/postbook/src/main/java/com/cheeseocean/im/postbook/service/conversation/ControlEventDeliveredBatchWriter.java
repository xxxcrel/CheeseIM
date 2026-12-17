package com.cheeseocean.im.postbook.service.conversation;

import com.cheeseocean.im.common.core.business.repository.ConversationControlEventRepository;
import com.cheeseocean.im.common.core.concurrent.ShardedAsyncBatchWriter;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.function.Function;

/**
 * 控制事件在线快路径 {@code DELIVERED} 状态批量回写器，将高频逐条 {@code updateFirst}
 * 合并为单次 {@code updateMulti($in)}，降低送达/已读回执对 MongoDB 的写放大。
 *
 * @author xxxcrel
 */
@Component
public class ControlEventDeliveredBatchWriter {

    private static final Logger log = CommonLoggers.POSTBOOK;
    private static final int DEFAULT_WORKERS = 2;
    private static final int DEFAULT_QUEUE_CAPACITY = 50_000;
    private static final int DRAIN_BATCH_SIZE = 500;
    private static final long BATCH_LINGER_MS = 15L;

    private final ConversationControlEventRepository repository;
    private final ShardedAsyncBatchWriter<String, String> writer;

    @Autowired
    public ControlEventDeliveredBatchWriter(
            ConversationControlEventRepository repository,
            @Value("${cheeseim.control-event.delivered-writer-workers:2}") int workerCount,
            @Value("${cheeseim.control-event.delivered-writer-queue-capacity:50000}") int queueCapacityPerWorker) {
        this(repository, Math.max(1, workerCount), Math.max(1, queueCapacityPerWorker), true);
    }

    ControlEventDeliveredBatchWriter(
            ConversationControlEventRepository repository,
            int workerCount,
            int queueCapacityPerWorker,
            boolean startWorkers) {
        this.repository = repository;
        this.writer = new ShardedAsyncBatchWriter<>(
                "control_event_delivered",
                "control-event-delivered-drain-",
                log,
                workerCount,
                queueCapacityPerWorker,
                DRAIN_BATCH_SIZE,
                BATCH_LINGER_MS,
                startWorkers,
                Function.identity(),
                (left, right) -> left,
                this::persistBatch,
                this::persistSingle);
    }

    public void enqueue(String eventId) {
        if (eventId == null || eventId.isBlank()) {
            return;
        }
        writer.enqueue(eventId, eventId);
    }

    @PreDestroy
    public void shutdown() {
        writer.shutdown();
    }

    private void persistBatch(List<String> eventIds) {
        repository.markDeliveredDirectlyBatch(eventIds);
    }

    private void persistSingle(String eventId) {
        repository.markDeliveredDirectly(eventId);
    }
}
