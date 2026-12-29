package com.cheeseocean.im.postbook.service.conversation;

import com.cheeseocean.im.common.api.business.domain.ConversationControlEvent;
import com.cheeseocean.im.common.api.dto.dispatch.ControlNotificationReq;
import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.enums.ControlEventDeliveryStateEnum;
import com.cheeseocean.im.common.api.enums.ControlEventTypeEnum;
import com.cheeseocean.im.common.api.enums.ConversationVersionOperation;
import com.cheeseocean.im.common.api.protocol.ServerEnvelope;
import com.cheeseocean.im.common.api.dispatch.ControlNotificationDispatcher;
import com.cheeseocean.im.common.core.business.repository.ConversationControlEventRepository;
import com.cheeseocean.im.common.core.business.repository.ConversationVersionLogRepository;
import com.cheeseocean.im.common.core.concurrent.ShardedAsyncBatchWriter;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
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

    private static final Logger log = CommonLoggers.POSTBOOK;
    /** 在线已读控制事件仅保留 7 天用于短时在线补偿；长离线设备重连通过 read-snapshots / version-log 补齐。 */
    static final long CONTROL_EVENT_TTL_MILLIS = 7L * 24 * 60 * 60 * 1000;
    private static final int MAX_PARTIAL_REQUEUE_ATTEMPTS = 3;
    private static final int MAX_BATCH_TARGETS_PER_EVENT = 200;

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

    private ReadStateAsyncEventWriter(
            ConversationVersionLogRepository versionLogRepository,
            ConversationControlEventRepository controlEventRepository,
            ControlEventDeliveredBatchWriter deliveredBatchWriter,
            ObjectMapper objectMapper,
            ControlNotificationDispatcher controlNotificationDispatcher,
            ShardedAsyncBatchWriter<String, ReadEventTask> writer) {
        this.versionLogRepository = versionLogRepository;
        this.controlEventRepository = controlEventRepository;
        this.deliveredBatchWriter = deliveredBatchWriter;
        this.objectMapper = objectMapper;
        this.controlNotificationDispatcher = controlNotificationDispatcher;
        this.writer = writer;
    }

    /** 构造无后台线程的同步实例，供单测复用同一套已读事件组装与发布契约。 */
    static ReadStateAsyncEventWriter directForTest(
            ConversationVersionLogRepository versionLogRepository,
            ConversationControlEventRepository controlEventRepository,
            ControlEventDeliveredBatchWriter deliveredBatchWriter,
            ObjectMapper objectMapper,
            ControlNotificationDispatcher controlNotificationDispatcher) {
        return new ReadStateAsyncEventWriter(
                versionLogRepository,
                controlEventRepository,
                deliveredBatchWriter,
                objectMapper,
                controlNotificationDispatcher,
                null);
    }

    /** 构造不启动后台线程的批量缓冲实例，供单测确定性验证批量版本日志与 outbox 写入。 */
    static ReadStateAsyncEventWriter batchedForTest(
            ConversationVersionLogRepository versionLogRepository,
            ConversationControlEventRepository controlEventRepository,
            ControlEventDeliveredBatchWriter deliveredBatchWriter,
            ObjectMapper objectMapper,
            ControlNotificationDispatcher controlNotificationDispatcher,
            int workers,
            int queueCapacityPerWorker,
            int batchSize) {
        ReadStateAsyncEventWriter[] holder = new ReadStateAsyncEventWriter[1];
        ShardedAsyncBatchWriter<String, ReadEventTask> testWriter = new ShardedAsyncBatchWriter<>(
                "read_state_event_writer_test",
                "read-state-event-writer-test-",
                log,
                workers,
                queueCapacityPerWorker,
                batchSize,
                false,
                task -> task.readerUserId() + "|" + task.conversationId(),
                (existing, incoming) -> incoming.readSeq() >= existing.readSeq() ? incoming : existing,
                tasks -> holder[0].flushBatch(tasks),
                task -> holder[0].flushSingle(task));
        holder[0] = new ReadStateAsyncEventWriter(
                versionLogRepository,
                controlEventRepository,
                deliveredBatchWriter,
                objectMapper,
                controlNotificationDispatcher,
                testWriter);
        return holder[0];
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
        if (writer == null) {
            publishSync(
                    versionLogRepository,
                    controlEventRepository,
                    deliveredBatchWriter,
                    objectMapper,
                    controlNotificationDispatcher,
                    readerUserId,
                    conversationId,
                    readSeq,
                    readEventId,
                    targetUserIds);
            return;
        }
        writer.enqueue(
                readerUserId,
                new ReadEventTask(readerUserId, conversationId, readSeq, readEventId, targetUserIds, 0));
    }

    private void flushBatch(List<ReadEventTask> tasks) {
        flushBatchInternal(tasks, true);
    }

    private void flushBatchInternal(List<ReadEventTask> tasks, boolean allowRequeue) {
        if (tasks == null || tasks.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        long expiresAt = now + CONTROL_EVENT_TTL_MILLIS;
        List<PendingBatchEvent> pendingDispatches = new ArrayList<>(tasks.size());
        List<ControlNotificationReq> allRequests = new ArrayList<>(tasks.size() * 2);
        List<ReadEventTask> failedTasks = new ArrayList<>();
        RuntimeException lastDbFailure = null;
        int succeededCount = 0;

        // 1. 多条合批时先尝试单事务批量幂等落盘版本日志，失败后降级逐条隔离以免毒记录连坐健康任务。
        boolean versionLogPersistedInBatch = false;
        if (versionLogRepository != null && tasks.size() > 1) {
            List<ConversationVersionLogRepository.VersionLogEntry> versionEntries = new ArrayList<>(tasks.size());
            for (ReadEventTask task : tasks) {
                versionEntries.add(new ConversationVersionLogRepository.VersionLogEntry(
                        task.readerUserId(),
                        task.conversationId(),
                        ConversationVersionOperation.READ_STATE_UPDATED,
                        task.readEventId()));
            }
            try {
                versionLogRepository.appendBatch(versionEntries);
                versionLogPersistedInBatch = true;
            } catch (RuntimeException ex) {
                log.warn("event=read_version_log_batch_persist_failed batchSize={}",
                        tasks.size(), SafeLogSanitizer.sanitizeThrowable(ex));
            }
        }

        // 2. 优先尝试将本批小目标（<=200）已读控制事件合并为单次 appendBatch 事务，削减高并发已读回执的 DB 事务往返。
        List<PreparedReadEvent> batchOutboxCandidates = new ArrayList<>(tasks.size());
        List<PreparedReadEvent> singleOutboxTasks = new ArrayList<>();
        for (ReadEventTask task : tasks) {
            try {
                if (versionLogRepository != null && !versionLogPersistedInBatch) {
                    versionLogRepository.appendIdempotent(
                            task.readerUserId(),
                            task.conversationId(),
                            ConversationVersionOperation.READ_STATE_UPDATED,
                            task.readEventId());
                }
                Map<String, Object> body = buildBody(task.conversationId(), task.readerUserId(), task.readSeq(), now);
                if (controlEventRepository == null || objectMapper == null) {
                    succeededCount++;
                    if (controlNotificationDispatcher != null) {
                        collectRequests(allRequests, task.targetUserIds(), task.readEventId(), body);
                    }
                    continue;
                }
                ConversationControlEvent outbox = buildOutboxEvent(task, body, expiresAt);
                PreparedReadEvent prepared = new PreparedReadEvent(task, body, outbox);
                if (tasks.size() > 1
                        && (task.targetUserIds() == null || task.targetUserIds().size() <= MAX_BATCH_TARGETS_PER_EVENT)) {
                    batchOutboxCandidates.add(prepared);
                } else {
                    singleOutboxTasks.add(prepared);
                }
            } catch (RuntimeException ex) {
                lastDbFailure = ex;
                failedTasks.add(task);
                log.warn("event=read_version_log_persist_failed userId={} conversationId={} readSeq={} attempt={}",
                        task.readerUserId(), task.conversationId(), task.readSeq(), task.retryAttempt(),
                        SafeLogSanitizer.sanitizeThrowable(ex));
            }
        }

        if (!batchOutboxCandidates.isEmpty()) {
            try {
                List<ConversationControlEvent> toInsert = new ArrayList<>(batchOutboxCandidates.size());
                for (PreparedReadEvent prepared : batchOutboxCandidates) {
                    toInsert.add(prepared.outbox());
                }
                List<ConversationControlEvent> saved = controlEventRepository.appendBatch(toInsert);
                for (int i = 0; i < batchOutboxCandidates.size(); i++) {
                    PreparedReadEvent prepared = batchOutboxCandidates.get(i);
                    ConversationControlEvent persisted = saved != null && i < saved.size() ? saved.get(i) : null;
                    succeededCount++;
                    enqueueDispatches(
                            prepared.task(),
                            prepared.body(),
                            persisted == null ? List.of() : List.of(persisted),
                            allRequests,
                            pendingDispatches);
                }
            } catch (RuntimeException batchEx) {
                // 批量 outbox 写入失败时回退逐条隔离写入，保证不连坐健康用户。
                singleOutboxTasks.addAll(batchOutboxCandidates);
            }
        }

        for (PreparedReadEvent prepared : singleOutboxTasks) {
            ReadEventTask task = prepared.task();
            try {
                List<ConversationControlEvent> events = controlEventRepository.appendPartitioned(prepared.outbox());
                succeededCount++;
                enqueueDispatches(
                        task,
                        prepared.body(),
                        events == null ? List.of() : events,
                        allRequests,
                        pendingDispatches);
            } catch (RuntimeException ex) {
                lastDbFailure = ex;
                failedTasks.add(task);
                log.warn("event=read_control_event_persist_failed userId={} conversationId={} readSeq={} attempt={}",
                        task.readerUserId(), task.conversationId(), task.readSeq(), task.retryAttempt(),
                        SafeLogSanitizer.sanitizeThrowable(ex));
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
                log.debug("event=read_control_batch_dispatch_failed batchRequests={}",
                        allRequests.size(), SafeLogSanitizer.sanitizeThrowable(ex));
            }
        }

        // 整批失败抛出触发 writer 退避重试；部分失败时仅在非同步回退路径重投失败子集，防止 worker 线程递归自调用。
        if (succeededCount == 0 && lastDbFailure != null) {
            throw lastDbFailure;
        }
        if (allowRequeue) {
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
    }

    void flushBatchForTest(List<ReadEventTask> tasks, boolean allowRequeue) {
        flushBatchInternal(tasks, allowRequeue);
    }

    int queuedCountForTest() {
        return writer == null ? 0 : (int) writer.totalQueuedCount();
    }

    private void flushSingle(ReadEventTask task) {
        flushBatchInternal(List.of(task), false);
    }

    private void enqueueDispatches(
            ReadEventTask task,
            Map<String, Object> body,
            List<ConversationControlEvent> events,
            List<ControlNotificationReq> allRequests,
            List<PendingBatchEvent> pendingDispatches) {
        if (controlNotificationDispatcher == null) {
            return;
        }
        if (events.isEmpty()) {
            collectRequests(allRequests, task.targetUserIds(), task.readEventId(), body);
            return;
        }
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

    private ConversationControlEvent buildOutboxEvent(
            ReadEventTask task,
            Map<String, Object> body,
            long expiresAtMillis) {
        try {
            ConversationControlEvent event = new ConversationControlEvent();
            event.setEventId(task.readEventId());
            event.setConversationId(task.conversationId());
            event.setType(ControlEventTypeEnum.READ_ADVANCED);
            event.setTargetUserIds(task.targetUserIds());
            event.setPayload(objectMapper.writeValueAsString(body));
            event.setExpiresAt(expiresAtMillis);
            return event;
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize read control event", ex);
        }
    }

    private record PreparedReadEvent(
            ReadEventTask task,
            Map<String, Object> body,
            ConversationControlEvent outbox) {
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

    static String buildReadEventId(String readerUserId, String conversationId, long readSeq) {
        return "read:" + readerUserId + ":" + conversationId + ":" + readSeq;
    }

    static Map<String, Object> buildBody(
            String conversationId,
            String readerUserId,
            long readSeq,
            long updatedAt) {
        return Map.of(
                "conversationId", conversationId,
                "readerId", readerUserId,
                "readSeq", readSeq,
                "updatedAt", updatedAt);
    }

    static void publishSync(
            ConversationVersionLogRepository versionLogRepository,
            ConversationControlEventRepository controlEventRepository,
            ControlEventDeliveredBatchWriter deliveredBatchWriter,
            ObjectMapper objectMapper,
            ControlNotificationDispatcher dispatcher,
            String readerUserId,
            String conversationId,
            long readSeq,
            String readEventId,
            List<String> targetUserIds) {
        if (versionLogRepository != null) {
            versionLogRepository.appendIdempotent(
                    readerUserId, conversationId, ConversationVersionOperation.READ_STATE_UPDATED, readEventId);
        }
        long now = System.currentTimeMillis();
        Map<String, Object> body = buildBody(conversationId, readerUserId, readSeq, now);
        ConversationControlEventPublisher.publish(
                controlEventRepository,
                objectMapper,
                dispatcher,
                conversationId,
                readEventId,
                ControlEventTypeEnum.READ_ADVANCED,
                CommandType.CHAT_READ,
                targetUserIds,
                body,
                now + CONTROL_EVENT_TTL_MILLIS,
                true,
                deliveredBatchWriter != null ? deliveredBatchWriter::enqueue : null);
    }

    @PreDestroy
    public void shutdown() {
        if (writer != null) {
            writer.shutdown();
        }
    }

    private record PendingBatchEvent(String eventId, int startIdx, int endIdx) {
    }

    record ReadEventTask(
            String readerUserId,
            String conversationId,
            long readSeq,
            String readEventId,
            List<String> targetUserIds,
            int retryAttempt) {
    }
}
