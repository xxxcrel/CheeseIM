package com.cheeseocean.im.postoffice.handler;

import com.cheeseocean.im.common.api.conversation.TypingStateService;
import com.cheeseocean.im.common.api.dto.conversation.TypingSignal;
import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.enums.TypingActionEnum;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.api.protocol.ClientEnvelope;
import com.cheeseocean.im.common.api.protocol.ServerEnvelope;
import com.cheeseocean.im.common.api.protocol.proto.ProtoChatTypingCommand;
import com.cheeseocean.im.postoffice.auth.ConnectionSessionGuard;
import com.cheeseocean.im.postoffice.connection.UserConnection;
import com.google.protobuf.InvalidProtocolBufferException;
import lombok.RequiredArgsConstructor;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 输入中长连接入口。
 *
 * <p>只解析 typed 控制命令并调用共享服务，绝不转换为普通 {@code ChatMessage}。
 *
 * @author xxxcrel
 */
@Component
@RequiredArgsConstructor
public class ChatTypingMessageHandler implements MessageHandler {

    private final ConnectionSessionGuard connectionSessionGuard;

    @DubboReference(check = false, retries = 0)
    private TypingStateService typingStateService;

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

            ProtoChatTypingCommand command = ProtoChatTypingCommand.parseFrom(envelope.getBody());
            TypingActionEnum action = TypingActionEnum.fromCode(command.getAction());
            if (command.getConversationId().isBlank()) {
                return GatewayErrorMapper.failure(requestId, ErrorCode.INVALID_PARAM);
            }
            TypingSignal signal = typingStateService.publish(
                    connection.getUserID(), command.getConversationId(), action, command.getTtlSeconds());
            if (signal == null) {
                return GatewayErrorMapper.failure(requestId, ErrorCode.CONVERSATION_ACCESS_DENIED);
            }
            return HandleResult.success(ServerEnvelope.of(CommandType.CHAT_TYPING, requestId, Map.of(
                    "conversationId", signal.getConversationId(),
                    "senderId", signal.getSenderId(),
                    "action", signal.getAction().getCode(),
                    "expiresAt", signal.getExpiresAt())));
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
        return CommandType.CHAT_TYPING;
    }
}
