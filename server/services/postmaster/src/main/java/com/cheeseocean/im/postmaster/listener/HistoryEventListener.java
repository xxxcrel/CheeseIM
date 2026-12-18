package com.cheeseocean.im.postmaster.listener;

import com.cheeseocean.im.common.api.event.HistoryEvent;
import com.cheeseocean.im.common.api.protocol.ProtoHistoryEventMapper;
import com.cheeseocean.im.common.core.constants.TopicNames;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import com.cheeseocean.im.common.core.ops.OpsConstants;
import com.cheeseocean.im.common.core.queue.BatchMessageProcessingException;
import com.cheeseocean.im.common.core.queue.annotation.QueueListener;
import com.cheeseocean.im.postmaster.history.BlockHistoryPersistenceService;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 历史消息队列监听器，按微批聚合跨会话历史事件并合并单次 Mongo BulkOperations 落库。
 *
 * @author xxxcrel
 */
@Component
public class HistoryEventListener {

    private final BlockHistoryPersistenceService persistenceService;

    public HistoryEventListener(BlockHistoryPersistenceService persistenceService) {
        this.persistenceService = persistenceService;
    }

    @QueueListener(
            topic = TopicNames.HISTORY,
            group = "postmaster-history",
            concurrency = 1,
            batch = true,
            batchSize = 200,
            batchIntervalMs = 5,
            groupByKey = false)
    public void onBatch(List<byte[]> payloads) {
        if (payloads == null || payloads.isEmpty()) {
            return;
        }
        List<HistoryEvent> events = new ArrayList<>(payloads.size());
        for (int i = 0; i < payloads.size(); i++) {
            byte[] payload = payloads.get(i);
            if (payload == null || payload.length == 0) {
                continue;
            }
            try {
                events.add(parseEvent(payload));
            } catch (RuntimeException exception) {
                // 先将已成功解码的前序事件落盘，再抛精准索引异常，防止 Spring Kafka 提交尚未持久化的前序 offset。
                if (!events.isEmpty()) {
                    persistenceService.persistBatch(events);
                }
                throw BatchMessageProcessingException.nonRetryable(i, exception.getMessage(), exception);
            }
        }
        if (!events.isEmpty()) {
            long persistStart = ImMetrics.startTimer();
            persistenceService.persistBatch(events);
            ImMetrics.messageStageLatency(OpsConstants.STAGE_HISTORY_PERSIST, System.nanoTime() - persistStart);
        }
    }

    public void onMessage(byte[] payload) {
        long persistStart = ImMetrics.startTimer();
        persistenceService.persist(parseEvent(payload));
        ImMetrics.messageStageLatency(OpsConstants.STAGE_HISTORY_PERSIST, System.nanoTime() - persistStart);
    }

    private HistoryEvent parseEvent(byte[] payload) {
        try {
            return ProtoHistoryEventMapper.parse(payload);
        } catch (Exception e) {
            throw new IllegalArgumentException("failed to parse history event payload", e);
        }
    }
}
