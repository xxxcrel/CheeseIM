package com.cheeseocean.im.postoffice.handler;

import com.cheeseocean.im.common.api.conversation.DeliveryStateService;
import com.cheeseocean.im.common.api.dto.conversation.DeliverySeqUpdate;
import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.api.protocol.ClientEnvelope;
import com.cheeseocean.im.common.api.protocol.ServerEnvelope;
import com.cheeseocean.im.common.api.protocol.proto.ProtoChatDeliveryAckCommand;
import com.cheeseocean.im.postoffice.auth.ConnectionSessionGuard;
import com.cheeseocean.im.postoffice.connection.UserConnection;
import com.google.protobuf.InvalidProtocolBufferException;
import lombok.RequiredArgsConstructor;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 客户端设备批量送达 ACK 入口。
 *
 * @author xxxcrel
 */
@Component
@RequiredArgsConstructor
public class ChatDeliveryMessageHandler implements MessageHandler {

    private final ConnectionSessionGuard sessionGuard;

    @DubboReference(check = false, retries = 0)
    private DeliveryStateService deliveryStateService;

    @Override
    public HandleResult handle(UserConnection connection, ClientEnvelope envelope) {
        String requestId = envelope.getRequestId();
        try {
            if (!connection.isAuthenticated()) {
                return GatewayErrorMapper.failure(requestId, ErrorCode.CONNECTION_NOT_AUTHENTICATED);
            }
            try {
                sessionGuard.ensureSessionActive(connection);
            } catch (BusinessException e) {
                return GatewayErrorMapper.sessionFailure(requestId, e);
            }

            ProtoChatDeliveryAckCommand command = ProtoChatDeliveryAckCommand.parseFrom(envelope.getBody());
            if (command.getConversationId().isBlank() || command.getDeviceId().isBlank()
                    || command.getOpId().isBlank() || command.getMaxDeliveredSeq() <= 0
                    || !command.getDeviceId().equals(connection.getDeviceId())) {
                return GatewayErrorMapper.failure(requestId, ErrorCode.INVALID_PARAM);
            }
            DeliverySeqUpdate update = deliveryStateService.acknowledge(
                    connection.getUserID(),
                    command.getDeviceId(),
                    command.getConversationId(),
                    command.getMaxDeliveredSeq(),
                    command.getOpId());
            if (update == null) {
                return GatewayErrorMapper.failure(requestId, ErrorCode.INVALID_PARAM);
            }
            return HandleResult.success(ServerEnvelope.of(CommandType.CHAT_DELIVERY, requestId, Map.of(
                    "conversationId", update.getConversationId(),
                    "recipientId", update.getRecipientUserId(),
                    "deviceId", update.getDeviceId(),
                    "deliveredSeq", update.getDeliveredSeq(),
                    "updatedAt", System.currentTimeMillis())));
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
        return CommandType.CHAT_DELIVERY;
    }
}
