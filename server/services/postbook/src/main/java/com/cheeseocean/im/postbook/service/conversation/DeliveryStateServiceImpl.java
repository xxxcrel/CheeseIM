package com.cheeseocean.im.postbook.service.conversation;

import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.conversation.DeliveryStateService;
import com.cheeseocean.im.common.api.dto.conversation.DeliverySeqUpdate;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.enums.ControlEventTypeEnum;
import com.cheeseocean.im.common.api.rpc.ControlNotificationDispatcher;
import com.cheeseocean.im.common.core.business.repository.ConversationControlEventRepository;
import com.cheeseocean.im.common.core.business.repository.ConversationSequenceRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.common.core.store.delivery.DeliveryStateStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.apache.dubbo.config.annotation.DubboReference;
import org.apache.dubbo.config.annotation.DubboService;
import org.slf4j.Logger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 设备送达高水位统一实现；只接受客户端显式 ACK，不接入 channel write 结果。
 *
 * @author xxxcrel
 */
@Service
@DubboService
public class DeliveryStateServiceImpl implements DeliveryStateService {

    private static final Logger log = CommonLoggers.POSTBOOK;
    /** 送达回执控制事件默认保留 7 天，避免 180 天长保留引发 outbox 集合无限膨胀。 */
    static final long DEFAULT_CONTROL_EVENT_TTL_DAYS = 7L;
    private static final long MILLIS_PER_DAY = 24L * 60 * 60 * 1000;
    private static final int DEFAULT_NOTIFY_QUEUE_CAPACITY = 50_000;

    private final ConversationService conversationService;
    private final ConversationStateStore conversationStateStore;
    private final DeliveryStateStore deliveryStateStore;
    private final DeliverySeqPersistenceWriter persistenceWriter;
    private final UserConversationSyncPointRepository syncPointRepository;
    private final ConversationSequenceRepository sequenceRepository;
    private final ConversationControlEventRepository controlEventRepository;
    private final ControlEventDeliveredBatchWriter deliveredBatchWriter;
    private final DeliveryNotificationBatchDispatcher notificationBatchDispatcher;
    private final ObjectMapper objectMapper;
    private final long controlEventTtlMillis;
    private final Executor notifyExecutor;
    private final ExecutorService ownedNotifyExecutor;

    @DubboReference(check = false, retries = 0)
    private ControlNotificationDispatcher notificationDispatcher;

    @Autowired
    public DeliveryStateServiceImpl(
            ConversationService conversationService,
            ConversationStateStore conversationStateStore,
            DeliveryStateStore deliveryStateStore,
            DeliverySeqPersistenceWriter persistenceWriter,
            UserConversationSyncPointRepository syncPointRepository,
            ConversationSequenceRepository sequenceRepository,
            ConversationControlEventRepository controlEventRepository,
            ControlEventDeliveredBatchWriter deliveredBatchWriter,
            DeliveryNotificationBatchDispatcher notificationBatchDispatcher,
            ObjectMapper objectMapper,
            @Value("${cheeseim.delivery-state.control-event-ttl-days:7}") long controlEventTtlDays) {
        this(conversationService, conversationStateStore, deliveryStateStore, persistenceWriter,
                syncPointRepository, sequenceRepository, controlEventRepository, deliveredBatchWriter,
                notificationBatchDispatcher, objectMapper, controlEventTtlDays, Runnable::run, false);
    }

    public DeliveryStateServiceImpl(
            ConversationService conversationService,
            ConversationStateStore conversationStateStore,
            DeliveryStateStore deliveryStateStore,
            DeliverySeqPersistenceWriter persistenceWriter,
            UserConversationSyncPointRepository syncPointRepository,
            ConversationSequenceRepository sequenceRepository,
            ConversationControlEventRepository controlEventRepository,
            ObjectMapper objectMapper,
            long controlEventTtlDays) {
        this(conversationService, conversationStateStore, deliveryStateStore, persistenceWriter,
                syncPointRepository, sequenceRepository, controlEventRepository, null, null, objectMapper,
                controlEventTtlDays, Runnable::run, false);
    }

