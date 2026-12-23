package com.cheeseocean.im.postoffice.handler;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.SendMessageReq;
import com.cheeseocean.im.common.api.dto.message.SendMessageResp;
import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.enums.MessageSource;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.api.protocol.ClientEnvelope;
import com.cheeseocean.im.common.api.protocol.ProtoEnvelopeMapper;
import com.cheeseocean.im.common.api.protocol.ServerEnvelope;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageException;
import com.cheeseocean.im.common.core.objectstorage.token.AttachmentTokenSigner;
import com.cheeseocean.im.common.core.util.MediaContentPreviewUtil;
import com.cheeseocean.im.postoffice.auth.ConnectionSessionGuard;
import com.cheeseocean.im.postoffice.config.ServerProperties;
import com.cheeseocean.im.postoffice.connection.UserConnection;
import com.cheeseocean.im.postoffice.send.LocalMessageSendService;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/**
 * 聊天消息处理器。
 * 负责校验客户端上行聊天消息，经 {@link LocalMessageSendService} 异步入队 INGRESS。
 *
 * @author xxxcrel
 */
@Component
public class ChatSendMessageHandler implements AsyncMessageHandler {

    public static final String ATTR_ATTACHMENT_TOKEN = "attachmentToken";

    private static final Logger logger = CommonLoggers.POSTOFFICE;

    private final ConnectionSessionGuard connectionSessionGuard;
    private final ServerProperties.MessageLimitsConfig messageLimits;
    private final LocalMessageSendService localMessageSendService;
    private final AttachmentTokenSigner attachmentTokenSigner;
    private final MeterRegistry meterRegistry;

    public ChatSendMessageHandler(
            ConnectionSessionGuard connectionSessionGuard,
            ServerProperties serverProperties,
            LocalMessageSendService localMessageSendService,
            ObjectProvider<AttachmentTokenSigner> attachmentTokenSignerProvider,
            ObjectProvider<MeterRegistry> meterRegistryProvider) {
        this.connectionSessionGuard = connectionSessionGuard;
        this.messageLimits = serverProperties.getMessageLimits();
        this.localMessageSendService = Objects.requireNonNull(
                localMessageSendService, "localMessageSendService must not be null");
        this.attachmentTokenSigner = attachmentTokenSignerProvider == null
                ? null
                : attachmentTokenSignerProvider.getIfAvailable();
        this.meterRegistry = meterRegistryProvider == null ? null : meterRegistryProvider.getIfAvailable();
    }

    @Override
    public HandleResult handle(UserConnection connection, ClientEnvelope envelope) {
        return handleAsync(connection, envelope).join();
    }

    @Override
    public CompletableFuture<HandleResult> handleAsync(UserConnection connection, ClientEnvelope envelope) {
        String requestId = envelope.getRequestId();
        boolean acquiredInflight = false;
        try {
            if (!connection.isAuthenticated()) {
                return CompletableFuture.completedFuture(
                        GatewayErrorMapper.failure(requestId, ErrorCode.CONNECTION_NOT_AUTHENTICATED));
            }

            try {
                connectionSessionGuard.ensureSessionActive(connection);
            } catch (BusinessException e) {
                return CompletableFuture.completedFuture(GatewayErrorMapper.sessionFailure(requestId, e));
            }

            if (envelope.getBody() == null) {
                return CompletableFuture.completedFuture(
                        GatewayErrorMapper.failure(requestId, ErrorCode.INVALID_PARAM));
            }
            if (envelope.getBody().length > messageLimits.getMaxEnvelopeBodyBytes()) {
                return CompletableFuture.completedFuture(
                        GatewayErrorMapper.failure(requestId, ErrorCode.FRAME_TOO_LARGE));
            }

            Message msgData = parseMessageFromBody(requestId, envelope.getBody(), connection);
            if (msgData == null) {
                return CompletableFuture.completedFuture(
                        GatewayErrorMapper.failure(requestId, ErrorCode.INVALID_PARAM));
            }

            msgData.setGatewayRecvAtMs(envelope.getGatewayRecvAtMs());
            ErrorCode validationError = validateMessage(msgData, connection);
            if (validationError != null) {
                return CompletableFuture.completedFuture(
                        GatewayErrorMapper.failure(requestId, validationError));
            }

            if (!connection.tryAcquireInflightSend(messageLimits.getMaxInflightSendsPerConn())) {
                return CompletableFuture.completedFuture(
                        GatewayErrorMapper.failure(requestId, ErrorCode.RATE_LIMITED));
            }
            acquiredInflight = true;

            SendMessageReq sendReq = new SendMessageReq(msgData);
            CompletableFuture<SendMessageResp> sendFuture = localMessageSendService.sendMessageAsync(sendReq);
            return sendFuture.handle((deliveryResult, throwable) -> {
                try {
                    if (throwable != null) {
                        logger.error("event=chat_send_async_failed requestId={} userId={} connectionId={}",
                                requestId, connection.getUserID(), connection.getConnectionID(),
                                SafeLogSanitizer.sanitizeThrowable(throwable));
                        return GatewayErrorMapper.failure(requestId, GatewayErrorMapper.mapException(throwable));
                    }
                    return buildSendHandleResult(connection, msgData, requestId, deliveryResult);
                } finally {
                    connection.releaseInflightSend();
                }
            });
        } catch (IllegalStateException e) {
            if (acquiredInflight) {
                connection.releaseInflightSend();
            }
            return CompletableFuture.completedFuture(
                    GatewayErrorMapper.failureAndClose(requestId, ErrorCode.INTERNAL_ERROR));
        } catch (Exception e) {
            if (acquiredInflight) {
                connection.releaseInflightSend();
            }
            logger.error("event=chat_send_failed requestId={} userId={} connectionId={}",
                    requestId, connection.getUserID(), connection.getConnectionID(),
                    SafeLogSanitizer.sanitizeThrowable(e));
            return CompletableFuture.completedFuture(
                    GatewayErrorMapper.failure(requestId, GatewayErrorMapper.mapException(e)));
        }
    }

