package com.cheeseocean.im.postman.service.impl;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.MessageOptions;
import com.cheeseocean.im.common.api.dto.push.OfflinePushReq;
import com.cheeseocean.im.common.api.dto.push.PushResult;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.DeliveryState;
import com.cheeseocean.im.common.api.enums.PushAttemptState;
import com.cheeseocean.im.common.api.enums.PushOutcomeType;
import com.cheeseocean.im.common.api.event.OfflinePushEvent;
import com.cheeseocean.im.common.api.rpc.OfflinePusher;
import com.cheeseocean.im.common.core.util.ConversationIdUtil;
import com.cheeseocean.im.postman.entity.OfflinePushResult;
import com.cheeseocean.im.postman.entity.PushAttempt;
import com.cheeseocean.im.postman.service.OfflinePushService;
import com.cheeseocean.im.postman.service.PushDecisionService;
import com.cheeseocean.im.postman.state.PushStateStore;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * 离线推送编排入口。
 *
 * <p>负责租约申请、规范会话身份（s:/g:/n:/ng:）与 seq 透传、厂商推送调用以及按 ownerToken 围栏提交尝试状态。</p>
 */
@Service
@DubboService(interfaceClass = OfflinePusher.class)
public class MessagePushServiceImpl implements OfflinePusher {

    private static final String INTERNAL_ATTRIBUTE_PREFIX = "_cheeseim_";

    private final OfflinePushService  offlinePushService;
    private final PushDecisionService decisionService;
    private final PushStateStore      pushStateStore;

    public MessagePushServiceImpl(OfflinePushService offlinePushService,
                                  PushDecisionService decisionService,
                                  PushStateStore pushStateStore) {
        this.offlinePushService = offlinePushService;
        this.decisionService = decisionService;
        this.pushStateStore = pushStateStore;
    }

    @Override
    public PushResult pushOffline(OfflinePushReq req) {
        if (req == null || req.getUserId() == null || req.getServerMsgId() == null) {
            return PushResult.terminalFailed(req == null ? null : req.getUserId(), "invalid-request");
        }
        PushDecisionService.PushDecision decision = decisionService.decide(
                pushStateStore.claimPush(req.getServerMsgId(), req.getUserId()));

        if (!decision.shouldPush()) {
            return rejectedResult(req.getUserId(), decision);
        }

        String serverMsgId = req.getServerMsgId();
        String userId = req.getUserId();
        String ownerToken = decision.attempt() == null ? "" : decision.attempt().getOwnerToken();

        OfflinePushResult result;
        try {
            result = offlinePushService.pushMessageToUser(
                    toMessage(req),
                    userId,
                    (settledUserId, lateOutcome, lateError) ->
                            settleAttempt(serverMsgId, settledUserId, ownerToken, lateOutcome, lateError));
        } catch (RuntimeException exception) {
            PushAttemptState settled = pushStateStore.completeRetryableFailure(
                    serverMsgId, userId, ownerToken, exception.getMessage());
            return settled == PushAttemptState.TERMINAL_FAILED
                    ? PushResult.terminalFailed(userId, exception.getMessage())
                    : PushResult.retryableFailed(userId, exception.getMessage());
        }

        if (result == null) {
            PushAttemptState settled = pushStateStore.completeRetryableFailure(
                    serverMsgId, userId, ownerToken, "empty-offline-push-result");
            return settled == PushAttemptState.TERMINAL_FAILED
                    ? PushResult.terminalFailed(userId, "empty-offline-push-result")
                    : PushResult.retryableFailed(userId, "empty-offline-push-result");
        }

        PushOutcomeType outcome = result.outcomeFor(userId);
        String error = result.errorFor(userId);
        return settleAttempt(serverMsgId, userId, ownerToken, outcome, error);
    }

    public PushResult pushOffline(OfflinePushEvent event) {
        return pushOffline(toRequest(event));
    }

    @Override
    public void cancelPending(String serverMsgId, String userId) {
        pushStateStore.cancelAttempt(serverMsgId, userId);
        pushStateStore.recordDeliveryState(serverMsgId, userId, DeliveryState.READ);
    }

    public void recordDeliveryState(String serverMsgId, DeliveryState state) {
        recordDeliveryState(serverMsgId, null, state);
    }

    public void recordDeliveryState(String serverMsgId, String userId, DeliveryState state) {
        String resolvedUserId = userId;
        if (resolvedUserId == null) {
            resolvedUserId = pushStateStore.findAnyAttempt(serverMsgId).map(PushAttempt::getUserId).orElse(null);
        }
        if (resolvedUserId != null) {
            pushStateStore.recordDeliveryState(serverMsgId, resolvedUserId, state);
        }
    }

    public Optional<PushAttempt> findAttempt(String serverMsgId, String userId) {
        return pushStateStore.findAttempt(serverMsgId, userId);
    }

