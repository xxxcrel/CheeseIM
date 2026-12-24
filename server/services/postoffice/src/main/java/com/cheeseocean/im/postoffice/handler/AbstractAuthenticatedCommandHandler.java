package com.cheeseocean.im.postoffice.handler;

import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.api.protocol.ClientEnvelope;
import com.cheeseocean.im.postoffice.connection.ConnectionSessionGuard;
import com.cheeseocean.im.postoffice.connection.UserConnection;
import com.google.protobuf.InvalidProtocolBufferException;

/**
 * 已认证控制命令处理器公共基类，统一会话认证检查、租约复核与标准三层异常映射。
 *
 * @author xxxcrel
 */
public abstract class AbstractAuthenticatedCommandHandler implements MessageHandler {

    private final ConnectionSessionGuard connectionSessionGuard;

    protected AbstractAuthenticatedCommandHandler(ConnectionSessionGuard connectionSessionGuard) {
        this.connectionSessionGuard = connectionSessionGuard;
    }

    @Override
    public final HandleResult handle(UserConnection connection, ClientEnvelope envelope) {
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
            return handleAuthenticated(connection, envelope, requestId);
        } catch (InvalidProtocolBufferException | IllegalArgumentException exception) {
            return GatewayErrorMapper.failure(requestId, ErrorCode.INVALID_PARAM);
        } catch (IllegalStateException exception) {
            return GatewayErrorMapper.failureAndClose(requestId, ErrorCode.INTERNAL_ERROR);
        } catch (Exception exception) {
            return GatewayErrorMapper.failure(requestId, GatewayErrorMapper.mapException(exception));
        }
    }

    /**
     * 在连接已认证且会话租约有效的前提下解析命令载体并执行具体业务调用。
     */
    protected abstract HandleResult handleAuthenticated(
            UserConnection connection,
            ClientEnvelope envelope,
            String requestId) throws InvalidProtocolBufferException;
}
