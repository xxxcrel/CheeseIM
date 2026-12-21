package com.cheeseocean.im.postmaster.listener;

import com.cheeseocean.im.common.api.event.HistoryEvent;
import com.cheeseocean.im.common.api.protocol.ProtoHistoryEventMapper;
import com.cheeseocean.im.common.core.constants.TopicNames;
import com.cheeseocean.im.common.core.history.HistoryIdentityConflictException;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import com.cheeseocean.im.common.core.ops.OpsConstants;
import com.cheeseocean.im.common.core.queue.BatchMessageProcessingException;
import com.cheeseocean.im.common.core.queue.annotation.QueueListener;
import com.cheeseocean.im.postmaster.history.BlockHistoryPersistenceService;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 历史消息队列监听器，按微批聚合跨会话历史事件并合并单次批写落库；
 * 遇到确定性身份冲突时回滚整批并按原始位置缩批隔离，保证健康前序先落盘且瞬态故障保持可重试。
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
        List<IndexedEvent> decoded = new ArrayList<>(payloads.size());
        for (int i = 0; i < payloads.size(); i++) {
            byte[] payload = payloads.get(i);
            if (payload == null || payload.length == 0) {
                continue;
            }
            try {
                decoded.add(new IndexedEvent(i, parseEvent(payload)));
            } catch (RuntimeException exception) {
                // 先将已成功解码的前序事件落盘（含冲突缩批隔离），再抛精准索引异常，防止提前提交未持久化前序 offset。
                if (!decoded.isEmpty()) {
                    persistWithConflictIsolation(decoded);
                }
                throw BatchMessageProcessingException.nonRetryable(i, exception.getMessage(), exception);
            }
        }
        if (!decoded.isEmpty()) {
            long persistStart = ImMetrics.startTimer();
            persistWithConflictIsolation(decoded);
            ImMetrics.messageStageLatency(OpsConstants.STAGE_HISTORY_PERSIST, System.nanoTime() - persistStart);
        }
    }

    public void onMessage(byte[] payload) {
        long persistStart = ImMetrics.startTimer();
        persistenceService.persist(parseEvent(payload));
        ImMetrics.messageStageLatency(OpsConstants.STAGE_HISTORY_PERSIST, System.nanoTime() - persistStart);
    }

    private void persistWithConflictIsolation(List<IndexedEvent> decoded) {
        List<HistoryEvent> events = new ArrayList<>(decoded.size());
        for (IndexedEvent item : decoded) {
            events.add(item.event());
        }
        try {
            persistenceService.persistBatch(events);
        } catch (HistoryIdentityConflictException batchConflict) {
            // 整批事务已回滚；按原始位置顺序逐条幂等落盘，完成所有健康前序后精准隔离首个确定性冲突事件。
            for (IndexedEvent item : decoded) {
                try {
                    persistenceService.persist(item.event());
                } catch (HistoryIdentityConflictException singleConflict) {
                    throw BatchMessageProcessingException.nonRetryable(
                            item.originalIndex(), singleConflict.getMessage(), singleConflict);
                }
            }
            // 极端并发下整批冲突若逐条重放全部收敛，说明已与权威库状态一致，允许正常提交。
        }
    }

    private HistoryEvent parseEvent(byte[] payload) {
        try {
            return ProtoHistoryEventMapper.parse(payload);
        } catch (Exception e) {
            throw new IllegalArgumentException("failed to parse history event payload", e);
        }
    }

    private record IndexedEvent(int originalIndex, HistoryEvent event) {
    }
}
