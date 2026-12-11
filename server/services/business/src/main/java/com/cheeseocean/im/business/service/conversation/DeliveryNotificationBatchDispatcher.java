package com.cheeseocean.im.business.service.conversation;

import com.cheeseocean.im.common.api.business.domain.ConversationControlEvent;
import com.cheeseocean.im.common.api.dto.dispatch.ControlNotificationReq;
import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.enums.ControlEventDeliveryStateEnum;
import com.cheeseocean.im.common.api.enums.ControlEventTypeEnum;
import com.cheeseocean.im.common.api.protocol.ServerEnvelope;
import com.cheeseocean.im.common.api.rpc.ControlNotificationDispatcher;
import com.cheeseocean.im.common.core.business.repository.ConversationControlEventRepository;
import com.cheeseocean.im.common.core.concurrent.ShardedAsyncBatchWriter;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 单聊送达回执（{@code DELIVERY_ADVANCED}）的微批合并与批写派发器。
 *
 * <p>同一 {@code (recipientUserId, deviceId, conversationId)} 在微批窗口内仅保留最大单调
 * {@code deliveredSeq} 高水位，并通过 {@link ConversationControlEventRepository#appendBatch}
 * 合并单次 Mongo 无序批插，再触发在线派发与批量 {@code DELIVERED} 标记。</p>
 *
 * @author xxxcrel
 */
@Component
public class DeliveryNotificationBatchDispatcher {

    private static final Logger log = CommonLoggers.SOCIAL;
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
        writer.enqueue(senderUserId, new PendingNotification(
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
            Map<String, Object> body = buildBody(item);
            String eventId = stableEventId(item);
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
                log.warn("序列化送达控制事件失败，eventId={}", eventId, exception);
            }
        }
        List<ConversationControlEvent> persisted = List.of();
        if (controlEventRepository != null && !toInsert.isEmpty()) {
            try {
                persisted = controlEventRepository.appendBatch(toInsert);
            } catch (RuntimeException exception) {
                log.warn("批量写入送达控制事件失败，降级直推在线端，batchSize={}", toInsert.size(), exception);
            }
        }
        if (persisted == null || persisted.isEmpty()) {
            for (Map.Entry<String, DispatchEntry> entry : dispatchByEventId.entrySet()) {
                dispatchOnline(entry.getValue().item(), entry.getKey(), entry.getValue().body());
            }
            return;
        }
        for (ConversationControlEvent event : persisted) {
            if (event.getDeliveryState() == ControlEventDeliveryStateEnum.DELIVERED) {
                continue;
            }
            DispatchEntry entry = dispatchByEventId.get(event.getEventId());
            if (entry == null) {
                continue;
            }
            boolean accepted = dispatchOnline(entry.item(), event.getEventId(), entry.body());
            if (accepted) {
                if (deliveredBatchWriter != null) {
                    deliveredBatchWriter.enqueue(event.getEventId());
                } else if (controlEventRepository != null) {
                    try {
                        controlEventRepository.markDeliveredDirectly(event.getEventId());
                    } catch (RuntimeException ignored) {
                        // 标记失败保留 PENDING，由补偿调度器去重收口。
                    }
                }
            }
        }
    }

    private void processSingle(PendingNotification item) {
        processBatch(List.of(item));
    }

    private boolean dispatchOnline(PendingNotification item, String deliveryId, Map<String, Object> body) {
        ControlNotificationDispatcher dispatcher = item.dispatcher();
        if (dispatcher == null) {
            return false;
        }
        ControlNotificationReq request = new ControlNotificationReq();
        request.setUserId(item.senderUserId());
        request.setDeliveryId(deliveryId);
        request.setEnvelope(ServerEnvelope.of(CommandType.CHAT_DELIVERY, deliveryId, body));
        try {
            return dispatcher.dispatch(request);
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private static Map<String, Object> buildBody(PendingNotification item) {
        return Map.of(
                "conversationId", item.conversationId(),
                "recipientId", item.recipientUserId(),
                "deviceId", item.deviceId(),
                "deliveredSeq", item.deliveredSeq(),
                "updatedAt", item.updatedAt());
    }

    private static String stableEventId(PendingNotification item) {
        return "delivery:" + item.recipientUserId() + ":" + item.deviceId()
                + ":" + item.conversationId() + ":" + item.deliveredSeq();
    }

    private record DispatchEntry(PendingNotification item, Map<String, Object> body) {
    }
}