    private HandleResult buildSendHandleResult(
            UserConnection connection,
            Message msgData,
            String requestId,
            SendMessageResp deliveryResult) {
        connection.incrementSendMsg();

        if (deliveryResult == null || !deliveryResult.isAccepted() || deliveryResult.getErrorCode() != 0) {
            int rawCode = deliveryResult == null ? 0 : deliveryResult.getErrorCode();
            ErrorCode errorCode = GatewayErrorMapper.normalizeErrorCode(rawCode);
            if (errorCode == ErrorCode.SERVICE_UNAVAILABLE || errorCode == ErrorCode.INTERNAL_ERROR) {
                logger.warn("event=chat_send_rejected requestId={} userId={} clientMsgId={} errorCode={}",
                        requestId, connection.getUserID(), msgData.getClientMsgId(), errorCode.getCode());
            } else {
                logger.debug("event=chat_send_rejected requestId={} userId={} clientMsgId={} errorCode={}",
                        requestId, connection.getUserID(), msgData.getClientMsgId(), errorCode.getCode());
            }
            return GatewayErrorMapper.failure(requestId, errorCode);
        }

        logger.debug("event=chat_send_accepted requestId={} userId={} clientMsgId={} serverMsgId={}",
                requestId, connection.getUserID(), msgData.getClientMsgId(), deliveryResult.getServerMsgId());

        ServerEnvelope sendMsgRespMsg = ServerEnvelope.chatSendAck(requestId, Map.of(
                "serverMsgID", deliveryResult.getServerMsgId(),
                "clientMsgID", msgData.getClientMsgId(),
                "sendTime", System.currentTimeMillis(),
                "acceptedAt", deliveryResult.getAcceptedAt()
        ));

        return HandleResult.success(sendMsgRespMsg);
    }

    @Override
    public CommandType getSupportedCommand() {
        return CommandType.CHAT_SEND;
    }

    private Message parseMessageFromBody(String requestId, byte[] data, UserConnection connection) {
        try {
            Message message = ProtoEnvelopeMapper.parseMessage(data);
            fillMessageContext(message, connection);
            return message;
        } catch (Exception e) {
            logger.debug("event=chat_send_parse_failed requestId={} length={} exception={}",
                    requestId, data == null ? 0 : data.length, SafeLogSanitizer.exceptionSummary(e));
            return null;
        }
    }

    /**
     * 补齐消息在服务端上下文中可确定的字段。
     */
    private void fillMessageContext(Message message, UserConnection connection) {
        message.setPlatformType(connection.getPlatformType());
        message.setSenderId(connection.getUserID());
        // 以下字段只允许可信服务端生成；客户端不能伪装系统消息或改变历史/投递策略。
        message.setSource(MessageSource.USER);
        message.setOptions(null);
        message.setServerMsgId(null);
        message.setSendTime(null);
        message.setCreateTime(null);
        message.setStatus(null);
        message.setSeq(null);
    }

