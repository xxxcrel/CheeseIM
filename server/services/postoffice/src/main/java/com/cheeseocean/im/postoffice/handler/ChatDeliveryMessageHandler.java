package com.cheeseocean.im.postoffice.handler;

import com.cheeseocean.im.common.api.conversation.DeliveryStateService;
import com.cheeseocean.im.common.api.dto.conversation.DeliveryAckCommand;
import com.cheeseocean.im.common.api.dto.conversation.DeliverySeqUpdate;
import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.api.protocol.ClientEnvelope;
import com.cheeseocean.im.common.api.protocol.ServerEnvelope;
import com.cheeseocean.im.common.api.protocol.proto.ProtoChatDeliveryAckCommand;
import com.cheeseocean.im.common.core.util.ConversationIdUtil;
import com.cheeseocean.im.postoffice.config.PostOfficeProperties;
import com.cheeseocean.im.postoffice.connection.ConnectionSessionGuard;
import com.cheeseocean.im.postoffice.connection.UserConnection;
import com.google.protobuf.InvalidProtocolBufferException;
import jakarta.annotation.PreDestroy;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * 客户端设备批量送达 ACK 入口。
 *
 * <p>认证、会话复核、Protobuf 解析、设备归属与规范单聊参与校验以及单连接在途状态限流均按请求独立完成，
 * 随后在开启状态微批时经 {@link StatusReceiptBatcher} 按位置 1:1 异步合批调用
 * {@link DeliveryStateService#acknowledgeBatch(List)}。</p>
 *
 * @author xxxcrel
 */
@Component
public class ChatDeliveryMessageHandler implements AsyncMessageHandler {

    private final ConnectionSessionGuard connectionSessionGuard;
    private final PostOfficeProperties.MessageLimitsConfig messageLimits;
    private final boolean batchEnabled;
    private final StatusReceiptBatcher<DeliveryAckCommand, DeliverySeqUpdate> batcher;

    @DubboReference(check = false, retries = 0)
    private DeliveryStateService deliveryStateService;

    @Autowired
    public ChatDeliveryMessageHandler(
            ConnectionSessionGuard connectionSessionGuard,
            PostOfficeProperties serverProperties) {
        this.connectionSessionGuard = connectionSessionGuard;
        PostOfficeProperties effectiveProperties = serverProperties == null
                ? new PostOfficeProperties()
                : serverProperties;
        this.messageLimits = effectiveProperties.getMessageLimits();
        PostOfficeProperties.BusinessConfig business = effectiveProperties.getBusiness();
        this.batchEnabled = business.isStatusBatchEnabled();
        this.batcher = this.batchEnabled
                ? new StatusReceiptBatcher<>(
                        "delivery",
                        business.getStatusBatchSize(),
                        business.getStatusBatchLingerMs(),
                        business.getStatusBatchQueueCapacity(),
                        business.getStatusBatchMaxInflight(),
                        business.getStatusBatchMaxWaitMs(),
                        this::invokeAcknowledgeBatch)
                : null;
    }

    public ChatDeliveryMessageHandler(ConnectionSessionGuard sessionGuard) {
        this.connectionSessionGuard = sessionGuard;
        this.messageLimits = new PostOfficeProperties.MessageLimitsConfig();
        this.batchEnabled = false;
        this.batcher = null;
    }

    @PreDestroy
    public void shutdown() {
        if (batcher != null) {
            batcher.shutdown();
        }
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
            ProtoChatDeliveryAckCommand command = ProtoChatDeliveryAckCommand.parseFrom(envelope.getBody());
            String userId = connection.getUserId();
            String conversationId = command.getConversationId();
            if (command.getDeviceId().isBlank() || command.getOpId().isBlank()
                    || command.getMaxDeliveredSeq() <= 0
                    || !command.getDeviceId().equals(connection.getDeviceId())
                    || !isCanonicalPrivateParticipant(userId, conversationId)) {
                return CompletableFuture.completedFuture(
                        GatewayErrorMapper.failure(requestId, ErrorCode.INVALID_PARAM));
            }

            if (!connection.tryAcquireInflightStatus(messageLimits.getMaxInflightStatusPerConn())) {
                return CompletableFuture.completedFuture(
                        GatewayErrorMapper.failure(requestId, ErrorCode.RATE_LIMITED));
            }
            acquiredInflight = true;

            if (!batchEnabled || batcher == null) {
                DeliverySeqUpdate update = deliveryStateService.acknowledge(
                        userId,
                        command.getDeviceId(),
                        conversationId,
                        command.getMaxDeliveredSeq(),
                        command.getOpId());
                acquiredInflight = false;
                connection.releaseInflightStatus();
                return CompletableFuture.completedFuture(toHandleResult(requestId, update));
            }

            DeliveryAckCommand ackCommand = new DeliveryAckCommand(
                    userId,
                    command.getDeviceId(),
                    conversationId,
                    command.getMaxDeliveredSeq(),
                    command.getOpId());
            CompletableFuture<DeliverySeqUpdate> batchFuture = batcher.submit(ackCommand);
            acquiredInflight = false;
            return batchFuture.handle((update, throwable) -> {
                try {
                    if (throwable != null) {
                        return GatewayErrorMapper.failure(requestId, GatewayErrorMapper.mapException(throwable));
                    }
                    return toHandleResult(requestId, update);
                } finally {
                    connection.releaseInflightStatus();
                }
            });
        } catch (InvalidProtocolBufferException | IllegalArgumentException exception) {
            if (acquiredInflight) {
                connection.releaseInflightStatus();
            }
            return CompletableFuture.completedFuture(
                    GatewayErrorMapper.failure(requestId, ErrorCode.INVALID_PARAM));
        } catch (IllegalStateException exception) {
            if (acquiredInflight) {
                connection.releaseInflightStatus();
            }
            return CompletableFuture.completedFuture(
                    GatewayErrorMapper.failureAndClose(requestId, ErrorCode.INTERNAL_ERROR));
        } catch (Exception exception) {
            if (acquiredInflight) {
                connection.releaseInflightStatus();
            }
            return CompletableFuture.completedFuture(
                    GatewayErrorMapper.failure(requestId, GatewayErrorMapper.mapException(exception)));
        }
    }

    private List<DeliverySeqUpdate> invokeAcknowledgeBatch(List<DeliveryAckCommand> commands) {
        if (deliveryStateService == null) {
            throw new IllegalStateException("deliveryStateService not available");
        }
        return deliveryStateService.acknowledgeBatch(commands);
    }

    private static HandleResult toHandleResult(String requestId, DeliverySeqUpdate update) {
        if (update == null) {
            return GatewayErrorMapper.failure(requestId, ErrorCode.INVALID_PARAM);
        }
        return HandleResult.success(ServerEnvelope.of(CommandType.CHAT_DELIVERY, requestId, Map.of(
                "conversationId", update.getConversationId(),
                "recipientId", update.getRecipientUserId(),
                "deviceId", update.getDeviceId(),
                "deliveredSeq", update.getDeliveredSeq(),
                "updatedAt", System.currentTimeMillis())));
    }

    private static boolean isCanonicalPrivateParticipant(String userId, String conversationId) {
        if (userId == null || userId.isBlank() || conversationId == null || conversationId.isBlank()) {
            return false;
        }
        String peerUserId = ConversationIdUtil.peerUser(conversationId, userId);
        return peerUserId != null
                && !peerUserId.isBlank()
                && conversationId.equals(ConversationIdUtil.single(userId, peerUserId));
    }

    @Override
    public CommandType getSupportedCommand() {
        return CommandType.CHAT_DELIVERY;
    }
}