    public DeliveryStateServiceImpl(
            ConversationService conversationService,
            ConversationStateStore conversationStateStore,
            DeliveryStateStore deliveryStateStore,
            DeliverySeqPersistenceWriter persistenceWriter,
            UserConversationSyncPointRepository syncPointRepository,
            ConversationSequenceRepository sequenceRepository,
            ConversationControlEventRepository controlEventRepository,
            ObjectMapper objectMapper) {
        this(conversationService, conversationStateStore, deliveryStateStore, persistenceWriter,
                syncPointRepository, sequenceRepository, controlEventRepository, null, null, objectMapper,
                DEFAULT_CONTROL_EVENT_TTL_DAYS, Runnable::run, false);
    }

    DeliveryStateServiceImpl(
            ConversationService conversationService,
            ConversationStateStore conversationStateStore,
            DeliveryStateStore deliveryStateStore,
            DeliverySeqPersistenceWriter persistenceWriter,
            UserConversationSyncPointRepository syncPointRepository,
            ConversationSequenceRepository sequenceRepository,
            ConversationControlEventRepository controlEventRepository,
            ObjectMapper objectMapper,
            long controlEventTtlDays,
            Executor notifyExecutor,
            boolean ownsExecutor) {
        this(conversationService, conversationStateStore, deliveryStateStore, persistenceWriter,
                syncPointRepository, sequenceRepository, controlEventRepository, null, null, objectMapper,
                controlEventTtlDays, notifyExecutor, ownsExecutor);
    }

    DeliveryStateServiceImpl(
            ConversationService conversationService,
            ConversationStateStore conversationStateStore,
            DeliveryStateStore deliveryStateStore,
            DeliverySeqPersistenceWriter persistenceWriter,
            UserConversationSyncPointRepository syncPointRepository,
            ConversationSequenceRepository sequenceRepository,
            ConversationControlEventRepository controlEventRepository,
            ControlEventDeliveredBatchWriter deliveredBatchWriter,
            DeliveryNotificationBatchDispatcher notificationBatchDispatcher,
            ObjectMapper objectMapper,
            long controlEventTtlDays,
            Executor notifyExecutor,
            boolean ownsExecutor) {
        this.conversationService = conversationService;
        this.conversationStateStore = conversationStateStore;
        this.deliveryStateStore = deliveryStateStore;
        this.persistenceWriter = persistenceWriter;
        this.syncPointRepository = syncPointRepository;
        this.sequenceRepository = sequenceRepository;
        this.controlEventRepository = controlEventRepository;
        this.deliveredBatchWriter = deliveredBatchWriter;
        this.notificationBatchDispatcher = notificationBatchDispatcher;
        this.objectMapper = objectMapper;
        this.controlEventTtlMillis = Math.max(1L, controlEventTtlDays) * MILLIS_PER_DAY;
        this.notifyExecutor = notifyExecutor == null ? Runnable::run : notifyExecutor;
        this.ownedNotifyExecutor = (ownsExecutor && notifyExecutor instanceof ExecutorService service) ? service : null;
    }

    @PreDestroy
    public void shutdown() {
        if (ownedNotifyExecutor != null) {
            ownedNotifyExecutor.shutdown();
        }
    }

