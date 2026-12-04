package com.cheeseocean.im.business.service.conversation;

import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.conversation.DeliveryStateService;
import com.cheeseocean.im.common.api.dto.conversation.DeliverySeqUpdate;
import com.cheeseocean.im.common.api.dto.dispatch.ControlNotificationReq;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.protocol.ServerEnvelope;
import com.cheeseocean.im.common.api.rpc.ControlNotificationDispatcher;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.common.core.store.delivery.DeliveryStateStore;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.common.core.business.repository.ConversationSequenceRepository;
import com.cheeseocean.im.common.core.business.repository.ConversationControlEventRepository;
import com.cheeseocean.im.common.api.business.domain.ConversationControlEvent;
import com.cheeseocean.im.common.api.enums.ControlEventTypeEnum;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.apache.dubbo.config.annotation.DubboReference;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.Map;

/** 设备送达高水位统一实现；只接受客户端显式 ACK，不接入 channel write 结果。 */
@Service
@DubboService
public class DeliveryStateServiceImpl implements DeliveryStateService {

    /** 送达回执控制事件默认保留 7 天，避免 180 天长保留引发 outbox 集合无限膨胀。 */
    static final long DEFAULT_CONTROL_EVENT_TTL_DAYS = 7L;
    private static final long MILLIS_PER_DAY = 24L * 60 * 60 * 1000;

    private final ConversationService conversationService;
    private final ConversationStateStore conversationStateStore;
    private final DeliveryStateStore deliveryStateStore;
    private final DeliverySeqPersistenceWriter persistenceWriter;
    private final UserConversationSyncPointRepository syncPointRepository;
    private final ConversationSequenceRepository sequenceRepository;
    private final ConversationControlEventRepository controlEventRepository;
    private final ObjectMapper objectMapper;
    private final long controlEventTtlMillis;

    @DubboReference(check = false, retries = 0)
    private ControlNotificationDispatcher notificationDispatcher;

    @Autowired
    public DeliveryStateServiceImpl(ConversationService conversationService,
                                    ConversationStateStore conversationStateStore,
                                    DeliveryStateStore deliveryStateStore,
                                    DeliverySeqPersistenceWriter persistenceWriter,
                                    UserConversationSyncPointRepository syncPointRepository,
                                    ConversationSequenceRepository sequenceRepository,
                                    ConversationControlEventRepository controlEventRepository,
                                    ObjectMapper objectMapper,
                                    @Value("${cheeseim.delivery-state.control-event-ttl-days:7}") long controlEventTtlDays) {
        this.conversationService = conversationService;
        this.conversationStateStore = conversationStateStore;
        this.deliveryStateStore = deliveryStateStore;
        this.persistenceWriter = persistenceWriter;
        this.syncPointRepository = syncPointRepository;
        this.sequenceRepository = sequenceRepository;
        this.controlEventRepository = controlEventRepository;
        this.objectMapper = objectMapper;
        this.controlEventTtlMillis = Math.max(1L, controlEventTtlDays) * MILLIS_PER_DAY;
    }

    public DeliveryStateServiceImpl(ConversationService conversationService,
                                    ConversationStateStore conversationStateStore,
                                    DeliveryStateStore deliveryStateStore,
                                    DeliverySeqPersistenceWriter persistenceWriter,
                                    UserConversationSyncPointRepository syncPointRepository,
                                    ConversationSequenceRepository sequenceRepository,
                                    ConversationControlEventRepository controlEventRepository,
                                    ObjectMapper objectMapper) {
        this(conversationService, conversationStateStore, deliveryStateStore, persistenceWriter,
                syncPointRepository, sequenceRepository, controlEventRepository, objectMapper,
                DEFAULT_CONTROL_EVENT_TTL_DAYS);
    }

