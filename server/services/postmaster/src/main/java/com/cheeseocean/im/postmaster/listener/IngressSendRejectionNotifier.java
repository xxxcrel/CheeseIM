package com.cheeseocean.im.postmaster.listener;

import com.cheeseocean.im.common.api.dispatch.ControlNotificationDispatcher;
import com.cheeseocean.im.common.api.dto.dispatch.ControlNotificationReq;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.enums.GroupSendPermissionCode;
import com.cheeseocean.im.common.api.protocol.MessageSendRejectedProtocol;
import com.cheeseocean.im.common.api.protocol.ServerEnvelope;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
import com.cheeseocean.im.common.core.store.rejection.SendRejectionStore;
import com.cheeseocean.im.common.core.util.ObjectMapperFactory;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.dubbo.config.annotation.DubboReference;
import org.slf4j.Logger;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 群消息入站后权限拒绝的尽力在线通知器。
 *
 * <p>当群消息已通过网关受理（{@code BROKER_ACCEPTED}）但在消费侧权威权限校验被拒、
 * 且不存在已提交历史映射时，直接构造 {@link MessageSendRejectedProtocol} 在线通知并尽力推送给发送者；
 * 在线直推失败仅记录 warn 日志不向上抛出。</p>
 *
 * @author xxxcrel
 */
@Component
public class IngressSendRejectionNotifier {

    private static final Logger log = CommonLoggers.POSTMASTER;

    private final ObjectMapper objectMapper;
    private final SendRejectionStore sendRejectionStore;

    @DubboReference(check = false, retries = 0)
    private ControlNotificationDispatcher controlNotificationDispatcher;

    /**
     * Spring 主注入构造器。
     */
    @Autowired
    public IngressSendRejectionNotifier(
            ObjectMapper objectMapper,
            ObjectProvider<SendRejectionStore> sendRejectionStoreProvider) {
        this(objectMapper, null,
                sendRejectionStoreProvider == null ? null : sendRejectionStoreProvider.getIfAvailable());
    }

    /**
     * 供单测直接注入在线投递器的构造器。
     */
    public IngressSendRejectionNotifier(
            ObjectMapper objectMapper,
            ControlNotificationDispatcher controlNotificationDispatcher) {
        this(objectMapper, controlNotificationDispatcher, null);
    }

    /**
     * 完整构造器，支持注入在线投递器与拒收终态存储。
     */
    public IngressSendRejectionNotifier(
            ObjectMapper objectMapper,
            ControlNotificationDispatcher controlNotificationDispatcher,
            SendRejectionStore sendRejectionStore) {
        this.objectMapper = objectMapper == null ? ObjectMapperFactory.createDefaultMapper() : objectMapper;
        this.controlNotificationDispatcher = controlNotificationDispatcher;
        this.sendRejectionStore = sendRejectionStore;
    }

    /**
     * 尽力向发送者直推一次发送拒绝在线通知。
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

        if (sendRejectionStore != null
                && !isBlank(rejected.conversationId())
                && !isBlank(rejected.clientMsgId())) {
            try {
                ErrorCode errorCode = MessageSendRejectedProtocol.mapErrorCode(rejected.permission());
                sendRejectionStore.recordRejection(
                        rejected.senderId(),
                        rejected.conversationId(),
                        rejected.clientMsgId(),
                        rejected.serverMsgId(),
                        errorCode.getCode(),
                        rejectedAt);
            } catch (RuntimeException exception) {
                log.warn("event=send_rejected_store_write_failed eventId={} conversationId={} serverMsgId={}",
                        logicalEventId,
                        rejected.conversationId(),
                        rejected.serverMsgId(),
                        SafeLogSanitizer.sanitizeThrowable(exception));
            }
        }

        if (controlNotificationDispatcher == null) {
            return;
        }
        dispatchOnlineBestEffort(logicalEventId, rejected, rejectedAt, payloadJson);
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
