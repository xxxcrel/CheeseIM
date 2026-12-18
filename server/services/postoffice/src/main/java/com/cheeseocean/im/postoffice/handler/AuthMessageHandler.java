package com.cheeseocean.im.postoffice.handler;

import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.api.protocol.ClientEnvelope;
import com.cheeseocean.im.common.api.protocol.ProtoEnvelopeMapper;
import com.cheeseocean.im.common.api.protocol.ServerEnvelope;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import com.cheeseocean.im.common.core.auth.ImTokenAuthenticator;
import com.cheeseocean.im.common.core.auth.ImTokenPrincipal;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import com.cheeseocean.im.common.core.node.LifecycleStateProvider;
import com.cheeseocean.im.common.core.ops.OpsConstants;
import com.cheeseocean.im.postoffice.auth.AuthAdmissionLimiter;
import com.cheeseocean.im.postoffice.connection.ConnectionBindService;
import com.cheeseocean.im.postoffice.connection.UserConnection;
import org.slf4j.Logger;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 网关首帧认证与在线续期处理器。
 *
 * <p>本地执行 IM Token HS256 验签与 Redis 撤销态检查，不依赖任何远程认证 RPC；
 * 同一 {@code (userId, deviceId, platform)} 在已认证连接上重发 {@code AUTH} 帧可在线刷新 Token 过期时间与 {@code jti}。</p>
 *
 * @author xxxcrel
 */
@Component
public class AuthMessageHandler implements MessageHandler {

    private static final Logger logger = CommonLoggers.POSTOFFICE;

    private final ConnectionBindService connectionBindService;
    private final ImTokenAuthenticator imTokenAuthenticator;
    private final AuthAdmissionLimiter authAdmissionLimiter;
    private final LifecycleStateProvider lifecycleStateProvider;

    @Autowired
    public AuthMessageHandler(
            ConnectionBindService connectionBindService,
            ObjectProvider<ImTokenAuthenticator> imTokenAuthenticatorProvider,
            ObjectProvider<AuthAdmissionLimiter> authAdmissionLimiterProvider,
            ObjectProvider<LifecycleStateProvider> lifecycleStateProvider) {
        this(
                connectionBindService,
                imTokenAuthenticatorProvider.getIfAvailable(),
                authAdmissionLimiterProvider.getIfAvailable(),
                lifecycleStateProvider.getIfAvailable());
    }

    public AuthMessageHandler(
            ConnectionBindService connectionBindService,
            ImTokenAuthenticator imTokenAuthenticator,
            AuthAdmissionLimiter authAdmissionLimiter) {
        this(connectionBindService, imTokenAuthenticator, authAdmissionLimiter, null);
    }

    public AuthMessageHandler(
            ConnectionBindService connectionBindService,
            ImTokenAuthenticator imTokenAuthenticator,
            AuthAdmissionLimiter authAdmissionLimiter,
            LifecycleStateProvider lifecycleStateProvider) {
        this.connectionBindService = connectionBindService;
        this.imTokenAuthenticator = imTokenAuthenticator;
        this.authAdmissionLimiter = authAdmissionLimiter;
        this.lifecycleStateProvider = lifecycleStateProvider;
    }

