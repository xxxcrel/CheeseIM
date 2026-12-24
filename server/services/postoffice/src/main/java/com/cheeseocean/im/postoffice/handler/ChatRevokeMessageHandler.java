package com.cheeseocean.im.postoffice.handler;

import com.cheeseocean.im.common.api.dto.message.MessageMutationResult;
import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.message.MessageMutationService;
import com.cheeseocean.im.common.api.protocol.ClientEnvelope;
import com.cheeseocean.im.common.api.protocol.ServerEnvelope;
import com.cheeseocean.im.common.api.protocol.proto.ProtoChatRevokeCommand;
import com.cheeseocean.im.postoffice.connection.ConnectionSessionGuard;
import com.cheeseocean.im.postoffice.connection.UserConnection;
import com.google.protobuf.InvalidProtocolBufferException;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 撤回长连接入口。撤回权限、时间窗和幂等性由消息 mutation 服务集中处理。
 *
 * @author xxxcrel
 */
@Component
public class ChatRevokeMessageHandler extends AbstractAuthenticatedCommandHandler {

    @DubboReference(check = false, retries = 0)
    private MessageMutationService messageMutationService;

    public ChatRevokeMessageHandler(ConnectionSessionGuard connectionSessionGuard) {
        super(connectionSessionGuard);
    }

    @Override
    protected HandleResult handleAuthenticated(
            UserConnection connection,
            ClientEnvelope envelope,
            String requestId) throws InvalidProtocolBufferException {
        ProtoChatRevokeCommand command = ProtoChatRevokeCommand.parseFrom(envelope.getBody());
        if (command.getConversationId().isBlank() || command.getServerMsgId().isBlank()) {
            return GatewayErrorMapper.failure(requestId, ErrorCode.INVALID_PARAM);
        }
        MessageMutationResult result = messageMutationService.revoke(
                connection.getUserId(), command.getConversationId(), command.getServerMsgId(), command.getReason());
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
    }

    @Override
    public CommandType getSupportedCommand() {
        return CommandType.CHAT_REVOKE;
    }
}
