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
import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import com.cheeseocean.im.common.core.node.LifecycleStateProvider;
import com.cheeseocean.im.common.core.ops.OpsConstants;
import com.cheeseocean.im.postoffice.auth.AuthAdmissionLimiter;
import com.cheeseocean.im.postoffice.connection.ConnectionManager;
import com.cheeseocean.im.postoffice.connection.UserConnection;
import org.slf4j.Logger;
import org.springframework.beans.factory.ObjectProvider;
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

    private final ConnectionManager connectionManager;
    private final ImTokenAuthenticator imTokenAuthenticator;
    private final AuthAdmissionLimiter authAdmissionLimiter;
    private final LifecycleStateProvider lifecycleStateProvider;

    public AuthMessageHandler(
            ConnectionManager connectionManager,
            ObjectProvider<ImTokenAuthenticator> imTokenAuthenticatorProvider,
            ObjectProvider<AuthAdmissionLimiter> authAdmissionLimiterProvider,
            ObjectProvider<LifecycleStateProvider> lifecycleStateProvider) {
        this.connectionManager = connectionManager;
        this.imTokenAuthenticator = imTokenAuthenticatorProvider == null
                ? null
                : imTokenAuthenticatorProvider.getIfAvailable();
        this.authAdmissionLimiter = authAdmissionLimiterProvider == null
                ? null
                : authAdmissionLimiterProvider.getIfAvailable();
        this.lifecycleStateProvider = lifecycleStateProvider == null
                ? null
                : lifecycleStateProvider.getIfAvailable();
    }

    @Override
    public HandleResult handle(UserConnection connection, ClientEnvelope envelope) {
        String requestId = envelope.getRequestId();
        try {
            // 重连风暴下先短路已断开或已超时的连接，避免死连接空耗限流令牌、HS256 验签与 Redis RTT。
            if (connection == null
                    || (connection.getChannel() != null && !connection.getChannel().isActive())
                    || connection.isClosed()) {
                ImMetrics.gatewayEvent("auth_dropped_inactive");
                return HandleResult.failure("connection inactive", null);
            }
            // 节点排空或停机中拒绝新认证，避免客户端继续连入即将下线的网关。
            if (lifecycleStateProvider != null && lifecycleStateProvider.isDrainingOrStopping()) {
                ImMetrics.gatewayEvent("auth_rejected_draining");
                ImMetrics.gatewayAuth(OpsConstants.TAG_UNKNOWN, OpsConstants.RESULT_DRAINING);
                return GatewayErrorMapper.failureAndClose(requestId, ErrorCode.NODE_DRAINING);
            }
            if (envelope.getBody() == null) {
                return GatewayErrorMapper.failure(requestId, ErrorCode.INVALID_PARAM);
            }

            String token = parseToken(requestId, envelope.getBody());
            if (token == null || token.trim().isEmpty()) {
                return GatewayErrorMapper.failure(requestId, ErrorCode.INVALID_PARAM);
            }

            // 重连风暴保护：触发单节点 AUTH 令牌桶限流时先于验签与 Redis 查询返回 1006 并关闭连接。
            if (authAdmissionLimiter != null && !authAdmissionLimiter.tryAcquire()) {
                ImMetrics.gatewayEvent("auth_rate_limited");
                ImMetrics.gatewayAuth(OpsConstants.TAG_UNKNOWN, OpsConstants.RESULT_RATE_LIMITED);
                logger.warn("event=auth_rate_limited requestId={} connectionId={}",
                        requestId, connection.getConnectionID());
                return GatewayErrorMapper.failureAndClose(requestId, ErrorCode.RATE_LIMITED);
            }

            if (imTokenAuthenticator == null) {
                return GatewayErrorMapper.failureAndClose(requestId, ErrorCode.INTERNAL_ERROR);
            }

            ImTokenPrincipal principal = imTokenAuthenticator.authenticate(token.trim());
            SessionPrincipal session = principal.toSessionPrincipal();

            boolean bound = connectionManager.addConnection(connection, session);
            if (!bound) {
                logger.warn("event=auth_bind_failed requestId={} userId={} connectionId={}",
                        requestId, session.getUserId(), connection.getConnectionID());
                return GatewayErrorMapper.failureAndClose(requestId, ErrorCode.INTERNAL_ERROR);
            }

            logger.debug("event=auth_success requestId={} userId={} sessionId={} deviceId={} connectionId={}",
                    requestId, session.getUserId(), session.getSessionId(), session.getDeviceId(),
                    connection.getConnectionID());

            ImMetrics.gatewayAuth(session.getPlatform(), OpsConstants.RESULT_SUCCESS);
            ServerEnvelope successResp = ServerEnvelope.auth(requestId,
                    Map.of("userID", session.getUserId(), "message", "OK"));
            return HandleResult.success(successResp);
        } catch (BusinessException e) {
            ErrorCode errorCode = e.getErrorCode() != null && e.getErrorCode() != ErrorCode.SUCCESS
                    ? e.getErrorCode()
                    : ErrorCode.AUTHENTICATION_FAILED;
            ImMetrics.gatewayAuth(
                    OpsConstants.TAG_UNKNOWN,
                    errorCode == ErrorCode.USER_BANNED ? OpsConstants.RESULT_BANNED : OpsConstants.RESULT_REJECTED);
            logger.warn("event=auth_rejected requestId={} connectionId={} errorCode={}",
                    requestId, connection.getConnectionID(), errorCode.getCode());
            return GatewayErrorMapper.failureAndClose(requestId, errorCode);
        } catch (Exception e) {
            logger.error("event=auth_unexpected_error requestId={} connectionId={}",
                    requestId,
                    connection == null ? "unknown" : connection.getConnectionID(),
                    SafeLogSanitizer.sanitizeThrowable(e));
            return GatewayErrorMapper.failureAndClose(requestId, ErrorCode.INTERNAL_ERROR);
        }
    }

    @Override
    public CommandType getSupportedCommand() {
        return CommandType.AUTH;
    }

    private String parseToken(String requestId, byte[] data) {
        try {
            return ProtoEnvelopeMapper.parseAuthRequest(data).getToken();
        } catch (Exception e) {
            logger.debug("event=auth_parse_failed requestId={} length={} exception={}",
                    requestId, data == null ? 0 : data.length, SafeLogSanitizer.exceptionSummary(e));
            return null;
        }
    }
}
