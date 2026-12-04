package com.cheeseocean.im.postoffice.handler;

import com.cheeseocean.im.common.api.protocol.ClientEnvelope;
import com.cheeseocean.im.common.api.protocol.ServerEnvelope;
import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import com.cheeseocean.im.postoffice.auth.ConnectionSessionGuard;
import com.cheeseocean.im.postoffice.connection.UserConnection;
import com.cheeseocean.im.postoffice.service.RouteHeartbeatBuffer;
import com.cheeseocean.im.postoffice.login.LoginLeaseHeartbeatBuffer;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import org.slf4j.Logger;
import org.springframework.stereotype.Component;

/**
 * 心跳消息处理器
 * 处理客户端心跳请求，维持连接活跃状态
 * 
 * @author xxxcrel
 */
@Component
public class HeartbeatMessageHandler implements MessageHandler {
    
    private static final Logger logger = CommonLoggers.POSTOFFICE;

    private final RouteHeartbeatBuffer routeHeartbeatBuffer;

    private final ConnectionSessionGuard connectionSessionGuard;
    private final LoginLeaseHeartbeatBuffer loginLeaseHeartbeatBuffer;

    public HeartbeatMessageHandler(RouteHeartbeatBuffer routeHeartbeatBuffer,
                                   ConnectionSessionGuard connectionSessionGuard,
                                   LoginLeaseHeartbeatBuffer loginLeaseHeartbeatBuffer) {
        this.routeHeartbeatBuffer = routeHeartbeatBuffer;
        this.connectionSessionGuard = connectionSessionGuard;
        this.loginLeaseHeartbeatBuffer = loginLeaseHeartbeatBuffer;
    }
    
    /**
     * Netty EventLoop 非阻塞心跳快速路径。
     *
     * <p>为什么在 EventLoop 内直返 pong：当连接已认证且 session 本地租约未到期时，心跳只更新内存计数器
     * 与两个无阻塞内存缓冲（routeHeartbeatBuffer / loginLeaseHeartbeatBuffer），无锁无 I/O；
     * 省去百万连接下每秒数万次线程切换与队列争用。未认证或租约到期时返回 {@code null}，退回业务池复核。</p>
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
        try {
            if (!connection.isAuthenticated()) {
                ServerEnvelope errorResp = ServerEnvelope.error(envelope.getRequestId(), 403, "连接未认证");
                return HandleResult.failure("连接未认证", errorResp);
            }

            connectionSessionGuard.ensureSessionActive(connection);

            // 更新连接的最后活跃时间
            connection.incrementHeartbeat();
            routeHeartbeatBuffer.record(connection);
            loginLeaseHeartbeatBuffer.record(connection);
            
            String operationID = envelope.getRequestId();
            
            // 创建心跳响应
            ServerEnvelope heartbeatResp = ServerEnvelope.heartbeat(operationID, "pong");
            
            logger.debug("Heartbeat processed: userID={}, connectionID={}, count={}", 
                        connection.getUserID(), connection.getConnectionID(), 
                        connection.getHeartbeatCount());
            
            return HandleResult.success(heartbeatResp);
            
        } catch (IllegalStateException e) {
            ServerEnvelope errorResp = ServerEnvelope.error(envelope.getRequestId(), 403, e.getMessage());
            return HandleResult.failureAndClose(e.getMessage(), errorResp);
        } catch (Exception e) {
            logger.error("Failed to handle heartbeat message: connectionID={}", 
                        connection.getConnectionID(), e);
            
            ServerEnvelope errorResp = ServerEnvelope.error(envelope.getRequestId(), 500, "心跳处理失败");
            return HandleResult.failure("心跳处理失败", errorResp);
        }
    }
    
    @Override
    public CommandType getSupportedCommand() {
        return CommandType.HEARTBEAT;
    }
}
