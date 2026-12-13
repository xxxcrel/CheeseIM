package com.cheeseocean.im.postoffice.auth;

import com.cheeseocean.im.common.api.enums.PlatformType;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.core.auth.ImTokenAuthenticator;
import com.cheeseocean.im.common.core.auth.ImTokenPrincipal;
import com.cheeseocean.im.postoffice.config.ServerProperties;
import com.cheeseocean.im.postoffice.connection.ConnectionContext;
import com.cheeseocean.im.postoffice.connection.UserConnection;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 网关连接认证与周期性撤销态守卫。
 *
 * <p>基于本地租约间隔（默认 60s）周期性复核连接绑定 IM Token 的过期时间与 Redis 撤销态；
 * 实时踢线由 {@code KickoffCommandService} 经 {@code GatewayPushTransport} 直推目标网关，此守卫作为兜底。</p>
 *
 * @author xxxcrel
 */
@Component
public class ConnectionSessionGuard {

    private final ImTokenAuthenticator imTokenAuthenticator;
    private final long validationIntervalMillis;

    @Autowired
    public ConnectionSessionGuard(
            ServerProperties serverProperties,
            ObjectProvider<ImTokenAuthenticator> imTokenAuthenticatorProvider) {
        this(serverProperties, imTokenAuthenticatorProvider.getIfAvailable());
    }

    public ConnectionSessionGuard(ServerProperties serverProperties) {
        this(serverProperties, (ImTokenAuthenticator) null);
    }

    public ConnectionSessionGuard(
            ServerProperties serverProperties,
            ImTokenAuthenticator imTokenAuthenticator) {
        this.imTokenAuthenticator = imTokenAuthenticator;
        this.validationIntervalMillis = Math.max(
                5_000L, serverProperties.getSessionValidation().getIntervalMs());
    }

    /** 仅校验连接本地状态是否已完成认证且上下文完整。 */
    public void ensureAuthenticated(UserConnection connection) {
        if (connection == null || !connection.isAuthenticated()) {
            throw new IllegalStateException("connection unauthenticated");
        }

        ConnectionContext context = connection.getContext();
        if (context == null || context.getSessionId() == null || context.getSessionId().isBlank()) {
            throw new IllegalStateException("connection context invalid");
        }
        if (!context.isAuthenticated()) {
            throw new IllegalStateException("connection context invalid");
        }
    }

    /**
     * 非阻塞检查连接是否已认证、Token 未过期且本地撤销复核租约仍在有效期内。
     *
     * <p>供 Netty EventLoop 心跳快速路径调用，命中时无需切换业务线程池也不触发锁或外部 IO。</p>
     */
    public boolean isLeaseValid(UserConnection connection) {
        if (connection == null || !connection.isAuthenticated()) {
            return false;
        }
        ConnectionContext context = connection.getContext();
        if (context == null || !context.isAuthenticated()
                || context.getSessionId() == null || context.getSessionId().isBlank()) {
            return false;
        }
        long now = System.currentTimeMillis();
        long expiresAt = context.getTokenExpiresAtMs();
        if (expiresAt > 0L && now >= expiresAt) {
            return false;
        }
        long validatedAt = context.getSessionValidatedAt();
        return validatedAt > 0L && (now - validatedAt) < effectiveIntervalMillis(connection);
    }

    /** 校验连接绑定的 IM Token 未过期且未被撤销/封禁。 */
    public void ensureSessionActive(UserConnection connection) {
        ensureAuthenticated(connection);
        ConnectionContext context = connection.getContext();
        long now = System.currentTimeMillis();
        long expiresAt = context.getTokenExpiresAtMs();
        if (expiresAt > 0L && now >= expiresAt) {
            throw new IllegalStateException("token expired");
        }
        long intervalMillis = effectiveIntervalMillis(connection);
        if (now - context.getSessionValidatedAt() < intervalMillis) {
            return;
        }

        synchronized (connection) {
            now = System.currentTimeMillis();
            expiresAt = context.getTokenExpiresAtMs();
            if (expiresAt > 0L && now >= expiresAt) {
                throw new IllegalStateException("token expired");
            }
            if (now - context.getSessionValidatedAt() < intervalMillis) {
                return;
            }
            if (imTokenAuthenticator != null) {
                PlatformType platform = context.getPlatformCode() != null
                        ? context.getPlatformCode()
                        : PlatformType.UNKNOWN;
                long effectiveExpiresAt = expiresAt > 0L ? expiresAt : Long.MAX_VALUE;
                ImTokenPrincipal principal = new ImTokenPrincipal(
                        context.getUserId(),
                        context.getDeviceId(),
                        platform.getCode(),
                        platform.getWireName(),
                        context.getSessionId(),
                        context.getTokenIssuedAtMs(),
                        effectiveExpiresAt);
                try {
                    imTokenAuthenticator.verifyNotRevoked(principal);
                } catch (BusinessException e) {
                    String reason = e.getErrorCode() != null ? e.getErrorCode().getDesc() : "session invalid";
                    throw new IllegalStateException(reason, e);
                }
            }
            context.setSessionValidatedAt(now);
        }
    }

    /**
     * 按连接 ID 施加确定性 [-8%, 0%] 向下校验周期抖动，在不突破撤销 SLA 上界的前提下打散重连风暴后的固定周期回波。
     */
    private long effectiveIntervalMillis(UserConnection connection) {
        String connId = connection == null ? null : connection.getConnectionID();
        if (connId == null || connId.isBlank() || validationIntervalMillis <= 5_000L) {
            return validationIntervalMillis;
        }
        long jitterRange = Math.max(1L, validationIntervalMillis * 8L / 100L);
        long jitter = Math.floorMod(connId.hashCode(), jitterRange);
        return validationIntervalMillis - jitter;
    }
}
