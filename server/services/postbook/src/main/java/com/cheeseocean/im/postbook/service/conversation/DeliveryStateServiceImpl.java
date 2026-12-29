package com.cheeseocean.im.postbook.service.conversation;

import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.conversation.DeliveryStateService;
import com.cheeseocean.im.common.api.dispatch.ControlNotificationDispatcher;
import com.cheeseocean.im.common.api.dto.conversation.DeliverySeqUpdate;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.message.MessageHistoryQueryService;
import com.cheeseocean.im.common.core.store.delivery.DeliveryStateStore;
import org.apache.dubbo.config.annotation.DubboReference;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * 设备送达高水位统一实现；只接受客户端显式 ACK，不接入 channel write 结果。
 *
 * @author xxxcrel
 */
@Service
@DubboService
public class DeliveryStateServiceImpl implements DeliveryStateService {

    private final ConversationService conversationService;
    private final DeliveryStateStore deliveryStateStore;
    private final DeliverySeqPersistenceWriter persistenceWriter;
    private final DeliveryNotificationBatchDispatcher notificationBatchDispatcher;
    private final ConversationVisibilityResolver visibilityResolver;

    @DubboReference(check = false, retries = 0)
    private ControlNotificationDispatcher notificationDispatcher;

    @DubboReference(check = false, retries = 0)
    private MessageHistoryQueryService messageHistoryQueryService;

    @Autowired
    public DeliveryStateServiceImpl(
            ConversationService conversationService,
            DeliveryStateStore deliveryStateStore,
            DeliverySeqPersistenceWriter persistenceWriter,
            DeliveryNotificationBatchDispatcher notificationBatchDispatcher,
            ConversationVisibilityResolver visibilityResolver) {
        this(conversationService, deliveryStateStore, persistenceWriter,
                notificationBatchDispatcher, visibilityResolver, null, null);
    }

    DeliveryStateServiceImpl(
            ConversationService conversationService,
            DeliveryStateStore deliveryStateStore,
            DeliverySeqPersistenceWriter persistenceWriter,
            DeliveryNotificationBatchDispatcher notificationBatchDispatcher,
            ConversationVisibilityResolver visibilityResolver,
            MessageHistoryQueryService messageHistoryQueryService) {
        this(conversationService, deliveryStateStore, persistenceWriter,
                notificationBatchDispatcher, visibilityResolver, messageHistoryQueryService, null);
    }

    DeliveryStateServiceImpl(
            ConversationService conversationService,
            DeliveryStateStore deliveryStateStore,
            DeliverySeqPersistenceWriter persistenceWriter,
            DeliveryNotificationBatchDispatcher notificationBatchDispatcher,
            ConversationVisibilityResolver visibilityResolver,
            MessageHistoryQueryService messageHistoryQueryService,
            ControlNotificationDispatcher notificationDispatcher) {
        this.conversationService = conversationService;
        this.deliveryStateStore = deliveryStateStore;
        this.persistenceWriter = persistenceWriter;
        this.notificationBatchDispatcher = notificationBatchDispatcher;
        this.visibilityResolver = visibilityResolver;
        this.messageHistoryQueryService = messageHistoryQueryService;
        this.notificationDispatcher = notificationDispatcher;
    }

    @Override
    public DeliverySeqUpdate acknowledge(
            String userId, String deviceId, String conversationId,
            long maxDeliveredSeq, String opId) {
        if (blank(userId) || blank(deviceId) || blank(conversationId) || blank(opId) || maxDeliveredSeq <= 0) {
            return null;
        }
        UserConversation conversation = visibilityResolver.resolveAuthorizedConversation(
                conversationService, userId, conversationId);
        if (conversation == null) {
            return null;
        }
        ConversationVisibilityResolver.AckWatermark visible =
                visibilityResolver.resolveAckWatermark(userId, conversationId, messageHistoryQueryService, false);
        if (!visible.authorized()) {
            return null;
        }
        long visibleMaxSeq = visible.publishedMaxSeq();
        long bounded = Math.min(maxDeliveredSeq, visibleMaxSeq);
        if (bounded <= 0) {
            return null;
        }
        DeliveryStateStore.AdvanceResult state = deliveryStateStore.advance(userId, deviceId, conversationId, bounded);
        DeliverySeqUpdate update = result(userId, deviceId, conversationId, state);
        // 明显过时的乱序旧 ACK 直接短路，避免重复触发持久化和发件人通知放大；同水位重试仍补齐半提交。
        if (!state.changed() && bounded < state.deliveredSeq()) {
            return update;
        }
        // 重复 ACK 也补写，修复“Redis 已推进但首次 writer 入队失败”的半提交。
        persistenceWriter.enqueue(userId, deviceId, conversationId, state.deliveredSeq());
        submitPrivateSenderNotification(conversation, update);
        return update;
    }

    private void submitPrivateSenderNotification(UserConversation conversation, DeliverySeqUpdate update) {
        if (notificationBatchDispatcher == null
                || notificationDispatcher == null
                || conversation.getChatType() != ChatType.PRIVATE.getCode()
                || blank(conversation.getTargetId())
                || conversation.getTargetId().equals(update.getRecipientUserId())) {
            return;
        }
        long now = System.currentTimeMillis();
        notificationBatchDispatcher.enqueue(
                update.getConversationId(),
                update.getRecipientUserId(),
                update.getDeviceId(),
                conversation.getTargetId(),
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
