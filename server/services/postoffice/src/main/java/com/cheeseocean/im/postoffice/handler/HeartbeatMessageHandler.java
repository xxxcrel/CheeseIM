package com.cheeseocean.im.postoffice.handler;

import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.api.protocol.ClientEnvelope;
import com.cheeseocean.im.common.api.protocol.ServerEnvelope;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import com.cheeseocean.im.postoffice.connection.ConnectionSessionGuard;
import com.cheeseocean.im.postoffice.connection.UserConnection;
import com.cheeseocean.im.postoffice.connection.LoginLeaseHeartbeatBuffer;
import com.cheeseocean.im.postoffice.connection.RouteHeartbeatBuffer;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.springframework.stereotype.Component;

/**
 * 心跳消息处理器，维持长连接活跃状态与本地租约复核。
 *
 * @author xxxcrel
 */
@Component
@RequiredArgsConstructor
public class HeartbeatMessageHandler implements MessageHandler {

    private static final Logger log = CommonLoggers.POSTOFFICE;

    private final RouteHeartbeatBuffer routeHeartbeatBuffer;
    private final ConnectionSessionGuard connectionSessionGuard;
    private final LoginLeaseHeartbeatBuffer loginLeaseHeartbeatBuffer;

    /**
     * Netty EventLoop 非阻塞心跳快速路径。
     * 连接已认证且本地会话租约未到期时，仅更新内存计数与无阻塞路由/租约心跳缓冲并直接返回 pong；
     * 未认证或租约到期时返回 {@code null}，退回业务池复核。
     */
    public ServerEnvelope tryHandleFastPath(UserConnection connection, ClientEnvelope envelope) {
        if (connection == null || envelope == null || !connectionSessionGuard.isLeaseValid(connection)) {
            return null;
        }
        connection.incrementHeartbeat();
        routeHeartbeatBuffer.record(connection);
        loginLeaseHeartbeatBuffer.record(connection);
        ImMetrics.gatewayEvent("heartbeat_fastpath");
        return ServerEnvelope.heartbeat(envelope.getRequestId(), "pong");
    }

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

            connection.incrementHeartbeat();
            routeHeartbeatBuffer.record(connection);
            loginLeaseHeartbeatBuffer.record(connection);

            ServerEnvelope heartbeatResp = ServerEnvelope.heartbeat(requestId, "pong");
            log.debug("event=heartbeat_processed requestId={} userId={} connectionId={} count={}",
                    requestId, connection.getUserId(), connection.getConnectionId(), connection.getHeartbeatCount());
            return HandleResult.success(heartbeatResp);
        } catch (IllegalStateException e) {
            return GatewayErrorMapper.failureAndClose(requestId, ErrorCode.INTERNAL_ERROR);
        } catch (Exception e) {
            log.error("event=heartbeat_failed requestId={} connectionId={}",
                    requestId, connection.getConnectionId(), SafeLogSanitizer.sanitizeThrowable(e));
            return GatewayErrorMapper.failure(requestId, GatewayErrorMapper.mapException(e));
        }
    }

    @Override
    public CommandType getSupportedCommand() {
        return CommandType.HEARTBEAT;
    }
}
