package com.cheeseocean.im.postbook.service.conversation;

import com.cheeseocean.im.common.api.business.domain.ConversationControlEvent;
import com.cheeseocean.im.common.api.dto.dispatch.ControlNotificationReq;
import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.enums.ControlEventDeliveryStateEnum;
import com.cheeseocean.im.common.api.enums.ControlEventTypeEnum;
import com.cheeseocean.im.common.api.protocol.ServerEnvelope;
import com.cheeseocean.im.common.api.dispatch.ControlNotificationDispatcher;
import com.cheeseocean.im.common.core.business.repository.ConversationControlEventRepository;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * 会话控制事件（已读/送达）统一 outbox 落库与在线快路径派发器。
 *
 * <p>集中维护分区追加、已 {@code DELIVERED} 跳过、在线派发及全目标成功后 CAS 标记
 * {@code DELIVERED}，避免 {@link ReadStateServiceImpl} 与 {@link DeliveryStateServiceImpl} 各自重复编排。</p>
 *
 * @author xxxcrel
 */
final class ConversationControlEventPublisher {

    private ConversationControlEventPublisher() {
    }

    static void publish(
            ConversationControlEventRepository controlEventRepository,
            ObjectMapper objectMapper,
            ControlNotificationDispatcher dispatcher,
            String conversationId,
            String stableEventId,
            ControlEventTypeEnum eventType,
            CommandType commandType,
            List<String> targetUserIds,
            Map<String, Object> body,
            long expiresAtMillis,
            boolean propagateOutboxFailure) {
        publish(controlEventRepository, objectMapper, dispatcher, conversationId, stableEventId,
                eventType, commandType, targetUserIds, body, expiresAtMillis, propagateOutboxFailure, null);
    }

    static void publish(
            ConversationControlEventRepository controlEventRepository,
            ObjectMapper objectMapper,
            ControlNotificationDispatcher dispatcher,
            String conversationId,
            String stableEventId,
            ControlEventTypeEnum eventType,
            CommandType commandType,
            List<String> targetUserIds,
            Map<String, Object> body,
            long expiresAtMillis,
            boolean propagateOutboxFailure,
            Consumer<String> deliveredMarker) {
        List<ConversationControlEvent> events = appendOutbox(
                controlEventRepository,
                objectMapper,
                conversationId,
                stableEventId,
                eventType,
                targetUserIds,
                body,
                expiresAtMillis,
                propagateOutboxFailure);
        if (dispatcher == null) {
            return;
        }
        if (events.isEmpty()) {
            dispatchTargets(dispatcher, commandType, targetUserIds, stableEventId, body);
            return;
        }
        for (ConversationControlEvent event : events) {
            if (event.getDeliveryState() == ControlEventDeliveryStateEnum.DELIVERED) {
                continue;
            }
            boolean allAccepted = dispatchTargets(
                    dispatcher, commandType, event.getTargetUserIds(), event.getEventId(), body);
            if (allAccepted) {
                try {
                    if (deliveredMarker != null) {
                        deliveredMarker.accept(event.getEventId());
                    } else if (controlEventRepository != null) {
                        controlEventRepository.markDeliveredDirectly(event.getEventId());
                    }
                } catch (RuntimeException ignored) {
                    // 标记失败保留 PENDING，由补偿调度器去重收口。
                }
            }
        }
    }

    private static List<ConversationControlEvent> appendOutbox(
            ConversationControlEventRepository controlEventRepository,
            ObjectMapper objectMapper,
            String conversationId,
            String stableEventId,
            ControlEventTypeEnum eventType,
            List<String> targetUserIds,
            Map<String, Object> body,
            long expiresAtMillis,
            boolean propagateFailure) {
        if (controlEventRepository == null || objectMapper == null) {
            return List.of();
        }
        try {
            String serializedBody = objectMapper.writeValueAsString(body);
            ConversationControlEvent event = new ConversationControlEvent();
            event.setEventId(stableEventId);
            event.setConversationId(conversationId);
            event.setType(eventType);
            event.setTargetUserIds(targetUserIds);
            event.setPayload(serializedBody);
            event.setExpiresAt(expiresAtMillis);
            List<ConversationControlEvent> events = controlEventRepository.appendPartitioned(event);
            return events == null ? List.of() : events;
        } catch (RuntimeException ex) {
            if (propagateFailure) {
                throw ex;
            }
            return List.of();
        } catch (Exception ex) {
            if (propagateFailure) {
                throw new IllegalStateException("Failed to serialize control event payload", ex);
            }
            return List.of();
        }
    }

    private static boolean dispatchTargets(
            ControlNotificationDispatcher dispatcher,
            CommandType commandType,
            List<String> targetUserIds,
            String deliveryId,
            Map<String, Object> body) {
        if (targetUserIds == null || targetUserIds.isEmpty()) {
            return false;
        }
        ServerEnvelope envelope = ServerEnvelope.of(commandType, deliveryId, body);
        List<ControlNotificationReq> requests = new ArrayList<>(targetUserIds.size());
        for (String userId : targetUserIds) {
            if (userId != null && !userId.isBlank()) {
                ControlNotificationReq request = new ControlNotificationReq();
                request.setUserId(userId);
                request.setEnvelope(envelope);
                request.setDeliveryId(deliveryId);
                requests.add(request);
            }
        }
        if (requests.isEmpty()) {
            return false;
        }
        if (requests.size() > 1) {
            try {
                List<Boolean> batchResults = dispatcher.dispatchBatch(requests);
                if (batchResults != null && batchResults.size() == requests.size()) {
                    boolean allAccepted = true;
                    for (Boolean accepted : batchResults) {
                        allAccepted &= Boolean.TRUE.equals(accepted);
                    }
                    return allAccepted;
                }
            } catch (RuntimeException ignored) {
                return false;
            }
        }
        boolean allAccepted = true;
        for (ControlNotificationReq request : requests) {
            try {
                allAccepted &= dispatcher.dispatch(request);
            } catch (RuntimeException ignored) {
                allAccepted = false;
            }
        }
        return allAccepted;
    }
}
