package com.cheeseocean.im.postbook.service.conversation;

import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.conversation.DeliveryStateService;
import com.cheeseocean.im.common.api.dispatch.ControlNotificationDispatcher;
import com.cheeseocean.im.common.api.dto.conversation.DeliverySeqUpdate;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.message.MessageHistoryQueryService;
import com.cheeseocean.im.common.core.business.repository.DeviceConversationDeliveryRepository;
import com.cheeseocean.im.common.core.cache.BoundedLocalCache;
import com.cheeseocean.im.common.core.store.delivery.DeliveryStateStore;
import com.cheeseocean.im.common.core.util.ConversationIdUtil;
import org.apache.dubbo.config.annotation.DubboReference;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.function.LongSupplier;

/**
 * 设备送达高水位统一实现；只接受客户端显式 ACK，不接入 channel write 结果。
 *
 * @author xxxcrel
 */
@Service
@DubboService
public class DeliveryStateServiceImpl implements DeliveryStateService {

    /** 单聊视图正向短 TTL 本地缓存（仅缓存非空已授权 PRIVATE 视图，null 与异常永不缓存）。 */
    static final long PRIVATE_CONVERSATION_L1_TTL_MS = 5_000L;
    static final int PRIVATE_CONVERSATION_L1_MAX_ENTRIES = 200_000;

    private final ConversationService conversationService;
    private final DeliveryStateStore deliveryStateStore;
    private final DeviceConversationDeliveryRepository deliveryRepository;
    private final DeliverySeqPersistenceWriter persistenceWriter;
    private final DeliveryNotificationBatchDispatcher notificationBatchDispatcher;
    private final ConversationVisibilityResolver visibilityResolver;
    private final LongSupplier clockMillis;
    private final BoundedLocalCache<String, UserConversation> privateConversationCache =
            new BoundedLocalCache<>(PRIVATE_CONVERSATION_L1_MAX_ENTRIES);

    @DubboReference(check = false, retries = 0)
    private ControlNotificationDispatcher notificationDispatcher;

    @DubboReference(check = false, retries = 0)
    private MessageHistoryQueryService messageHistoryQueryService;

    @Autowired
    public DeliveryStateServiceImpl(
            ConversationService conversationService,
            DeliveryStateStore deliveryStateStore,
            DeviceConversationDeliveryRepository deliveryRepository,
            DeliverySeqPersistenceWriter persistenceWriter,
            DeliveryNotificationBatchDispatcher notificationBatchDispatcher,
            ConversationVisibilityResolver visibilityResolver) {
        this(conversationService, deliveryStateStore, deliveryRepository, persistenceWriter,
                notificationBatchDispatcher, visibilityResolver, null, null, System::currentTimeMillis);
    }

    DeliveryStateServiceImpl(
            ConversationService conversationService,
            DeliveryStateStore deliveryStateStore,
            DeviceConversationDeliveryRepository deliveryRepository,
            DeliverySeqPersistenceWriter persistenceWriter,
            DeliveryNotificationBatchDispatcher notificationBatchDispatcher,
            ConversationVisibilityResolver visibilityResolver,
            MessageHistoryQueryService messageHistoryQueryService) {
        this(conversationService, deliveryStateStore, deliveryRepository, persistenceWriter,
                notificationBatchDispatcher, visibilityResolver, messageHistoryQueryService, null, System::currentTimeMillis);
    }

    DeliveryStateServiceImpl(
            ConversationService conversationService,
            DeliveryStateStore deliveryStateStore,
            DeviceConversationDeliveryRepository deliveryRepository,
            DeliverySeqPersistenceWriter persistenceWriter,
            DeliveryNotificationBatchDispatcher notificationBatchDispatcher,
            ConversationVisibilityResolver visibilityResolver,
            MessageHistoryQueryService messageHistoryQueryService,
            ControlNotificationDispatcher notificationDispatcher) {
        this(conversationService, deliveryStateStore, deliveryRepository, persistenceWriter,
                notificationBatchDispatcher, visibilityResolver, messageHistoryQueryService,
                notificationDispatcher, System::currentTimeMillis);
    }

