package com.cheeseocean.im.postoffice.handler;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.SendMessageReq;
import com.cheeseocean.im.common.api.dto.message.SendMessageResp;
import com.cheeseocean.im.common.api.protocol.ClientEnvelope;
import com.cheeseocean.im.common.api.protocol.ProtoEnvelopeMapper;
import com.cheeseocean.im.common.api.protocol.ServerEnvelope;
import com.cheeseocean.im.common.api.rpc.MessageSender;
import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.MessageSource;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.postoffice.auth.ConnectionSessionGuard;
import com.cheeseocean.im.postoffice.connection.ConnectionContext;
import com.cheeseocean.im.postoffice.connection.UserConnection;
import com.cheeseocean.im.postoffice.config.ServerProperties;
import com.cheeseocean.im.postoffice.send.LocalMessageSendService;
import org.apache.dubbo.config.annotation.DubboReference;
import org.slf4j.Logger;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * 聊天消息处理器
 * 处理客户端发送的聊天消息，调用postbox服务进行消息处理
 *
 * @author xxxcrel
 */
@Component
public class ChatMessageHandler implements AsyncMessageHandler {

    private static final Logger logger = CommonLoggers.POSTOFFICE;

    @DubboReference(check = false, retries = 0)
    private MessageSender messageSender;

    private final ConnectionSessionGuard connectionSessionGuard;
    private final ServerProperties.MessageLimitsConfig messageLimits;
    private final LocalMessageSendService localMessageSendService;

    @Autowired
    public ChatMessageHandler(
            ConnectionSessionGuard connectionSessionGuard,
            ServerProperties serverProperties,
            ObjectProvider<LocalMessageSendService> localMessageSendServiceProvider) {
        this(connectionSessionGuard, serverProperties, localMessageSendServiceProvider.getIfAvailable());
    }

    public ChatMessageHandler(ConnectionSessionGuard connectionSessionGuard, ServerProperties serverProperties) {
        this(connectionSessionGuard, serverProperties, (LocalMessageSendService) null);
    }

    public ChatMessageHandler(
            ConnectionSessionGuard connectionSessionGuard,
            ServerProperties serverProperties,
            LocalMessageSendService localMessageSendService) {
        this.connectionSessionGuard = connectionSessionGuard;
        this.messageLimits = serverProperties.getMessageLimits();
        this.localMessageSendService = localMessageSendService;
    }

    @Override
    public HandleResult handle(UserConnection connection, ClientEnvelope envelope) {
        return handleAsync(connection, envelope).join();
    }

    @Override
    public CompletableFuture<HandleResult> handleAsync(UserConnection connection, ClientEnvelope envelope) {
        String operationID = envelope.getRequestId();
        boolean acquiredInflight = false;
        try {
            // 检查用户是否已认证
            if (!connection.isAuthenticated()) {
                ServerEnvelope errorResp = ServerEnvelope.error(operationID, 403, "用户未认证，无法发送消息");
                return CompletableFuture.completedFuture(HandleResult.failure("用户未认证", errorResp));
            }

            ConnectionContext context = connection.getContext();
            if (context == null || !context.isAuthenticated()) {
                ServerEnvelope errorResp = ServerEnvelope.error(operationID, 403, "连接上下文无效");
                return CompletableFuture.completedFuture(HandleResult.failure("连接上下文无效", errorResp));
            }

            connectionSessionGuard.ensureSessionActive(connection);

            // 检查消息数据
            if (envelope.getBody() == null) {
                ServerEnvelope errorResp = ServerEnvelope.error(operationID, 400, "消息数据不能为空");
                return CompletableFuture.completedFuture(HandleResult.failure("消息数据不能为空", errorResp));
            }
            if (envelope.getBody().length > messageLimits.getMaxEnvelopeBodyBytes()) {
                ServerEnvelope errorResp = ServerEnvelope.error(operationID, 413, "消息帧超过允许大小");
                return CompletableFuture.completedFuture(HandleResult.failure("消息帧超过允许大小", errorResp));
            }

            // 解析消息数据
            Message msgData = parseMessageFromBody(envelope.getBody(), connection);
            if (msgData == null) {
                ServerEnvelope errorResp = ServerEnvelope.error(operationID, 400, "消息数据格式错误");
                return CompletableFuture.completedFuture(HandleResult.failure("消息数据格式错误", errorResp));
            }

            // 验证消息参数
            String validationError = validateMessage(msgData, connection);
            if (validationError != null) {
                ServerEnvelope errorResp = ServerEnvelope.error(operationID, 400, validationError);
                return CompletableFuture.completedFuture(HandleResult.failure(validationError, errorResp));
            }

            if (!connection.tryAcquireInflightSend(messageLimits.getMaxInflightSendsPerConn())) {
                ServerEnvelope errorResp = ServerEnvelope.error(operationID, 429, "发送并发超限，请稍后重试");
                return CompletableFuture.completedFuture(HandleResult.failure("发送并发超限", errorResp));
            }
            acquiredInflight = true;

            SendMessageReq sendReq = new SendMessageReq(msgData);
            if (localMessageSendService != null) {
                CompletableFuture<SendMessageResp> sendFuture = localMessageSendService.sendMessageAsync(sendReq);
                return sendFuture.handle((deliveryResult, throwable) -> {
                    try {
                        if (throwable != null) {
                            logger.error("Failed to handle async chat message: userID={}, connectionID={}",
                                    connection.getUserID(), connection.getConnectionID(), throwable);
                            ServerEnvelope errorResp = ServerEnvelope.error(operationID, 500, "消息处理失败");
                            return HandleResult.failure("消息处理失败", errorResp);
                        }
                        return buildSendHandleResult(connection, context, msgData, operationID, deliveryResult);
                    } finally {
                        connection.releaseInflightSend();
                    }
                });
            }

            try {
                SendMessageResp deliveryResult = messageSender.sendMessage(sendReq);
                return CompletableFuture.completedFuture(
                        buildSendHandleResult(connection, context, msgData, operationID, deliveryResult));
            } finally {
                connection.releaseInflightSend();
                acquiredInflight = false;
            }
        } catch (IllegalStateException e) {
            if (acquiredInflight) {
                connection.releaseInflightSend();
            }
            ServerEnvelope errorResp = ServerEnvelope.error(operationID, 403, e.getMessage());
            return CompletableFuture.completedFuture(HandleResult.failureAndClose(e.getMessage(), errorResp));
        } catch (Exception e) {
            if (acquiredInflight) {
                connection.releaseInflightSend();
            }
            logger.error("Failed to handle chat message: userID={}, connectionID={}",
                    connection.getUserID(), connection.getConnectionID(), e);

            ServerEnvelope errorResp = ServerEnvelope.error(operationID, 500, "消息处理失败");
            return CompletableFuture.completedFuture(HandleResult.failure("消息处理失败", errorResp));
        }
    }

