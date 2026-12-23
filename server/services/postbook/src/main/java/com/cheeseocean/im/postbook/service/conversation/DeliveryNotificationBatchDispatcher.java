package com.cheeseocean.im.postbook.service.conversation;

import com.cheeseocean.im.common.api.business.domain.ConversationControlEvent;
import com.cheeseocean.im.common.api.dto.dispatch.ControlNotificationReq;
import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.enums.ControlEventDeliveryStateEnum;
import com.cheeseocean.im.common.api.enums.ControlEventTypeEnum;
import com.cheeseocean.im.common.api.protocol.ServerEnvelope;
import com.cheeseocean.im.common.api.dispatch.ControlNotificationDispatcher;
import com.cheeseocean.im.common.core.business.repository.ConversationControlEventRepository;
import com.cheeseocean.im.common.core.concurrent.ShardedAsyncBatchWriter;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 单聊送达回执（{@code DELIVERY_ADVANCED}）的微批合并与批写派发器。
 *
 * <p>同一 {@code (recipientUserId, deviceId, conversationId)} 在微批窗口内仅保留最大单调
 * {@code deliveredSeq} 高水位，并通过 {@link ConversationControlEventRepository#appendBatch}
 * 合并单次批量写入，再触发在线派发与批量 {@code DELIVERED} 标记。</p>
 *
 * @author xxxcrel
 */
@Component
public class DeliveryNotificationBatchDispatcher {

    private static final Logger log = CommonLoggers.POSTBOOK;
    /** 送达回执控制事件默认保留 7 天，避免长保留引发 outbox 集合无限膨胀。 */
    static final long DEFAULT_CONTROL_EVENT_TTL_DAYS = 7L;
    private static final long MILLIS_PER_DAY = 24L * 60 * 60 * 1000;
    private static final int DEFAULT_WORKERS = 8;
    private static final int DEFAULT_QUEUE_CAPACITY = 50_000;
    private static final int DRAIN_BATCH_SIZE = 200;
    private static final long BATCH_LINGER_MS = 15L;

    record PendingNotification(
            String conversationId,
            String recipientUserId,
            String deviceId,
            String senderUserId,
            long deliveredSeq,
            long updatedAt,
            long expiresAt,
            ControlNotificationDispatcher dispatcher) {
    }

    private final ConversationControlEventRepository controlEventRepository;
    private final ControlEventDeliveredBatchWriter deliveredBatchWriter;
    private final ObjectMapper objectMapper;
    private final ShardedAsyncBatchWriter<String, PendingNotification> writer;

    @Autowired
    public DeliveryNotificationBatchDispatcher(
            ConversationControlEventRepository controlEventRepository,
            ControlEventDeliveredBatchWriter deliveredBatchWriter,
            ObjectMapper objectMapper,
            @Value("${cheeseim.delivery-state.notify-workers:8}") int workerCount,
            @Value("${cheeseim.delivery-state.notify-queue-capacity:50000}") int queueCapacityPerWorker) {
        this(controlEventRepository, deliveredBatchWriter, objectMapper,
                Math.max(1, workerCount), Math.max(1, queueCapacityPerWorker), true);
    }

    DeliveryNotificationBatchDispatcher(
            ConversationControlEventRepository controlEventRepository,
            ControlEventDeliveredBatchWriter deliveredBatchWriter,
            ObjectMapper objectMapper,
            int workerCount,
            int queueCapacityPerWorker,
            boolean startWorkers) {
        this.controlEventRepository = controlEventRepository;
        this.deliveredBatchWriter = deliveredBatchWriter;
        this.objectMapper = objectMapper;
        this.writer = new ShardedAsyncBatchWriter<>(
                "delivery_notify",
                "delivery-notify-batch-",
                log,
                workerCount,
                queueCapacityPerWorker,
                DRAIN_BATCH_SIZE,
                BATCH_LINGER_MS,
                startWorkers,
                item -> item.recipientUserId() + '\0' + item.deviceId() + '\0' + item.conversationId(),
                (left, right) -> right.deliveredSeq() >= left.deliveredSeq() ? right : left,
                this::processBatch,
                this::processSingle);
    }

    public void enqueue(
            String conversationId,
            String recipientUserId,
            String deviceId,
            String senderUserId,
            long deliveredSeq,
            long updatedAt,
            long expiresAt,
            ControlNotificationDispatcher dispatcher) {
        // 按 senderUserId|conversationId 分片，兼顾同会话合并与打散大 V/系统号发件人单队列热点。
        String shardKey = senderUserId + "|" + conversationId;
        writer.enqueue(shardKey, new PendingNotification(
                conversationId, recipientUserId, deviceId, senderUserId,
                deliveredSeq, updatedAt, expiresAt, dispatcher));
    }

    @PreDestroy
    public void shutdown() {
        writer.shutdown();
    }

    void processBatch(List<PendingNotification> batch) {
        if (batch == null || batch.isEmpty()) {
            return;
        }
        List<ConversationControlEvent> toInsert = new ArrayList<>(batch.size());
        Map<String, DispatchEntry> dispatchByEventId = new LinkedHashMap<>(batch.size());
        for (PendingNotification item : batch) {
            Map<String, Object> body = buildBody(
                    item.conversationId(),
                    item.recipientUserId(),
                    item.deviceId(),
                    item.deliveredSeq(),
                    item.updatedAt());
            String eventId = buildEventId(
                    item.recipientUserId(),
                    item.deviceId(),
                    item.conversationId(),
                    item.deliveredSeq());
            try {
                ConversationControlEvent event = new ConversationControlEvent();
                event.setEventId(eventId);
                event.setConversationId(item.conversationId());
                event.setType(ControlEventTypeEnum.DELIVERY_ADVANCED);
                event.setTargetUserIds(List.of(item.senderUserId()));
                event.setPayload(objectMapper.writeValueAsString(body));
                event.setExpiresAt(item.expiresAt());
                toInsert.add(event);
                dispatchByEventId.put(eventId, new DispatchEntry(item, body));
            } catch (Exception exception) {
                log.warn("event=delivery_control_event_serialize_failed eventId={}",
                        eventId, SafeLogSanitizer.sanitizeThrowable(exception));
            }
        }
        List<ConversationControlEvent> persisted = List.of();
        if (controlEventRepository != null && !toInsert.isEmpty()) {
            // 写 outbox 失败必须抛出由 ShardedAsyncBatchWriter 退避重试，避免吞错导致离线发件人永久丢失送达回执。
            persisted = controlEventRepository.appendBatch(toInsert);
        }
        if (controlEventRepository == null) {
            List<PendingDispatchItem> fallbackItems = new ArrayList<>(dispatchByEventId.size());
            for (Map.Entry<String, DispatchEntry> entry : dispatchByEventId.entrySet()) {
                fallbackItems.add(new PendingDispatchItem(entry.getKey(), entry.getValue().item(), entry.getValue().body(), false));
            }
            dispatchOnlineBatch(fallbackItems);
            return;
        }
        if (persisted == null || persisted.isEmpty()) {
            return;
        }
        List<PendingDispatchItem> pendingDispatches = new ArrayList<>(persisted.size());
        for (ConversationControlEvent event : persisted) {
            if (event.getDeliveryState() == ControlEventDeliveryStateEnum.DELIVERED) {
                continue;
            }
            DispatchEntry entry = dispatchByEventId.get(event.getEventId());
            if (entry == null) {
                continue;
            }
            pendingDispatches.add(new PendingDispatchItem(event.getEventId(), entry.item(), entry.body(), true));
        }
        dispatchOnlineBatch(pendingDispatches);
    }

    private void processSingle(PendingNotification item) {
        processBatch(List.of(item));
    }

    private void dispatchOnlineBatch(List<PendingDispatchItem> items) {
        if (items.isEmpty()) {
            return;
        }
        Map<ControlNotificationDispatcher, List<PendingDispatchItem>> grouped = new IdentityHashMap<>();
        for (PendingDispatchItem item : items) {
            ControlNotificationDispatcher dispatcher = item.notification().dispatcher();
            if (dispatcher == null) {
                continue;
            }
            grouped.computeIfAbsent(dispatcher, ignored -> new ArrayList<>()).add(item);
        }
        for (Map.Entry<ControlNotificationDispatcher, List<PendingDispatchItem>> group : grouped.entrySet()) {
            ControlNotificationDispatcher dispatcher = group.getKey();
            List<PendingDispatchItem> groupItems = group.getValue();
            List<ControlNotificationReq> requests = new ArrayList<>(groupItems.size());
            for (PendingDispatchItem item : groupItems) {
                ControlNotificationReq request = new ControlNotificationReq();
                request.setUserId(item.notification().senderUserId());
                request.setDeliveryId(item.eventId());
                request.setEnvelope(ServerEnvelope.of(CommandType.CHAT_DELIVERY, item.eventId(), item.body()));
                requests.add(request);
            }
            List<Boolean> results = null;
            if (requests.size() > 1) {
                try {
                    List<Boolean> batchResults = dispatcher.dispatchBatch(requests);
                    if (batchResults != null && batchResults.size() == requests.size()) {
                        results = batchResults;
                    }
                } catch (RuntimeException exception) {
                    // 批量 RPC 异常时快速放弃本批在线直推（保留 PENDING 由补偿调度器收口），绝不退化为 200 次串行 RPC 挂起工作线程。
                    log.warn("event=delivery_control_batch_dispatch_failed batchSize={}",
                            requests.size(), SafeLogSanitizer.sanitizeThrowable(exception));
                    continue;
                }
            }
            for (int i = 0; i < groupItems.size(); i++) {
                boolean accepted;
                if (results != null) {
                    accepted = Boolean.TRUE.equals(results.get(i));
                } else {
                    try {
                        accepted = dispatcher.dispatch(requests.get(i));
                    } catch (RuntimeException ignored) {
                        accepted = false;
                    }
                }
                PendingDispatchItem item = groupItems.get(i);
                if (accepted && item.markDelivered()) {
                    try {
                        if (deliveredBatchWriter != null) {
                            deliveredBatchWriter.enqueue(item.eventId());
                        } else if (controlEventRepository != null) {
                            controlEventRepository.markDeliveredDirectly(item.eventId());
                        }
                    } catch (RuntimeException ignored) {
                        // 标记失败保留 PENDING，由补偿调度器去重收口，不因回写池满触发整批重复推送。
                    }
                }
            }
        }
    }

    private record PendingDispatchItem(
            String eventId,
            PendingNotification notification,
            Map<String, Object> body,
            boolean markDelivered) {
    }

    static long controlEventTtlMillis(long controlEventTtlDays) {
        return Math.max(1L, controlEventTtlDays) * MILLIS_PER_DAY;
    }

    static Map<String, Object> buildBody(
            String conversationId,
            String recipientUserId,
            String deviceId,
            long deliveredSeq,
            long updatedAt) {
        return Map.of(
                "conversationId", conversationId,
                "recipientId", recipientUserId,
                "deviceId", deviceId,
                "deliveredSeq", deliveredSeq,
                "updatedAt", updatedAt);
    }

    static String buildEventId(
            String recipientUserId,
            String deviceId,
            String conversationId,
            long deliveredSeq) {
        return "delivery:" + recipientUserId + ":" + deviceId
                + ":" + conversationId + ":" + deliveredSeq;
    }

    private record DispatchEntry(PendingNotification item, Map<String, Object> body) {
    }
}
