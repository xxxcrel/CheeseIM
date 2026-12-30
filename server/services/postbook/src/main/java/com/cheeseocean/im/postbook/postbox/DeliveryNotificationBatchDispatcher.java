package com.cheeseocean.im.postbook.postbox;

import com.cheeseocean.im.common.api.dispatch.ControlNotificationDispatcher;
import com.cheeseocean.im.common.api.dto.dispatch.ControlNotificationReq;
import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.protocol.ServerEnvelope;
import com.cheeseocean.im.common.core.concurrent.ShardedAsyncBatchWriter;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * 单聊送达回执（{@code CHAT_DELIVERY}）的微批合并与尽力在线派发器。
 *
 * <p>同一 {@code (recipientUserId, deviceId, conversationId)} 在微批窗口内仅保留最大单调
 * {@code deliveredSeq} 高水位，合并后经 {@link ControlNotificationDispatcher#dispatchBatch}
 * 尽力在线推送给发件人；权威送达水位由 Redis {@code uc:s:<userId>:<conversationId>} 的 {@code d} 字段与
 * {@code im_user_conversation_sync_point.delivered_seq} 保存，不再写入控制事件持久化 outbox，
 * 离线发件人通过会话同步收敛最新送达状态。</p>
 *
 * @author xxxcrel
 */
@Component
public class DeliveryNotificationBatchDispatcher {

    private static final Logger log = CommonLoggers.POSTBOOK;
    private static final int DRAIN_BATCH_SIZE = 200;
    private static final long BATCH_LINGER_MS = 50L;

    record PendingNotification(
            String conversationId,
            String recipientUserId,
            String deviceId,
            String senderUserId,
            long deliveredSeq,
            long updatedAt,
            ControlNotificationDispatcher dispatcher) {
    }

    private final ShardedAsyncBatchWriter<String, PendingNotification> writer;

    @Autowired
    public DeliveryNotificationBatchDispatcher(
            @Value("${cheeseim.delivery-state.notify-workers:8}") int workerCount,
            @Value("${cheeseim.delivery-state.notify-queue-capacity:50000}") int queueCapacityPerWorker) {
        this(Math.max(1, workerCount), Math.max(1, queueCapacityPerWorker), true);
    }

    DeliveryNotificationBatchDispatcher(
            int workerCount,
            int queueCapacityPerWorker,
            boolean startWorkers) {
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
            ControlNotificationDispatcher dispatcher) {
        if (dispatcher == null) {
            return;
        }
        // 按 senderUserId|conversationId 分片，兼顾同会话合并与打散大 V/系统号发件人单队列热点。
        String shardKey = senderUserId + "|" + conversationId;
        writer.enqueue(shardKey, new PendingNotification(
                conversationId, recipientUserId, deviceId, senderUserId,
                deliveredSeq, updatedAt, dispatcher));
    }

    @PreDestroy
    public void shutdown() {
        writer.shutdown();
    }

    void processBatch(List<PendingNotification> batch) {
        if (batch == null || batch.isEmpty()) {
            return;
        }
        Map<ControlNotificationDispatcher, List<ControlNotificationReq>> grouped = new IdentityHashMap<>();
        for (PendingNotification item : batch) {
            ControlNotificationDispatcher dispatcher = item.dispatcher();
            if (dispatcher == null) {
                continue;
            }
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
            ControlNotificationReq request = new ControlNotificationReq();
            request.setUserId(item.senderUserId());
            request.setDeliveryId(eventId);
            request.setEnvelope(ServerEnvelope.of(CommandType.CHAT_DELIVERY, eventId, body));
            grouped.computeIfAbsent(dispatcher, ignored -> new ArrayList<>()).add(request);
        }
        for (Map.Entry<ControlNotificationDispatcher, List<ControlNotificationReq>> entry : grouped.entrySet()) {
            ControlNotificationDispatcher dispatcher = entry.getKey();
            List<ControlNotificationReq> requests = entry.getValue();
            if (requests.isEmpty()) {
                continue;
            }
            if (requests.size() == 1) {
                ControlNotificationReq single = requests.get(0);
                try {
                    boolean accepted = dispatcher.dispatch(single);
                    if (!accepted) {
                        log.debug("event=delivery_control_dispatch_skipped deliveryId={} userId={}",
                                single.getDeliveryId(), single.getUserId());
                    }
                } catch (RuntimeException exception) {
                    log.warn("event=delivery_control_dispatch_failed deliveryId={} userId={}",
                            single.getDeliveryId(), single.getUserId(),
                            SafeLogSanitizer.sanitizeThrowable(exception));
                }
                continue;
            }
            try {
                List<Boolean> results = dispatcher.dispatchBatch(requests);
                if (results != null && log.isDebugEnabled()) {
                    long rejectedCount = results.stream().filter(r -> !Boolean.TRUE.equals(r)).count();
                    if (rejectedCount > 0) {
                        log.debug("event=delivery_control_batch_partial_offline batchSize={} offlineCount={}",
                                requests.size(), rejectedCount);
                    }
                }
            } catch (RuntimeException exception) {
                // 在线回执为尽力投递，异常仅记日志不抛错重试，避免阻塞微批队列；离线发件人由同步收敛水位。
                log.warn("event=delivery_control_batch_dispatch_failed batchSize={}",
                        requests.size(), SafeLogSanitizer.sanitizeThrowable(exception));
            }
        }
    }

    private void processSingle(PendingNotification item) {
        processBatch(List.of(item));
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
}
