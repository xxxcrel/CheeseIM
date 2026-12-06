package com.cheeseocean.im.postoffice.auth;

import com.cheeseocean.im.postoffice.config.ServerProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.function.LongSupplier;

/**
 * 网关单节点 AUTH 准入令牌桶限流器。
 *
 * <p>用于在断网重连风暴场景下平滑削峰，保护下游 {@code authcenter} 与 Redis 会话存储不被瞬时打垮；
 * 触发限流时在调用 {@code ConnectionAuthService.authenticateWsTicket} 之前快速拒绝，不消费客户端
 * 一次性 {@code ws-ticket}，便于客户端按退避策略重试。</p>
 */
@Component
public class AuthAdmissionLimiter {

    private static final double NANOS_PER_SECOND = 1_000_000_000.0;

    private final int ratePerSecond;
    private final int burstCapacity;
    private final LongSupplier nanoClock;
    private double availableTokens;
    private long lastRefillNanos;

    @Autowired
    public AuthAdmissionLimiter(ServerProperties serverProperties) {
        this(
                serverProperties == null || serverProperties.getConnection() == null
                        ? 0
                        : serverProperties.getConnection().getAuthRateLimitPerSecond(),
                serverProperties == null || serverProperties.getConnection() == null
                        ? 0
                        : serverProperties.getConnection().getActualAuthRateLimitBurst(),
                System::nanoTime
        );
    }

    AuthAdmissionLimiter(int ratePerSecond, int burstCapacity, LongSupplier nanoClock) {
        this.ratePerSecond = Math.max(0, ratePerSecond);
        this.burstCapacity = this.ratePerSecond <= 0 ? 0 : Math.max(1, burstCapacity);
        this.nanoClock = nanoClock == null ? System::nanoTime : nanoClock;
        this.availableTokens = this.burstCapacity;
        this.lastRefillNanos = this.nanoClock.getAsLong();
    }

    public boolean isEnabled() {
        return ratePerSecond > 0;
    }

    /**
     * 尝试消耗 1 枚准入令牌；未开启限流时恒返回 {@code true}。
     */
    public boolean tryAcquire() {
        if (ratePerSecond <= 0) {
            return true;
        }
        synchronized (this) {
            long now = nanoClock.getAsLong();
            long elapsedNanos = Math.max(0L, now - lastRefillNanos);
            if (elapsedNanos > 0L) {
                double added = (elapsedNanos / NANOS_PER_SECOND) * ratePerSecond;
                availableTokens = Math.min(burstCapacity, availableTokens + added);
                lastRefillNanos = now;
            }
            if (availableTokens >= 1.0) {
                availableTokens -= 1.0;
                return true;
            }
            return false;
        }
    }
}
