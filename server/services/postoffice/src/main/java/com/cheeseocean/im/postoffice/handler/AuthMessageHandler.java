package com.cheeseocean.im.postoffice.handler;

import com.cheeseocean.im.common.api.protocol.ClientEnvelope;
import com.cheeseocean.im.common.api.protocol.ProtoEnvelopeMapper;
import com.cheeseocean.im.common.api.protocol.ServerEnvelope;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import com.cheeseocean.im.common.api.session.ConnectionAuthService;
import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import com.cheeseocean.im.postoffice.auth.AuthAdmissionLimiter;
import com.cheeseocean.im.postoffice.connection.ConnectionBindService;
import com.cheeseocean.im.postoffice.connection.UserConnection;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import org.apache.dubbo.config.annotation.DubboReference;
import org.slf4j.Logger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 认证消息处理器
 * 处理用户认证相关的WebSocket消息
 *
 * @author xxxcrel
 */
@Component
public class AuthMessageHandler implements MessageHandler {

    private static final Logger logger = CommonLoggers.POSTOFFICE;

    @DubboReference(check = false, retries = 0)
    private ConnectionAuthService connectionAuthService;

    private final ConnectionBindService connectionBindService;
    private final AuthAdmissionLimiter authAdmissionLimiter;

    public AuthMessageHandler(ConnectionBindService connectionBindService) {
        this(connectionBindService, null);
    }

    @Autowired
    public AuthMessageHandler(
            ConnectionBindService connectionBindService,
            AuthAdmissionLimiter authAdmissionLimiter) {
        this.connectionBindService = connectionBindService;
        this.authAdmissionLimiter = authAdmissionLimiter;
    }

    @Override
    public HandleResult handle(UserConnection connection, ClientEnvelope envelope) {
        try {
            String operationID = envelope.getRequestId();

            // 检查消息数据
            if (envelope.getBody() == null) {
                ServerEnvelope errorResp = ServerEnvelope.error(operationID, 400, "认证数据不能为空");
                return HandleResult.failure("认证数据不能为空", errorResp);
            }

            // 解析认证数据
            String ticket = parseTicket(envelope.getBody());
            if (ticket == null) {
                ServerEnvelope errorResp = ServerEnvelope.error(operationID, 400, "认证数据格式错误");
                return HandleResult.failure("认证数据格式错误", errorResp);
            }

            // 参数验证
            if (ticket.trim().isEmpty()) {
                ServerEnvelope errorResp = ServerEnvelope.error(operationID, 400, "ticket不能为空");
                return HandleResult.failure("ticket不能为空", errorResp);
            }

            // 重连风暴保护：触发单节点 AUTH 令牌桶限流时快速返回 429 并关闭连接，不消费一次性 ticket。
            if (authAdmissionLimiter != null && !authAdmissionLimiter.tryAcquire()) {
                ImMetrics.gatewayEvent("auth_rate_limited");
                logger.warn("Auth admission rate limited: connectionID={}", connection.getConnectionID());
                ServerEnvelope errorResp = ServerEnvelope.error(operationID, 429, "认证请求过于频繁，请稍后重试");
                return HandleResult.failureAndClose("认证请求过于频繁，请稍后重试", errorResp);
            }

            SessionPrincipal session = connectionAuthService.authenticateWsTicket(ticket);

            boolean added = connectionBindService.bindAuthenticated(connection, session);
            if (!added) {
                logger.warn("Failed to bind connection to manager: userID={}, connectionID={}",
                        session.getUserId(), connection.getConnectionID());
                ServerEnvelope errorResp = ServerEnvelope.error(operationID, 500, "连接添加失败");
                return HandleResult.failureAndClose("连接添加失败", errorResp);
            }

            logger.info("Authentication success: userID={}, sessionID={}, deviceID={}, connectionID={}",
                    session.getUserId(), session.getSessionId(), session.getDeviceId(), connection.getConnectionID());

            // 发送认证成功响应
            ServerEnvelope successResp = ServerEnvelope.auth(operationID,
                    Map.of("userID", session.getUserId(), "message", "认证成功"));

            return HandleResult.success(successResp);

        } catch (IllegalStateException e) {
            logger.warn("Authentication failed: connectionID={}, reason={}",
                    connection.getConnectionID(), e.getMessage());
            ServerEnvelope errorResp = ServerEnvelope.error(envelope.getRequestId(), 401, e.getMessage());
            return HandleResult.failureAndClose("认证失败: " + e.getMessage(), errorResp);
        } catch (Exception e) {
            logger.error("Failed to handle auth message: connectionID={}",
                        connection.getConnectionID(), e);

            ServerEnvelope errorResp = ServerEnvelope.error(envelope.getRequestId(), 500, "服务器内部错误");
            return HandleResult.failureAndClose("处理认证消息失败", errorResp);
        }
    }

    @Override
    public CommandType getSupportedCommand() {
        return CommandType.AUTH;
    }

    /**
     * 解析认证数据
     */
    private String parseTicket(byte[] data) {
        try {
            return ProtoEnvelopeMapper.parseAuthRequest(data).getTicket();
        } catch (Exception e) {
            logger.error("Failed to parse auth data: {}", data, e);
            return null;
        }
    }
}
