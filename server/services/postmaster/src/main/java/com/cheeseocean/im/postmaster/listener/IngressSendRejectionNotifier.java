package com.cheeseocean.im.postmaster.listener;

import com.cheeseocean.im.common.api.business.domain.ConversationControlEvent;
import com.cheeseocean.im.common.api.dispatch.ControlNotificationDispatcher;
import com.cheeseocean.im.common.api.dto.dispatch.ControlNotificationReq;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ControlEventDeliveryStateEnum;
import com.cheeseocean.im.common.api.enums.ControlEventTypeEnum;
import com.cheeseocean.im.common.api.enums.GroupSendPermissionCode;
import com.cheeseocean.im.common.api.protocol.MessageSendRejectedProtocol;
import com.cheeseocean.im.common.api.protocol.ServerEnvelope;
import com.cheeseocean.im.common.core.business.repository.ConversationControlEventRepository;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
import com.cheeseocean.im.common.core.util.ObjectMapperFactory;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.dubbo.config.annotation.DubboReference;
import org.slf4j.Logger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * 群消息入站后权限拒绝的可靠收敛通知器。
 *
 * <p>当群消息已通过网关受理（{@code BROKER_ACCEPTED}）但在消费侧权威权限校验被拒、
 * 且不存在已提交历史映射时，先向控制事件 outbox 持久化 {@link ControlEventTypeEnum#MESSAGE_SEND_REJECTED}，
 * 再尽力向发送者推送在线通知；持久化失败允许向上抛出触发队列重试，避免拒绝事实静默丢失。</p>
 *
 * @author xxxcrel
 */
@Component
public class IngressSendRejectionNotifier {

    private static final Logger log = CommonLoggers.POSTMASTER;
    private static final long REJECTION_CONTROL_EVENT_TTL_MS = 7L * 24 * 60 * 60 * 1000;

    private final ConversationControlEventRepository controlEventRepository;
    private final ObjectMapper objectMapper;

    @DubboReference(check = false, retries = 0)
    private ControlNotificationDispatcher controlNotificationDispatcher;

    /**
     * Spring 主注入构造器。
     */
    @Autowired
    public IngressSendRejectionNotifier(
            ConversationControlEventRepository controlEventRepository,
            ObjectMapper objectMapper) {
        this(controlEventRepository, objectMapper, null);
    }

    /**
     * 供单测直接注入控制事件存储与在线投递器的构造器。
     */
    public IngressSendRejectionNotifier(
            ConversationControlEventRepository controlEventRepository,
            ObjectMapper objectMapper,
            ControlNotificationDispatcher controlNotificationDispatcher) {
        this.controlEventRepository = controlEventRepository;
        this.objectMapper = objectMapper == null ? ObjectMapperFactory.createDefaultMapper() : objectMapper;
        this.controlNotificationDispatcher = controlNotificationDispatcher;
    }

    /**
     * 持久化发送拒绝控制事件，并尽力触发一次在线即时推送。
     *
     * <p>调用方须确保仅对最终生效的最早拒绝项、且在无已提交历史映射的前提下调用本方法。</p>
     */
    public void notifyRejected(RejectedGroupSend rejected) {
        if (rejected == null || isBlank(rejected.serverMsgId()) || isBlank(rejected.senderId())) {
            return;
        }
        long rejectedAt = System.currentTimeMillis();
        String logicalEventId = MessageSendRejectedProtocol.eventId(rejected.serverMsgId());
        Map<String, Object> payloadMap = MessageSendRejectedProtocol.buildPayloadMap(
                rejected.conversationId(),
                rejected.serverMsgId(),
                rejected.clientMsgId(),
                rejected.senderId(),
                rejected.permission(),
                null,
                rejectedAt);
        String payloadJson;
        try {
            payloadJson = objectMapper.writeValueAsString(payloadMap);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Failed to serialize message send rejected payload", exception);
        }

        List<ConversationControlEvent> persistedEvents = List.of();
        if (controlEventRepository != null) {
            ConversationControlEvent event = new ConversationControlEvent();
            event.setEventId(logicalEventId);
            event.setConversationId(rejected.conversationId());
            event.setType(ControlEventTypeEnum.MESSAGE_SEND_REJECTED);
            event.setTargetUserIds(List.of(rejected.senderId()));
            event.setPayload(payloadJson);
            event.setExpiresAt(rejectedAt + REJECTION_CONTROL_EVENT_TTL_MS);
            List<ConversationControlEvent> saved = controlEventRepository.appendPartitioned(event);
            if (saved != null) {
                persistedEvents = saved;
            }
        }

        if (controlNotificationDispatcher == null) {
            return;
        }
        if (persistedEvents.isEmpty()) {
            dispatchOnlineBestEffort(logicalEventId, rejected, rejectedAt, payloadJson);
            return;
        }
        for (ConversationControlEvent persisted : persistedEvents) {
            if (persisted == null || persisted.getDeliveryState() == ControlEventDeliveryStateEnum.DELIVERED) {
                continue;
            }
            String effectiveEventId = isBlank(persisted.getEventId()) ? logicalEventId : persisted.getEventId();
            boolean accepted = dispatchOnlineBestEffort(effectiveEventId, rejected, rejectedAt, payloadJson);
            if (accepted && controlEventRepository != null && !isBlank(persisted.getEventId())) {
                try {
                    controlEventRepository.markDeliveredDirectly(persisted.getEventId());
                } catch (RuntimeException exception) {
                    log.warn("event=send_rejected_mark_delivered_failed eventId={} conversationId={}",
                            persisted.getEventId(),
                            rejected.conversationId(),
                            SafeLogSanitizer.sanitizeThrowable(exception));
                }
            }
        }
    }

    private boolean dispatchOnlineBestEffort(
            String eventId,
            RejectedGroupSend rejected,
            long rejectedAt,
            String payloadJson) {
        try {
            ServerEnvelope envelope = MessageSendRejectedProtocol.toEnvelope(
                    eventId,
                    rejected.conversationId(),
                    rejected.clientMsgId(),
                    rejected.senderId(),
                    rejected.chatType() == null ? ChatType.GROUP : rejected.chatType(),
                    rejected.groupId(),
                    rejectedAt,
                    payloadJson);
            ControlNotificationReq request = new ControlNotificationReq();
            request.setUserId(rejected.senderId());
            request.setDeliveryId(eventId);
            request.setEnvelope(envelope);
            return controlNotificationDispatcher.dispatch(request);
        } catch (RuntimeException exception) {
            // 在线推送仅作低延迟加速，失败由 ControlEventDeliveryScheduler 与 /control-events 游标兜底收敛。
            log.warn("event=send_rejected_online_dispatch_failed eventId={} conversationId={} serverMsgId={}",
                    eventId,
                    rejected.conversationId(),
                    rejected.serverMsgId(),
                    SafeLogSanitizer.sanitizeThrowable(exception));
            return false;
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    /**
     * 入站后因群权限被拒绝发送的上下文快照。
     */
    public record RejectedGroupSend(
            String conversationId,
            String groupId,
            String serverMsgId,
            String clientMsgId,
            String senderId,
            ChatType chatType,
            GroupSendPermissionCode permission) {
    }
}
