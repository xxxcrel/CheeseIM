package com.cheeseocean.im.postoffice.handler;

import com.cheeseocean.im.common.api.conversation.ReadStateService;
import com.cheeseocean.im.common.api.dto.conversation.ReadSeqUpdate;
import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.protocol.ClientEnvelope;
import com.cheeseocean.im.common.api.protocol.ServerEnvelope;
import com.cheeseocean.im.common.api.protocol.proto.ProtoChatReadCommand;
import com.cheeseocean.im.postoffice.connection.ConnectionSessionGuard;
import com.cheeseocean.im.postoffice.connection.UserConnection;
import com.google.protobuf.InvalidProtocolBufferException;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 已读位点长连接入口。网关只负责认证与协议解析，单调推进等领域规则由共享服务保证。
 *
 * @author xxxcrel
 */
@Component
public class ChatReadMessageHandler extends AbstractAuthenticatedCommandHandler {

    @DubboReference(check = false, retries = 0)
    private ReadStateService readStateService;

    public ChatReadMessageHandler(ConnectionSessionGuard connectionSessionGuard) {
        super(connectionSessionGuard);
    }

    @Override
    protected HandleResult handleAuthenticated(
            UserConnection connection,
            ClientEnvelope envelope,
            String requestId) throws InvalidProtocolBufferException {
        ProtoChatReadCommand command = ProtoChatReadCommand.parseFrom(envelope.getBody());
        if (command.getConversationId().isBlank() || command.getReadSeq() < 0) {
            return GatewayErrorMapper.failure(requestId, ErrorCode.INVALID_PARAM);
        }
        ReadSeqUpdate update = readStateService.acknowledge(
                connection.getUserId(), command.getConversationId(), command.getReadSeq());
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
