package com.cheeseocean.im.postbook.postbox;

import com.cheeseocean.im.common.api.conversation.DeliveryStateService;
import com.cheeseocean.im.common.api.dispatch.ControlNotificationDispatcher;
import com.cheeseocean.im.common.api.dto.conversation.DeliverySeqUpdate;
import com.cheeseocean.im.common.api.message.MessageHistoryQueryService;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.common.core.store.delivery.DeliveryStateStore;
import com.cheeseocean.im.common.core.util.ConversationIdUtil;
import org.apache.dubbo.config.annotation.DubboReference;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.function.LongSupplier;

/**
 * 会话级送达高水位统一实现；只接受客户端显式 ACK，不接入 channel write 结果。
 *
 * @author xxxcrel
 */
@Service
@DubboService
public class DeliveryStateServiceImpl implements DeliveryStateService {

    private final DeliveryStateStore deliveryStateStore;
    private final UserConversationSyncPointRepository syncPointRepository;
    private final DeliverySeqPersistenceWriter persistenceWriter;
    private final DeliveryNotificationBatchDispatcher notificationBatchDispatcher;
    private final ConversationVisibilityResolver visibilityResolver;
    private final LongSupplier clockMillis;

    @DubboReference(check = false, retries = 0)
    private ControlNotificationDispatcher notificationDispatcher;

    @DubboReference(check = false, retries = 0)
    private MessageHistoryQueryService messageHistoryQueryService;

    @Autowired
    public DeliveryStateServiceImpl(
            DeliveryStateStore deliveryStateStore,
            UserConversationSyncPointRepository syncPointRepository,
            DeliverySeqPersistenceWriter persistenceWriter,
            DeliveryNotificationBatchDispatcher notificationBatchDispatcher,
            ConversationVisibilityResolver visibilityResolver) {
        this(deliveryStateStore, syncPointRepository, persistenceWriter,
                notificationBatchDispatcher, visibilityResolver, null, null, System::currentTimeMillis);
    }

    DeliveryStateServiceImpl(
            DeliveryStateStore deliveryStateStore,
            UserConversationSyncPointRepository syncPointRepository,
            DeliverySeqPersistenceWriter persistenceWriter,
            DeliveryNotificationBatchDispatcher notificationBatchDispatcher,
            ConversationVisibilityResolver visibilityResolver,
            MessageHistoryQueryService messageHistoryQueryService) {
        this(deliveryStateStore, syncPointRepository, persistenceWriter,
                notificationBatchDispatcher, visibilityResolver, messageHistoryQueryService, null, System::currentTimeMillis);
    }

    DeliveryStateServiceImpl(
            DeliveryStateStore deliveryStateStore,
            UserConversationSyncPointRepository syncPointRepository,
            DeliverySeqPersistenceWriter persistenceWriter,
            DeliveryNotificationBatchDispatcher notificationBatchDispatcher,
            ConversationVisibilityResolver visibilityResolver,
            MessageHistoryQueryService messageHistoryQueryService,
            ControlNotificationDispatcher notificationDispatcher) {
        this(deliveryStateStore, syncPointRepository, persistenceWriter,
                notificationBatchDispatcher, visibilityResolver, messageHistoryQueryService,
                notificationDispatcher, System::currentTimeMillis);
    }

    DeliveryStateServiceImpl(
            DeliveryStateStore deliveryStateStore,
            UserConversationSyncPointRepository syncPointRepository,
            DeliverySeqPersistenceWriter persistenceWriter,
            DeliveryNotificationBatchDispatcher notificationBatchDispatcher,
            ConversationVisibilityResolver visibilityResolver,
            MessageHistoryQueryService messageHistoryQueryService,
            ControlNotificationDispatcher notificationDispatcher,
            LongSupplier clockMillis) {
        this.deliveryStateStore = deliveryStateStore;
        this.syncPointRepository = syncPointRepository;
        this.persistenceWriter = persistenceWriter;
        this.notificationBatchDispatcher = notificationBatchDispatcher;
        this.visibilityResolver = visibilityResolver;
        this.messageHistoryQueryService = messageHistoryQueryService;
        this.notificationDispatcher = notificationDispatcher;
        this.clockMillis = clockMillis == null ? System::currentTimeMillis : clockMillis;
    }

    @Override
    public DeliverySeqUpdate acknowledge(
            String userId, String deviceId, String conversationId,
            long maxDeliveredSeq, String opId) {
        if (blank(userId) || blank(deviceId) || blank(conversationId) || blank(opId) || maxDeliveredSeq <= 0) {
            return null;
        }
        if (conversationId.startsWith("s:")) {
            return acknowledgePrivate(userId, deviceId, conversationId, maxDeliveredSeq);
        }
        return null;
    }

    private DeliverySeqUpdate acknowledgePrivate(
            String userId, String deviceId, String conversationId, long maxDeliveredSeq) {
        String peerUserId = ConversationIdUtil.peerUser(conversationId, userId);
        if (blank(peerUserId) || !conversationId.equals(ConversationIdUtil.single(userId, peerUserId))) {
            return null;
        }
        ConversationVisibilityResolver.AckWatermark visible =
                visibilityResolver.resolveAckWatermark(userId, conversationId, messageHistoryQueryService, false);
        if (!visible.authorized()) {
            return null;
        }
        long bounded = Math.min(maxDeliveredSeq, visible.publishedMaxSeq());
        if (bounded <= 0) {
            return null;
        }
        DeliveryStateStore.AdvanceResult state =
                deliveryStateStore.advanceIfPresent(userId, conversationId, bounded);
        if (state == null) {
            long persisted = syncPointRepository.getDeliveredSeq(userId, conversationId);
            state = deliveryStateStore.advanceFromPersisted(userId, conversationId, bounded, persisted);
        }
        return completeAcknowledge(userId, deviceId, conversationId, state, peerUserId);
    }

    private DeliverySeqUpdate completeAcknowledge(
            String userId,
            String deviceId,
            String conversationId,
            DeliveryStateStore.AdvanceResult state,
            String peerUserId) {
        if (state == null || state.deliveredSeq() <= 0) {
            return null;
        }
        DeliverySeqUpdate update = result(userId, deviceId, conversationId, state);
        // 明显过时的乱序旧 ACK 直接短路，避免重复触发持久化和发件人通知放大；同水位重试仍补齐半提交。
        if (state.stale()) {
            return update;
        }
        // 重复 ACK 也补写，修复“Redis 已推进但首次 writer 入队失败”的半提交。
        persistenceWriter.enqueue(userId, conversationId, state.deliveredSeq());
        submitPrivateSenderNotification(peerUserId, update);
        return update;
    }

    private void submitPrivateSenderNotification(String peerUserId, DeliverySeqUpdate update) {
        if (notificationBatchDispatcher == null
                || notificationDispatcher == null
                || blank(peerUserId)
                || peerUserId.equals(update.getRecipientUserId())) {
            return;
        }
        long now = clockMillis.getAsLong();
        notificationBatchDispatcher.enqueue(
                update.getConversationId(),
                update.getRecipientUserId(),
                update.getDeviceId(),
                peerUserId,
                update.getDeliveredSeq(),
                now,
                notificationDispatcher);
    }

    private DeliverySeqUpdate result(
            String userId, String deviceId, String conversationId,
            DeliveryStateStore.AdvanceResult state) {
        DeliverySeqUpdate update = new DeliverySeqUpdate();
        update.setRecipientUserId(userId);
        update.setDeviceId(deviceId);
        update.setConversationId(conversationId);
        update.setDeliveredSeq(state.deliveredSeq());
        update.setChanged(state.changed());
        return update;
    }

    private boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
