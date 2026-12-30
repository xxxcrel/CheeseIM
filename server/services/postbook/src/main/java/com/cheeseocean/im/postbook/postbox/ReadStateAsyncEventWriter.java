package com.cheeseocean.im.postbook.postbox;

import com.cheeseocean.im.common.api.dispatch.ControlNotificationDispatcher;
import com.cheeseocean.im.common.api.dto.dispatch.ControlNotificationReq;
import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.protocol.ServerEnvelope;
import com.cheeseocean.im.common.core.concurrent.ShardedAsyncBatchWriter;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
import jakarta.annotation.PreDestroy;
import org.apache.dubbo.config.annotation.DubboReference;
import org.slf4j.Logger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 已读控制通知（{@code CHAT_READ}）微批合并与尽力在线直推器。
 *
 * <p>按 {@code (readerUserId, conversationId)} 合并高频连续已读 ACK，仅保留最高 {@code readSeq}，
 * 并合并为 {@link ControlNotificationDispatcher#dispatchBatch} 批量尽力在线推送。已读水位由 Redis 与
 * {@code im_user_conversation_sync_point} 持久化，离线及弱网多端通过 {@code /read-snapshots} 主动同步收敛，
 * 不再写入控制事件 outbox 与会话版本日志。</p>
 */
@Component
public class ReadStateAsyncEventWriter {

    private static final Logger log = CommonLoggers.POSTBOOK;
    private static final long BATCH_LINGER_MS = 50L;

    private final ShardedAsyncBatchWriter<String, ReadEventTask> writer;

    @DubboReference(check = false, retries = 0)
    private ControlNotificationDispatcher controlNotificationDispatcher;

    @Autowired
    public ReadStateAsyncEventWriter(
            @Value("${cheeseim.business.read-event-writer.workers:4}") int workers,
            @Value("${cheeseim.business.read-event-writer.queue-capacity-per-worker:4096}") int queueCapacityPerWorker,
            @Value("${cheeseim.business.read-event-writer.batch-size:64}") int batchSize) {
        this.writer = new ShardedAsyncBatchWriter<>(
                "read_state_event_writer",
                "read-state-event-writer-",
                log,
                workers,
                queueCapacityPerWorker,
                batchSize,
                BATCH_LINGER_MS,
                true,
                ReadStateAsyncEventWriter::mergeKey,
                (existing, incoming) -> incoming.readSeq() >= existing.readSeq() ? incoming : existing,
                this::flushBatch,
                this::flushSingle);
    }

    private ReadStateAsyncEventWriter(
            ControlNotificationDispatcher controlNotificationDispatcher,
            ShardedAsyncBatchWriter<String, ReadEventTask> writer) {
        this.controlNotificationDispatcher = controlNotificationDispatcher;
        this.writer = writer;
    }

    /** 构造无后台线程的同步实例，供单测验证已读通知组装与派发契约。 */
    static ReadStateAsyncEventWriter directForTest(
            ControlNotificationDispatcher controlNotificationDispatcher) {
        return new ReadStateAsyncEventWriter(controlNotificationDispatcher, null);
    }

    /** 构造不启动后台线程的微批缓冲实例，供单测确定性验证合批与高水位合并行为。 */
    static ReadStateAsyncEventWriter batchedForTest(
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
                BATCH_LINGER_MS,
                false,
                ReadStateAsyncEventWriter::mergeKey,
                (existing, incoming) -> incoming.readSeq() >= existing.readSeq() ? incoming : existing,
                tasks -> holder[0].flushBatch(tasks),
                task -> holder[0].flushSingle(task));
        holder[0] = new ReadStateAsyncEventWriter(controlNotificationDispatcher, testWriter);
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
                || readSeq <= 0L
                || targetUserIds == null || targetUserIds.isEmpty()) {
            return;
        }
        ReadEventTask task = new ReadEventTask(readerUserId, conversationId, readSeq, readEventId, targetUserIds);
        if (writer == null) {
            flushBatch(List.of(task));
            return;
        }
        writer.enqueue(mergeKey(task), task);
    }

    private void flushBatch(List<ReadEventTask> tasks) {
        if (controlNotificationDispatcher == null || tasks == null || tasks.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        List<ControlNotificationReq> allRequests = new ArrayList<>(tasks.size() * 2);
        for (ReadEventTask task : tasks) {
            String eventId = task.readEventId() == null || task.readEventId().isBlank()
                    ? buildReadEventId(task.readerUserId(), task.conversationId(), task.readSeq())
                    : task.readEventId();
            Map<String, Object> body = buildBody(task.conversationId(), task.readerUserId(), task.readSeq(), now);
            collectRequests(allRequests, task.targetUserIds(), eventId, body);
        }
        if (allRequests.isEmpty()) {
            return;
        }
        try {
            List<Boolean> results = controlNotificationDispatcher.dispatchBatch(allRequests);
            if (results != null && log.isDebugEnabled()) {
                long offlineCount = results.stream().filter(r -> !Boolean.TRUE.equals(r)).count();
                if (offlineCount > 0) {
                    log.debug("event=read_control_batch_partial_offline batchSize={} offlineCount={}",
                            allRequests.size(), offlineCount);
                }
            }
        } catch (RuntimeException ex) {
            // 在线已读通知为尽力直推，异常仅记日志不抛错重试；离线多端由 read-snapshots 主动同步收敛。
            log.warn("event=read_control_batch_dispatch_failed batchRequests={}",
                    allRequests.size(), SafeLogSanitizer.sanitizeThrowable(ex));
        }
    }

    private void flushSingle(ReadEventTask task) {
        flushBatch(List.of(task));
    }

    private static String mergeKey(ReadEventTask task) {
        return task.readerUserId() + "|" + task.conversationId();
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

    @PreDestroy
    public void shutdown() {
        if (writer != null) {
            writer.shutdown();
        }
    }

    record ReadEventTask(
            String readerUserId,
            String conversationId,
            long readSeq,
            String readEventId,
            List<String> targetUserIds) {
    }
}