    @Override
    public HandleResult handle(UserConnection connection, ClientEnvelope envelope) {
        String operationID = envelope.getRequestId();
        try {
            // 重连风暴下先短路已断开或已超时的连接，避免死连接空耗限流令牌、HS256 验签与 Redis RTT。
            if (connection == null
                    || (connection.getChannel() != null && !connection.getChannel().isActive())
                    || connection.getStatus() == UserConnection.STATUS_DISCONNECTED) {
                ImMetrics.gatewayEvent("auth_dropped_inactive");
                return HandleResult.failure("连接已关闭", null);
            }
            // 节点排空或停机中拒绝新认证，避免客户端继续连入即将下线的网关。
            if (lifecycleStateProvider != null && lifecycleStateProvider.isDrainingOrStopping()) {
                ImMetrics.gatewayEvent("auth_rejected_draining");
                ImMetrics.gatewayAuth(OpsConstants.TAG_UNKNOWN, OpsConstants.RESULT_DRAINING);
                ServerEnvelope errorResp = ServerEnvelope.error(operationID, 503, "节点正在排空维护，请重连其他节点");
                return HandleResult.failureAndClose("节点正在排空维护", errorResp);
            }
            if (envelope.getBody() == null) {
                ServerEnvelope errorResp = ServerEnvelope.error(operationID, 400, "认证数据不能为空");
                return HandleResult.failure("认证数据不能为空", errorResp);
            }

            String token = parseToken(envelope.getBody());
            if (token == null) {
                ServerEnvelope errorResp = ServerEnvelope.error(operationID, 400, "认证数据格式错误");
                return HandleResult.failure("认证数据格式错误", errorResp);
            }
            if (token.trim().isEmpty()) {
                ServerEnvelope errorResp = ServerEnvelope.error(operationID, 400, "token不能为空");
                return HandleResult.failure("token不能为空", errorResp);
            }

            // 重连风暴保护：触发单节点 AUTH 令牌桶限流时先于验签与 Redis 查询返回 429 并关闭连接。
            if (authAdmissionLimiter != null && !authAdmissionLimiter.tryAcquire()) {
                ImMetrics.gatewayEvent("auth_rate_limited");
                ImMetrics.gatewayAuth(OpsConstants.TAG_UNKNOWN, OpsConstants.RESULT_RATE_LIMITED);
                logger.warn("Auth admission rate limited: connectionID={}", connection.getConnectionID());
                ServerEnvelope errorResp = ServerEnvelope.error(operationID, 429, "认证请求过于频繁，请稍后重试");
                return HandleResult.failureAndClose("认证请求过于频繁，请稍后重试", errorResp);
            }

            if (imTokenAuthenticator == null) {
                ServerEnvelope errorResp = ServerEnvelope.error(operationID, 500, "IM Token 验签未配置");
                return HandleResult.failureAndClose("IM Token 验签未配置", errorResp);
            }

            ImTokenPrincipal principal = imTokenAuthenticator.authenticate(token.trim());
            SessionPrincipal session = principal.toSessionPrincipal();

            boolean bound = connectionBindService.bindAuthenticated(connection, session);
            if (!bound) {
                logger.warn("Failed to bind connection to manager: userID={}, connectionID={}",
                        session.getUserId(), connection.getConnectionID());
                ServerEnvelope errorResp = ServerEnvelope.error(operationID, 500, "连接绑定失败");
                return HandleResult.failureAndClose("连接绑定失败", errorResp);
            }

            logger.debug("Authentication success: userID={}, sessionID={}, deviceID={}, connectionID={}",
                    session.getUserId(), session.getSessionId(), session.getDeviceId(), connection.getConnectionID());

            ImMetrics.gatewayAuth(session.getPlatform(), OpsConstants.RESULT_SUCCESS);
            ServerEnvelope successResp = ServerEnvelope.auth(operationID,
                    Map.of("userID", session.getUserId(), "message", "认证成功"));
            return HandleResult.success(successResp);
        } catch (BusinessException e) {
            int code = e.getErrorCode() == ErrorCode.USER_BANNED ? 403 : 401;
            ImMetrics.gatewayAuth(
                    OpsConstants.TAG_UNKNOWN,
                    code == 403 ? OpsConstants.RESULT_BANNED : OpsConstants.RESULT_REJECTED);
            String message = e.getErrorCode() != null ? e.getErrorCode().getDesc() : "认证失败";
            logger.warn("Authentication rejected: connectionID={}, code={}, reason={}",
                    connection.getConnectionID(), code, message);
            ServerEnvelope errorResp = ServerEnvelope.error(operationID, code, message);
            return HandleResult.failureAndClose("认证失败: " + message, errorResp);
        } catch (IllegalStateException e) {
            logger.warn("Authentication failed: connectionID={}, reason={}",
                    connection.getConnectionID(), e.getMessage());
            ServerEnvelope errorResp = ServerEnvelope.error(operationID, 401, e.getMessage());
            return HandleResult.failureAndClose("认证失败: " + e.getMessage(), errorResp);
        } catch (Exception e) {
            logger.error("Failed to handle auth message: connectionID={}",
                    connection.getConnectionID(), e);
            ServerEnvelope errorResp = ServerEnvelope.error(operationID, 500, "服务器内部错误");
            return HandleResult.failureAndClose("处理认证消息失败", errorResp);
        }
    }

    @Override
    public CommandType getSupportedCommand() {
        return CommandType.AUTH;
    }

    private String parseToken(byte[] data) {
        try {
            return ProtoEnvelopeMapper.parseAuthRequest(data).getToken();
        } catch (Exception e) {
            logger.error("Failed to parse auth data: length={}", data == null ? 0 : data.length, e);
            return null;
        }
    }
}