    private static ExecutorService createNotifyExecutor(int configuredThreads, int configuredCapacity) {
        int threads = configuredThreads <= 0
                ? Math.max(4, Runtime.getRuntime().availableProcessors() * 2)
                : configuredThreads;
        int capacity = configuredCapacity <= 0 ? DEFAULT_NOTIFY_QUEUE_CAPACITY : configuredCapacity;
        AtomicInteger sequence = new AtomicInteger();
        ThreadFactory threadFactory = runnable -> {
            Thread thread = new Thread(runnable, "delivery-notify-" + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
        return new ThreadPoolExecutor(
                threads,
                threads,
                0L,
                TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(capacity),
                threadFactory,
                new ThreadPoolExecutor.AbortPolicy());
    }

    @Override
    public DeliverySeqUpdate acknowledge(
            String userId, String deviceId, String conversationId,
            long maxDeliveredSeq, String opId) {
        if (blank(userId) || blank(deviceId) || blank(conversationId) || blank(opId) || maxDeliveredSeq <= 0) return null;
        UserConversation conversation = conversationService.getConversation(userId, conversationId);
        if (conversation == null) return null;
        long visibleMaxSeq = resolveVisibleMaxSeq(userId, conversationId);
        long bounded = Math.min(maxDeliveredSeq, visibleMaxSeq);
        if (bounded <= 0) return null;
        DeliveryStateStore.AdvanceResult state = deliveryStateStore.advance(userId, deviceId, conversationId, bounded);
        DeliverySeqUpdate update = result(userId, deviceId, conversationId, state);
        // 明显过时的乱序旧 ACK 直接短路，避免重复触发持久化和发件人通知放大；同水位重试仍补齐半提交。
        if (!state.changed() && bounded < state.deliveredSeq()) {
            return update;
        }
        // 重复 ACK 也补写，修复“Redis 已推进但首次 writer 入队失败”的半提交。
        persistenceWriter.enqueue(userId, deviceId, conversationId, state.deliveredSeq());
        submitPrivateSenderNotification(conversation, update, opId);
        return update;
    }

    private long resolveVisibleMaxSeq(String userId, String conversationId) {
        return ConversationSeqResolver.resolveUserMaxSeq(
                conversationStateStore, syncPointRepository, sequenceRepository, userId, conversationId);
    }

    private void submitPrivateSenderNotification(UserConversation conversation, DeliverySeqUpdate update, String opId) {
        if (conversation.getChatType() != ChatType.PRIVATE.getCode()
                || blank(conversation.getTargetId())
                || conversation.getTargetId().equals(update.getRecipientUserId())) {
            return;
        }
        if (notificationBatchDispatcher != null) {
            long now = System.currentTimeMillis();
            notificationBatchDispatcher.enqueue(
                    update.getConversationId(),
                    update.getRecipientUserId(),
                    update.getDeviceId(),
                    conversation.getTargetId(),
                    update.getDeliveredSeq(),
                    now,
                    now + controlEventTtlMillis,
                    notificationDispatcher);
            return;
        }
        try {
            notifyExecutor.execute(() -> notifyPrivateSender(conversation, update, opId));
        } catch (RejectedExecutionException exception) {
            log.warn("送达回执异步通知队列已满，跳过发件人实时提示，conversationId={}, recipient={}, seq={}",
                    update.getConversationId(), update.getRecipientUserId(), update.getDeliveredSeq());
        }
    }

    private void notifyPrivateSender(UserConversation conversation, DeliverySeqUpdate update, String opId) {
        if (conversation.getChatType() != ChatType.PRIVATE.getCode()
                || blank(conversation.getTargetId())
                || conversation.getTargetId().equals(update.getRecipientUserId())) {
            return;
        }
        long now = System.currentTimeMillis();
        Map<String, Object> body = Map.of(
                "conversationId", update.getConversationId(),
                "recipientId", update.getRecipientUserId(),
                "deviceId", update.getDeviceId(),
                "deliveredSeq", update.getDeliveredSeq(),
                "updatedAt", now);
        // 使用稳定幂等 eventId：同一 (recipient, device, conv, deliveredSeq) 的重复/修复 ACK 命中既有文档不产生重复写入。
        String stableEventId = "delivery:" + update.getRecipientUserId() + ":" + update.getDeviceId()
                + ":" + update.getConversationId() + ":" + update.getDeliveredSeq();
        ConversationControlEventPublisher.publish(
                controlEventRepository,
                objectMapper,
                notificationDispatcher,
                update.getConversationId(),
                stableEventId,
                ControlEventTypeEnum.DELIVERY_ADVANCED,
                CommandType.CHAT_DELIVERY,
                List.of(conversation.getTargetId()),
                body,
                now + controlEventTtlMillis,
                false,
                deliveredBatchWriter != null ? deliveredBatchWriter::enqueue : null);
    }

    private DeliverySeqUpdate result(
            String userId, String deviceId, String conversationId,
            DeliveryStateStore.AdvanceResult state) {
        DeliverySeqUpdate update = new DeliverySeqUpdate();
        update.setRecipientUserId(userId); update.setDeviceId(deviceId); update.setConversationId(conversationId);
        update.setDeliveredSeq(state.deliveredSeq()); update.setChanged(state.changed());
        return update;
    }

    private boolean blank(String value) { return value == null || value.isBlank(); }
}
