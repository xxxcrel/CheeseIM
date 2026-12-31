package com.cheeseocean.im.postoffice.handler;

import com.cheeseocean.im.common.api.conversation.ReadStateService;
import com.cheeseocean.im.common.api.dto.conversation.ReadAckCommand;
import com.cheeseocean.im.common.api.dto.conversation.ReadSeqUpdate;
import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.api.protocol.ClientEnvelope;
import com.cheeseocean.im.common.api.protocol.ServerEnvelope;
import com.cheeseocean.im.common.api.protocol.proto.ProtoChatReadCommand;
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
 * 已读位点长连接入口。网关只负责认证、协议解析、单连接在途状态限流与有界异步微批聚合，
 * 单调推进等领域规则由共享服务保证。
 *
 * @author xxxcrel
 */
@Component
public class ChatReadMessageHandler implements AsyncMessageHandler {

    private final ConnectionSessionGuard connectionSessionGuard;
    private final PostOfficeProperties.MessageLimitsConfig messageLimits;
    private final boolean batchEnabled;
    private final StatusReceiptBatcher<ReadAckCommand, ReadSeqUpdate> batcher;

    @DubboReference(check = false, retries = 0)
    private ReadStateService readStateService;

    @Autowired
    public ChatReadMessageHandler(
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
                        "read",
                        business.getStatusBatchSize(),
                        business.getStatusBatchLingerMs(),
                        business.getStatusBatchQueueCapacity(),
                        business.getStatusBatchMaxInflight(),
                        business.getStatusBatchMaxWaitMs(),
                        this::invokeAcknowledgeBatch)
                : null;
    }

    public ChatReadMessageHandler(ConnectionSessionGuard connectionSessionGuard) {
        this.connectionSessionGuard = connectionSessionGuard;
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
            ProtoChatReadCommand command = ProtoChatReadCommand.parseFrom(envelope.getBody());
            if (command.getConversationId().isBlank() || command.getReadSeq() <= 0) {
                return CompletableFuture.completedFuture(
                        GatewayErrorMapper.failure(requestId, ErrorCode.INVALID_PARAM));
            }

            if (!connection.tryAcquireInflightStatus(messageLimits.getMaxInflightStatusPerConn())) {
                return CompletableFuture.completedFuture(
                        GatewayErrorMapper.failure(requestId, ErrorCode.RATE_LIMITED));
            }
            acquiredInflight = true;

            if (!batchEnabled || batcher == null) {
                ReadSeqUpdate update = readStateService.acknowledge(
                        connection.getUserId(), command.getConversationId(), command.getReadSeq());
                acquiredInflight = false;
                connection.releaseInflightStatus();
                return CompletableFuture.completedFuture(toHandleResult(requestId, update));
            }

            ReadAckCommand ackCommand = new ReadAckCommand(
                    connection.getUserId(),
                    command.getConversationId(),
                    command.getReadSeq());
            CompletableFuture<ReadSeqUpdate> batchFuture = batcher.submit(ackCommand);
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

    private List<ReadSeqUpdate> invokeAcknowledgeBatch(List<ReadAckCommand> commands) {
        if (readStateService == null) {
            throw new IllegalStateException("readStateService not available");
        }
        return readStateService.acknowledgeBatch(commands);
    }

    private static HandleResult toHandleResult(String requestId, ReadSeqUpdate update) {
        if (update == null) {
            return GatewayErrorMapper.failure(requestId, ErrorCode.INVALID_PARAM);
        }
        return HandleResult.success(ServerEnvelope.of(CommandType.CHAT_READ, requestId, Map.of(
                "conversationId", update.getConversationId(),
                "readerId", update.getReaderUserId(),
                "readSeq", update.getReadSeq(),
                "updatedAt", System.currentTimeMillis())));
    }

    @Override
    public CommandType getSupportedCommand() {
        return CommandType.CHAT_READ;
    }
}