    DeliveryStateServiceImpl(
            ConversationService conversationService,
            DeliveryStateStore deliveryStateStore,
            DeviceConversationDeliveryRepository deliveryRepository,
            DeliverySeqPersistenceWriter persistenceWriter,
            DeliveryNotificationBatchDispatcher notificationBatchDispatcher,
            ConversationVisibilityResolver visibilityResolver,
            MessageHistoryQueryService messageHistoryQueryService,
            ControlNotificationDispatcher notificationDispatcher,
            LongSupplier clockMillis) {
        this.conversationService = conversationService;
        this.deliveryStateStore = deliveryStateStore;
        this.deliveryRepository = deliveryRepository;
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
        UserConversation conversation = resolveAuthorizedPrivateConversation(userId, conversationId);
        if (conversation == null) {
            return null;
        }
        DeliveryStateStore.AdvanceResult state =
                deliveryStateStore.advanceWithinHotMax(userId, deviceId, conversationId, maxDeliveredSeq);
        if (state == null) {
            ConversationVisibilityResolver.AckWatermark visible =
                    visibilityResolver.resolveAckWatermark(userId, conversationId, messageHistoryQueryService, false);
            if (!visible.authorized()) {
                return null;
            }
            long bounded = Math.min(maxDeliveredSeq, visible.publishedMaxSeq());
            if (bounded <= 0) {
                return null;
            }
            long persisted = deliveryRepository.findDeliveredSeq(userId, deviceId, conversationId);
            state = deliveryStateStore.advanceFromPersisted(userId, deviceId, conversationId, bounded, persisted);
        }
        return completeAcknowledge(userId, deviceId, conversationId, state, conversation);
    }

    private DeliverySeqUpdate completeAcknowledge(
            String userId,
            String deviceId,
            String conversationId,
            DeliveryStateStore.AdvanceResult state,
            UserConversation privateConversation) {
        if (state == null || state.deliveredSeq() <= 0) {
            return null;
        }
        DeliverySeqUpdate update = result(userId, deviceId, conversationId, state);
        // 明显过时的乱序旧 ACK 直接短路，避免重复触发持久化和发件人通知放大；同水位重试仍补齐半提交。
        if (state.stale()) {
            return update;
        }
        // 重复 ACK 也补写，修复“Redis 已推进但首次 writer 入队失败”的半提交。
        persistenceWriter.enqueue(userId, deviceId, conversationId, state.deliveredSeq());
        submitPrivateSenderNotification(privateConversation, update);
        return update;
    }

    private UserConversation resolveAuthorizedPrivateConversation(String userId, String conversationId) {
        long now = clockMillis.getAsLong();
        String cacheKey = privateCacheKey(userId, conversationId);
        UserConversation cached = privateConversationCache.getIfPresent(cacheKey, now);
        if (cached != null) {
            return cached;
        }
        UserConversation loaded = visibilityResolver.resolveAuthorizedConversation(
                conversationService, userId, conversationId);
        if (loaded == null || loaded.getChatType() != ChatType.PRIVATE.getCode()) {
            return null;
        }
        privateConversationCache.put(cacheKey, loaded, PRIVATE_CONVERSATION_L1_TTL_MS, now);
        return loaded;
    }

    private static String privateCacheKey(String userId, String conversationId) {
        return userId + "|" + conversationId;
    }

    private void submitPrivateSenderNotification(UserConversation conversation, DeliverySeqUpdate update) {
        if (notificationBatchDispatcher == null
                || notificationDispatcher == null
                || conversation.getChatType() != ChatType.PRIVATE.getCode()
                || blank(conversation.getTargetId())
                || conversation.getTargetId().equals(update.getRecipientUserId())) {
            return;
        }
        long now = clockMillis.getAsLong();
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
