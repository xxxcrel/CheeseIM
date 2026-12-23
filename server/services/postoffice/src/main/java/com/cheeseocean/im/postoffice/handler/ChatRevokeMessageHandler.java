package com.cheeseocean.im.postoffice.handler;

import com.cheeseocean.im.common.api.dto.message.MessageMutationResult;
import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.api.message.MessageMutationService;
import com.cheeseocean.im.common.api.protocol.ClientEnvelope;
import com.cheeseocean.im.common.api.protocol.ServerEnvelope;
import com.cheeseocean.im.common.api.protocol.proto.ProtoChatRevokeCommand;
import com.cheeseocean.im.postoffice.auth.ConnectionSessionGuard;
import com.cheeseocean.im.postoffice.connection.UserConnection;
import com.google.protobuf.InvalidProtocolBufferException;
import lombok.RequiredArgsConstructor;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 撤回长连接入口。撤回权限、时间窗和幂等性由消息 mutation 服务集中处理。
 *
 * @author xxxcrel
 */
@Component
@RequiredArgsConstructor
public class ChatRevokeMessageHandler implements MessageHandler {

    private final ConnectionSessionGuard connectionSessionGuard;

    @DubboReference(check = false, retries = 0)
    private MessageMutationService messageMutationService;

    @Override
    public HandleResult handle(UserConnection connection, ClientEnvelope envelope) {
        String requestId = envelope.getRequestId();
        try {
            if (!connection.isAuthenticated()) {
                return GatewayErrorMapper.failure(requestId, ErrorCode.CONNECTION_NOT_AUTHENTICATED);
            }
            try {
                connectionSessionGuard.ensureSessionActive(connection);
            } catch (BusinessException e) {
                return GatewayErrorMapper.sessionFailure(requestId, e);
            }

            ProtoChatRevokeCommand command = ProtoChatRevokeCommand.parseFrom(envelope.getBody());
            if (command.getConversationId().isBlank() || command.getServerMsgId().isBlank()) {
                return GatewayErrorMapper.failure(requestId, ErrorCode.INVALID_PARAM);
            }
            MessageMutationResult result = messageMutationService.revoke(
                    connection.getUserID(), command.getConversationId(), command.getServerMsgId(), command.getReason());
            if (result == null || !result.isSuccess()) {
                return GatewayErrorMapper.failure(requestId, result == null ? 0 : result.getErrorCode());
            }
            return HandleResult.success(ServerEnvelope.of(CommandType.CHAT_REVOKE, requestId, Map.of(
                    "conversationId", result.getConversationId(),
                    "serverMsgId", result.getServerMsgId(),
                    "operatorUserId", result.getOperatorUserId(),
                    "operatorName", result.getOperatorName() == null ? "" : result.getOperatorName(),
                    "targetSenderId", result.getTargetSenderId(),
                    "targetSenderName", result.getTargetSenderName() == null ? "" : result.getTargetSenderName(),
                    "revokedAt", result.getRevokedAt(),
                    "mutationVersion", result.getMutationVersion())));
        } catch (InvalidProtocolBufferException | IllegalArgumentException exception) {
            return GatewayErrorMapper.failure(requestId, ErrorCode.INVALID_PARAM);
        } catch (IllegalStateException exception) {
            return GatewayErrorMapper.failureAndClose(requestId, ErrorCode.INTERNAL_ERROR);
        } catch (Exception exception) {
            return GatewayErrorMapper.failure(requestId, GatewayErrorMapper.mapException(exception));
        }
    }

    @Override
    public CommandType getSupportedCommand() {
        return CommandType.CHAT_REVOKE;
    }
}
