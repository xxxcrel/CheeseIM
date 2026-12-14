package com.cheeseocean.im.business.service.conversation;

import com.cheeseocean.im.common.api.business.domain.ConversationControlEvent;
import com.cheeseocean.im.common.api.dto.dispatch.ControlNotificationReq;
import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.enums.ControlEventDeliveryStateEnum;
import com.cheeseocean.im.common.api.enums.ControlEventTypeEnum;
import com.cheeseocean.im.common.api.enums.ConversationVersionOperation;
import com.cheeseocean.im.common.api.protocol.ServerEnvelope;
import com.cheeseocean.im.common.api.rpc.ControlNotificationDispatcher;
import com.cheeseocean.im.common.core.business.repository.ConversationControlEventRepository;
import com.cheeseocean.im.common.core.business.repository.ConversationVersionLogRepository;
import com.cheeseocean.im.common.core.concurrent.ShardedAsyncBatchWriter;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.apache.dubbo.config.annotation.DubboReference;
import org.slf4j.Logger;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 已读状态版本日志与控制事件 outbox 异步合批落盘器。
 *
 * <p>按 {@code (readerUserId, conversationId)} 合并高频连续已读 ACK，仅保留最高 {@code readSeq}；
 * 批内逐条隔离 DB 写入故障避免连坐重放，并将整批待发在线通知合并为单次
 * {@link ControlNotificationDispatcher#dispatchBatch} RPC。</p>
 */
@Component
public class ReadStateAsyncEventWriter {

    private static final Logger log = CommonLoggers.POSTMASTER;
    private static final long CONTROL_EVENT_TTL_MILLIS = 7L * 24 * 60 * 60 * 1000;
    private static final int MAX_PARTIAL_REQUEUE_ATTEMPTS = 3;

    private final ConversationVersionLogRepository versionLogRepository;
    private final ConversationControlEventRepository controlEventRepository;
    private final ControlEventDeliveredBatchWriter deliveredBatchWriter;
    private final ObjectMapper objectMapper;
    private final ShardedAsyncBatchWriter<String, ReadEventTask> writer;

    @DubboReference(check = false, retries = 0)
    private ControlNotificationDispatcher controlNotificationDispatcher;

    @Autowired
    public ReadStateAsyncEventWriter(
            ConversationVersionLogRepository versionLogRepository,
            ConversationControlEventRepository controlEventRepository,
            ObjectProvider<ControlEventDeliveredBatchWriter> deliveredBatchWriterProvider,
            ObjectMapper objectMapper,
            @Value("${cheeseim.business.read-event-writer.workers:4}") int workers,
            @Value("${cheeseim.business.read-event-writer.queue-capacity-per-worker:4096}") int queueCapacityPerWorker,
            @Value("${cheeseim.business.read-event-writer.batch-size:64}") int batchSize) {
        this.versionLogRepository = versionLogRepository;
        this.controlEventRepository = controlEventRepository;
        this.deliveredBatchWriter = deliveredBatchWriterProvider == null
                ? null
                : deliveredBatchWriterProvider.getIfAvailable();
        this.objectMapper = objectMapper;
        this.writer = new ShardedAsyncBatchWriter<>(
                "read_state_event_writer",
                "read-state-event-writer-",
                log,
                workers,
                queueCapacityPerWorker,
                batchSize,
                true,
                task -> task.readerUserId() + "|" + task.conversationId(),
                (existing, incoming) -> incoming.readSeq() >= existing.readSeq() ? incoming : existing,
                this::flushBatch,
                this::flushSingle);
    }

    public void enqueue(
            String readerUserId,
            String conversationId,
            long readSeq,
            String readEventId,
            List<String> targetUserIds) {
        if (readerUserId == null || readerUserId.isBlank()
                || conversationId == null || conversationId.isBlank()
                || readSeq <= 0L) {
            return;
        }
        writer.enqueue(
                readerUserId,
                new ReadEventTask(readerUserId, conversationId, readSeq, readEventId, targetUserIds, 0));
    }

    private void flushBatch(List<ReadEventTask> tasks) {
        if (tasks == null || tasks.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        List<PendingBatchEvent> pendingDispatches = new ArrayList<>(tasks.size());
        List<ControlNotificationReq> allRequests = new ArrayList<>(tasks.size() * 2);
        List<ReadEventTask> failedTasks = new ArrayList<>();
        RuntimeException lastDbFailure = null;
        int succeededCount = 0;

        for (ReadEventTask task : tasks) {
            try {
                if (versionLogRepository != null) {
                    versionLogRepository.appendIdempotent(
                            task.readerUserId(),
                            task.conversationId(),
                            ConversationVersionOperation.READ_STATE_UPDATED,
                            task.readEventId());
                }
                Map<String, Object> body = Map.of(
                        "conversationId", task.conversationId(),
                        "readerId", task.readerUserId(),
                        "readSeq", task.readSeq(),
                        "updatedAt", now);
                List<ConversationControlEvent> events = appendOutbox(task, body, now + CONTROL_EVENT_TTL_MILLIS);
                succeededCount++;
                if (controlNotificationDispatcher == null) {
                    continue;
                }
                if (events.isEmpty()) {
                    collectRequests(allRequests, task.targetUserIds(), task.readEventId(), body);
                } else {
                    for (ConversationControlEvent event : events) {
                        if (event.getDeliveryState() == ControlEventDeliveryStateEnum.DELIVERED) {
                            continue;
                        }
                        int startIdx = allRequests.size();
                        collectRequests(allRequests, event.getTargetUserIds(), event.getEventId(), body);
                        int endIdx = allRequests.size();
                        if (endIdx > startIdx) {
                            pendingDispatches.add(new PendingBatchEvent(event.getEventId(), startIdx, endIdx));
                        }
                    }
                }
            } catch (RuntimeException ex) {
                lastDbFailure = ex;
                failedTasks.add(task);
                log.warn("异步已读事件落库失败，单条隔离不阻塞同批其余用户: userId={}, conversationId={}, readSeq={}, attempt={}",
                        task.readerUserId(), task.conversationId(), task.readSeq(), task.retryAttempt(), ex);
            }
        }

        if (controlNotificationDispatcher != null && !allRequests.isEmpty()) {
            try {
                List<Boolean> results = controlNotificationDispatcher.dispatchBatch(allRequests);
                for (PendingBatchEvent pending : pendingDispatches) {
                    boolean allAccepted = true;
                    for (int i = pending.startIdx(); i < pending.endIdx(); i++) {
                        if (results == null || i >= results.size() || !Boolean.TRUE.equals(results.get(i))) {
                            allAccepted = false;
                            break;
                        }
                    }
                    if (allAccepted) {
                        markDeliveredSafely(pending.eventId());
                    }
                }
            } catch (RuntimeException ex) {
                // 在线派发失败保留 outbox PENDING，由 ControlEventDeliveryScheduler 补偿，不触发 DB 重放。
                log.debug("异步已读批量在线通知派发失败，交由补偿调度器收口: batchRequests={}", allRequests.size(), ex);
            }
        }

        // 整批失败抛出触发 writer 退避重试；部分失败时仅重投失败子集，避免静默丢失版本日志或控制事件。
        if (succeededCount == 0 && lastDbFailure != null) {
            throw lastDbFailure;
        }
        for (ReadEventTask failed : failedTasks) {
            if (failed.retryAttempt() < MAX_PARTIAL_REQUEUE_ATTEMPTS) {
                writer.enqueue(
                        failed.readerUserId(),
                        new ReadEventTask(
                                failed.readerUserId(),
                                failed.conversationId(),
                                failed.readSeq(),
                                failed.readEventId(),
                                failed.targetUserIds(),
                                failed.retryAttempt() + 1));
            }
        }
    }

    private void flushSingle(ReadEventTask task) {
        flushBatch(List.of(task));
    }

    private List<ConversationControlEvent> appendOutbox(
            ReadEventTask task,
            Map<String, Object> body,
            long expiresAtMillis) {
        if (controlEventRepository == null || objectMapper == null) {
            return List.of();
        }
        try {
            ConversationControlEvent event = new ConversationControlEvent();
            event.setEventId(task.readEventId());
            event.setConversationId(task.conversationId());
            event.setType(ControlEventTypeEnum.READ_ADVANCED);
            event.setTargetUserIds(task.targetUserIds());
            event.setPayload(objectMapper.writeValueAsString(body));
            event.setExpiresAt(expiresAtMillis);
            List<ConversationControlEvent> events = controlEventRepository.appendPartitioned(event);
            return events == null ? List.of() : events;
        } catch (RuntimeException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize read control event", ex);
        }
    }

    private static void collectRequests(
            List<ControlNotificationReq> out,
            List<String> targetUserIds,
            String eventId,
            Map<String, Object> body) {
        if (targetUserIds == null || targetUserIds.isEmpty()) {
            return;
        }
        ServerEnvelope envelope = ServerEnvelope.of(CommandType.CHAT_READ, eventId, body);
        for (String targetUserId : targetUserIds) {
            if (targetUserId == null || targetUserId.isBlank()) {
                continue;
            }
            ControlNotificationReq req = new ControlNotificationReq();
            req.setUserId(targetUserId);
            req.setDeliveryId(eventId + ":" + targetUserId);
            req.setEnvelope(envelope);
            out.add(req);
        }
    }

    private void markDeliveredSafely(String eventId) {
        try {
            if (deliveredBatchWriter != null) {
                deliveredBatchWriter.enqueue(eventId);
            } else if (controlEventRepository != null) {
                controlEventRepository.markDeliveredDirectly(eventId);
            }
        } catch (RuntimeException ignored) {
            // 标记失败保留 PENDING，由补偿调度器幂等收口。
        }
    }

    @PreDestroy
    public void shutdown() {
        writer.shutdown();
    }

    private record PendingBatchEvent(String eventId, int startIdx, int endIdx) {
    }

    private record ReadEventTask(
            String readerUserId,
            String conversationId,
            long readSeq,
            String readEventId,
            List<String> targetUserIds,
            int retryAttempt) {
    }
}