    private PushResult settleAttempt(String serverMsgId,
                                     String userId,
                                     String ownerToken,
                                     PushOutcomeType outcome,
                                     String error) {
        return switch (outcome) {
            case SUCCEEDED -> {
                pushStateStore.completeSuccess(serverMsgId, userId, ownerToken);
                yield PushResult.success(userId, "offline-push");
            }
            case SUPPRESSED -> {
                pushStateStore.completeSkipped(serverMsgId, userId, ownerToken, error);
                yield PushResult.suppressed(userId, error);
            }
            case AMBIGUOUS -> {
                pushStateStore.completeAmbiguous(serverMsgId, userId, ownerToken, error);
                yield PushResult.ambiguous(userId, error);
            }
            case TERMINAL_FAILED -> {
                pushStateStore.completeTerminalFailure(serverMsgId, userId, ownerToken, error);
                yield PushResult.terminalFailed(userId, error);
            }
            case RETRYABLE_FAILED -> {
                PushAttemptState settled = pushStateStore.completeRetryableFailure(
                        serverMsgId, userId, ownerToken, error);
                yield settled == PushAttemptState.TERMINAL_FAILED
                        ? PushResult.terminalFailed(userId, error)
                        : PushResult.retryableFailed(userId, error);
            }
        };
    }

    private PushResult rejectedResult(String userId, PushDecisionService.PushDecision decision) {
        PushOutcomeType outcome = decision.rejectionOutcome();
        if (outcome == null) {
            return PushResult.suppressed(userId, decision.reason());
        }
        return switch (outcome) {
            case SUPPRESSED -> PushResult.suppressed(userId, decision.reason());
            case RETRYABLE_FAILED -> PushResult.retryableFailed(userId, decision.reason());
            case AMBIGUOUS -> PushResult.ambiguous(userId, decision.reason());
            case TERMINAL_FAILED -> PushResult.terminalFailed(userId, decision.reason());
            case SUCCEEDED -> PushResult.success(userId, "offline-push");
        };
    }

    private Message toMessage(OfflinePushReq req) {
        Message message = new Message();
        message.setServerMsgId(req.getServerMsgId());
        message.setSenderId(req.getSenderId());
        message.setReceiverId(req.getUserId());
        message.setSeq(req.getSeq());
        message.setConversationId(req.getConversationId());
        String groupId = (req.getGroupId() != null && !req.getGroupId().isBlank())
                ? req.getGroupId()
                : ConversationIdUtil.extractGroupId(req.getConversationId());
        message.setGroupId(groupId);
        message.setContent(req.getContent() == null ? null : req.getContent().getBytes(StandardCharsets.UTF_8));
        if (req.getContentType() != null) {
            message.setContentType(ContentType.fromCode(req.getContentType()));
        }
        if (req.getSessionType() != null) {
            message.setChatType(ChatType.fromCode(req.getSessionType()));
        } else {
            message.setChatType(ConversationIdUtil.inferChatType(req.getConversationId()));
        }

        Map<String, String> cleanAttributes = new HashMap<>();
        if (req.getExt() != null) {
            for (Map.Entry<String, String> entry : req.getExt().entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null
                        && !entry.getKey().startsWith(INTERNAL_ATTRIBUTE_PREFIX)) {
                    cleanAttributes.put(entry.getKey(), entry.getValue());
                }
            }
        }
        message.setAttributes(cleanAttributes);

        boolean notificationFromExt = req.getExt() != null && req.getExt().containsKey("notification")
                && Boolean.parseBoolean(req.getExt().get("notification"));
        boolean notification = notificationFromExt
                || ConversationIdUtil.isNotificationConversation(req.getConversationId())
                || message.getChatType() == ChatType.NOTIFICATION;
        if (notification || (req.getExt() != null && req.getExt().containsKey("notification"))) {
            MessageOptions options = new MessageOptions();
            options.setNotification(notification);
            message.setOptions(options);
        }
        return message;
    }

    private OfflinePushReq toRequest(OfflinePushEvent event) {
        OfflinePushReq req = new OfflinePushReq();
        req.setUserId(event.getUserId());
        req.setConversationId(event.getConversationId());
        req.setGroupId(ConversationIdUtil.extractGroupId(event.getConversationId()));
        req.setSeq(event.getSeq());
        req.setServerMsgId(event.getServerMsgId());
        req.setContent(event.getContent());
        Map<String, String> ext = new HashMap<>();
        if (event.getAttributes() != null) {
            for (Map.Entry<String, String> entry : event.getAttributes().entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null
                        && !entry.getKey().startsWith(INTERNAL_ATTRIBUTE_PREFIX)) {
                    ext.put(entry.getKey(), entry.getValue());
                }
            }
        }
        boolean notification = event.isNotification()
                || ConversationIdUtil.isNotificationConversation(event.getConversationId());
        ext.put("notification", String.valueOf(notification));
        req.setExt(ext);
        req.setSenderId(event.getSenderId());
        req.setSessionType(event.getSessionType());
        req.setContentType(event.getContentType());
        return req;
    }
}