    private ErrorCode validateMessage(Message message, UserConnection connection) {
        if (message.getClientMsgId() == null || message.getClientMsgId().trim().isEmpty()) {
            return ErrorCode.INVALID_PARAM;
        }
        if (message.getContent() == null || message.getContent().length == 0) {
            return ErrorCode.INVALID_PARAM;
        }
        if (message.getContentType() == null || !isClientSendableContent(message.getContentType())) {
            return ErrorCode.INVALID_PARAM;
        }
        if (message.getChatType() == null) {
            return ErrorCode.INVALID_PARAM;
        }

        switch (message.getChatType()) {
            case PRIVATE -> {
                if (message.getReceiverId() == null || message.getReceiverId().trim().isEmpty()) {
                    return ErrorCode.INVALID_PARAM;
                }
                if (message.getReceiverId().equals(connection.getUserID())) {
                    return ErrorCode.INVALID_PARAM;
                }
            }
            case GROUP -> {
                if (message.getGroupId() == null || message.getGroupId().trim().isEmpty()) {
                    return ErrorCode.INVALID_PARAM;
                }
            }
            default -> {
                return ErrorCode.INVALID_PARAM;
            }
        }

        int maxContentBytes = maxContentBytes(message.getContentType());
        if (message.getContent().length > maxContentBytes) {
            return ErrorCode.FRAME_TOO_LARGE;
        }

        if (message.getContentType().hasAttachment()) {
            return verifyAttachmentTokenLocally(message, connection);
        }

        return null;
    }

    /**
     * 网关侧零 RPC 本地校验富媒体附件发送令牌，验证通过后剥离临时令牌避免落库或透传给接收方。
     */
    private ErrorCode verifyAttachmentTokenLocally(Message message, UserConnection connection) {
        if (attachmentTokenSigner == null || !attachmentTokenSigner.isConfigured()) {
            stripAttachmentTokenAttribute(message);
            return null;
        }
        String attachmentId = MediaContentPreviewUtil.extractJsonField(message.getContent(), "attachmentId");
        if (attachmentId == null) {
            recordAttachmentVerifyMetric("missing_attachment_id");
            return ErrorCode.INVALID_PARAM;
        }
        String token = extractAttachmentToken(message);
        if (token == null) {
            recordAttachmentVerifyMetric("missing_token");
            return ErrorCode.INVALID_PARAM;
        }
        try {
            attachmentTokenSigner.verifyForSend(
                    token,
                    connection.getUserID(),
                    attachmentId,
                    message.getContentType());
            stripAttachmentTokenAttribute(message);
            recordAttachmentVerifyMetric("ok");
            return null;
        } catch (ObjectStorageException ex) {
            recordAttachmentVerifyMetric("rejected");
            return ErrorCode.ACCESS_DENIED;
        }
    }

    private static String extractAttachmentToken(Message message) {
        Map<String, String> attrs = message.getAttributes();
        if (attrs != null) {
            String attrToken = attrs.get(ATTR_ATTACHMENT_TOKEN);
            if (attrToken != null && !attrToken.isBlank()) {
                return attrToken.trim();
            }
        }
        return MediaContentPreviewUtil.extractJsonField(message.getContent(), ATTR_ATTACHMENT_TOKEN);
    }

    private static void stripAttachmentTokenAttribute(Message message) {
        Map<String, String> attrs = message.getAttributes();
        if (attrs != null && attrs.containsKey(ATTR_ATTACHMENT_TOKEN)) {
            Map<String, String> cleaned = new LinkedHashMap<>(attrs);
            cleaned.remove(ATTR_ATTACHMENT_TOKEN);
            message.setAttributes(cleaned);
        }
    }

    private void recordAttachmentVerifyMetric(String result) {
        if (meterRegistry != null) {
            meterRegistry.counter("cheeseim_media_attachment_token_verify_total", "result", result).increment();
        }
    }

    private boolean isClientSendableContent(ContentType contentType) {
        return switch (contentType) {
            case TEXT, IMAGE, VOICE, VIDEO, FILE, LOCATION, CUSTOM -> true;
            default -> false;
        };
    }

    private int maxContentBytes(ContentType contentType) {
        return switch (contentType) {
            case TEXT -> messageLimits.getMaxTextBytes();
            case CUSTOM -> messageLimits.getMaxCustomBytes();
            case IMAGE, VOICE, VIDEO, FILE -> messageLimits.getMaxMediaMetadataBytes();
            default -> messageLimits.getMaxDefaultBytes();
        };
    }
}