    private HandleResult buildSendHandleResult(
            UserConnection connection,
            ConnectionContext context,
            Message msgData,
            String operationID,
            SendMessageResp deliveryResult) {
        // 更新连接统计
        connection.incrementSendMsg();

        // 检查发送结果
        if (deliveryResult == null || !deliveryResult.isAccepted()) {
            logger.warn("Message send failed: userID={}, clientMsgID={}",
                    connection.getUserID(), msgData.getClientMsgId());

            int errorCode = deliveryResult == null || deliveryResult.getErrorCode() <= 0
                    ? 1004 : deliveryResult.getErrorCode();
            String errorMessage = deliveryResult == null || deliveryResult.getErrorMessage() == null
                    ? "消息发送失败" : deliveryResult.getErrorMessage();
            ServerEnvelope errorResp = ServerEnvelope.error(operationID, errorCode, errorMessage);
            return HandleResult.failure(errorMessage, errorResp);
        }

        logger.debug("Message accepted successfully: userID={}, clientMsgID={}, serverMsgID={}",
                context.getUserId(), msgData.getClientMsgId(), deliveryResult.getServerMsgId());

        // 创建发送消息响应
        ServerEnvelope sendMsgRespMsg = ServerEnvelope.chatSendAck(operationID, Map.of(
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

    /**
     * 解析聊天请求数据
     */
    private Message parseMessageFromBody(byte[] data, UserConnection connection) {
        try {
            Message message = ProtoEnvelopeMapper.parseMessage(data);
            fillMessageContext(message, connection);
            return message;
        } catch (Exception e) {
            logger.error("Failed to parse chat request data: {}", data, e);
            return null;
        }
    }

    /**
     * 补齐消息在服务端上下文中可确定的字段。
     */
    private void fillMessageContext(Message message, UserConnection connection) {
        ConnectionContext context = connection.getContext();
        if (context != null && context.getPlatformCode() != null) {
            message.setPlatformType(context.getPlatformCode());
        } else {
            message.setPlatformType(connection.getPlatformType());
        }
        message.setSenderId(context != null && context.getUserId() != null ? context.getUserId() : connection.getUserID());
        // 以下字段只允许可信服务端生成；客户端不能伪装系统消息或改变历史/投递策略。
        message.setSource(MessageSource.USER);
        message.setOptions(null);
        message.setServerMsgId(null);
        message.setSendTime(null);
        message.setCreateTime(null);
        message.setStatus(null);
        message.setSeq(null);
    }

    /**
     * 验证消息参数
     */
    private String validateMessage(Message message, UserConnection connection) {
        // 检查客户端消息ID
        if (message.getClientMsgId() == null || message.getClientMsgId().trim().isEmpty()) {
            return "客户端消息ID不能为空";
        }

        // 检查消息内容
        if (message.getContent() == null || message.getContent().length == 0) {
            return "消息内容不能为空";
        }

        // 检查消息类型
        if (message.getContentType() == null) {
            return "消息类型无效";
        }
        if (message.getContentType() == ContentType.READ_RECEIPT) {
            return "普通消息已读回执已废弃，请使用 CHAT_READ";
        }
        if (!isClientSendableContent(message.getContentType())) {
            return "客户端不能发送该消息类型";
        }

        // 检查会话类型
        if (message.getChatType() == null) {
            return "会话类型无效";
        }

        // 根据会话类型验证接收者信息
        switch (message.getChatType()) {
            case PRIVATE: // 单聊
                if (message.getReceiverId() == null || message.getReceiverId().trim().isEmpty()) {
                    return "单聊消息接收者ID不能为空";
                }
                if (message.getReceiverId().equals(connection.getUserID())) {
                    return "不能给自己发送消息";
                }
                break;

            case GROUP: // 群聊
                if (message.getGroupId() == null || message.getGroupId().trim().isEmpty()) {
                    return "群聊消息群组ID不能为空";
                }
                break;

            default:
                return "不支持的会话类型: " + message.getChatType();
        }

        int maxContentBytes = maxContentBytes(message.getContentType());
        if (message.getContent().length > maxContentBytes) {
            return "消息内容超过允许大小: " + maxContentBytes + " bytes";
        }

        return null; // 验证通过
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