    @Override
    public DeliverySeqUpdate acknowledge(String userId, String deviceId, String conversationId,
                                         long maxDeliveredSeq, String opId) {
        if (blank(userId) || blank(deviceId) || blank(conversationId) || blank(opId) || maxDeliveredSeq <= 0) return null;
        UserConversation conversation = conversationService.getConversation(userId, conversationId);
        if (conversation == null) return null;
        long visibleMaxSeq = resolveVisibleMaxSeq(userId, conversationId);
        long bounded = Math.min(maxDeliveredSeq, visibleMaxSeq);
        if (bounded <= 0) return null;
        DeliveryStateStore.AdvanceResult state = deliveryStateStore.advance(userId, deviceId, conversationId, bounded);
        DeliverySeqUpdate update = result(userId, deviceId, conversationId, state);
        // 重复 ACK 也补写，修复“Redis 已推进但首次 writer 入队失败”的半提交。
        persistenceWriter.enqueue(userId, deviceId, conversationId, state.deliveredSeq());
        notifyPrivateSender(conversation, update, opId);
        return update;
    }

    private long resolveVisibleMaxSeq(String userId, String conversationId) {
        Long hot = conversationStateStore.getUserMaxSeq(userId, conversationId);
        if (hot != null && hot > 0) return hot;
        long persisted = syncPointRepository.getMaxSeq(userId, conversationId);
        if (persisted > 0) return persisted;
        Long conversationHot = conversationStateStore.getConversationMaxSeq(conversationId);
        if (conversationHot != null && conversationHot > 0) return conversationHot;
        return Math.max(0L, sequenceRepository.getMaxSeq(conversationId));
    }

    private void notifyPrivateSender(UserConversation conversation, DeliverySeqUpdate update, String opId) {
        if (conversation.getChatType() != ChatType.PRIVATE.getCode()
                || blank(conversation.getTargetId()) || conversation.getTargetId().equals(update.getRecipientUserId())) return;
        long now = System.currentTimeMillis();
        Map<String, Object> body = Map.of(
                "conversationId", update.getConversationId(), "recipientId", update.getRecipientUserId(),
                "deviceId", update.getDeviceId(), "deliveredSeq", update.getDeliveredSeq(), "updatedAt", now);
        // 使用稳定幂等 eventId：同一 (recipient, device, conv, deliveredSeq) 的重复/修复 ACK 命中既有文档不产生重复写入。
        String stableEventId = "delivery:" + update.getRecipientUserId() + ":" + update.getDeviceId()
                + ":" + update.getConversationId() + ":" + update.getDeliveredSeq();
        String deliveryId = stableEventId;
        String persistedEventId = null;
        if (controlEventRepository != null && objectMapper != null) {
            try {
                ConversationControlEvent event = new ConversationControlEvent();
                event.setEventId(stableEventId);
                event.setConversationId(update.getConversationId());
                event.setType(ControlEventTypeEnum.DELIVERY_ADVANCED);
                event.setTargetUserIds(List.of(conversation.getTargetId()));
                event.setPayload(objectMapper.writeValueAsString(body));
                event.setExpiresAt(now + controlEventTtlMillis);
                List<ConversationControlEvent> saved = controlEventRepository.appendPartitioned(event);
                if (saved != null && !saved.isEmpty()) {
                    persistedEventId = saved.get(0).getEventId();
                    deliveryId = persistedEventId;
                }
            } catch (Exception ignored) {
                // 实时路径仍尝试，客户端重复 ACK 会再次补写 outbox。
            }
        }
        if (notificationDispatcher != null) {
            ControlNotificationReq request = new ControlNotificationReq();
            request.setUserId(conversation.getTargetId());
            request.setDeliveryId(deliveryId);
            request.setEnvelope(ServerEnvelope.of(CommandType.CHAT_DELIVERY, deliveryId, body));
            try {
                boolean accepted = notificationDispatcher.dispatch(request);
                if (accepted && persistedEventId != null && controlEventRepository != null) {
                    controlEventRepository.markDeliveredDirectly(persistedEventId);
                }
            } catch (RuntimeException ignored) { }
        }
    }

    private DeliverySeqUpdate result(String userId, String deviceId, String conversationId,
                                     DeliveryStateStore.AdvanceResult state) {
        DeliverySeqUpdate update = new DeliverySeqUpdate();
        update.setRecipientUserId(userId); update.setDeviceId(deviceId); update.setConversationId(conversationId);
        update.setDeliveredSeq(state.deliveredSeq()); update.setChanged(state.changed());
        return update;
    }

    private boolean blank(String value) { return value == null || value.isBlank(); }
}
