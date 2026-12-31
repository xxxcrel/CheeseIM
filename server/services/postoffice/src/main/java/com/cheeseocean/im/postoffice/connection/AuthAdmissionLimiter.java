package com.cheeseocean.im.postoffice.connection;

import com.cheeseocean.im.postoffice.config.PostOfficeProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.function.LongSupplier;

/**
 * 网关单节点 AUTH 准入令牌桶限流器。
 *
 * <p>用于在断网重连风暴场景下平滑削峰，保护 Redis 撤销检查与路由注册不被瞬时打垮；
 * 触发限流时在调用 {@code ImTokenAuthenticator.authenticate} 之前快速返回 {@code ErrorCode.RATE_LIMITED}，
 * 便于客户端按退避策略携带原 IM Token 重试。</p>
 *
 * @author xxxcrel
 */
@Component
public class AuthAdmissionLimiter {

    private static final double NANOS_PER_SECOND = 1_000_000_000.0;

    private final PostOfficeProperties.ConnectionConfig connectionConfig;
    private final LongSupplier nanoClock;
    private volatile int lastRatePerSecond;
    private int lastBurstCapacity;
    private double availableTokens;
    private long lastRefillNanos;

    @Autowired
    public AuthAdmissionLimiter(PostOfficeProperties serverProperties) {
        this(serverProperties, System::nanoTime);
    }

    private AuthAdmissionLimiter(PostOfficeProperties serverProperties, LongSupplier nanoClock) {
        this.connectionConfig = serverProperties == null ? null : serverProperties.getConnection();
        this.nanoClock = nanoClock == null ? System::nanoTime : nanoClock;
        int initialRate = currentRatePerSecond();
        int initialBurst = currentBurstCapacity(initialRate);
        this.lastRatePerSecond = initialRate;
        this.lastBurstCapacity = initialBurst;
        this.availableTokens = initialBurst;
        this.lastRefillNanos = this.nanoClock.getAsLong();
    }

    static AuthAdmissionLimiter withClock(PostOfficeProperties serverProperties, LongSupplier nanoClock) {
        return new AuthAdmissionLimiter(serverProperties, nanoClock);
    }

    public boolean isEnabled() {
        return currentRatePerSecond() > 0;
    }

    /**
     * 尝试消耗 1 枚准入令牌；未开启限流时恒返回 {@code true}。
     */
    public boolean tryAcquire() {
        int rate = currentRatePerSecond();
        if (rate <= 0) {
            if (lastRatePerSecond > 0) {
                synchronized (this) {
                    if (currentRatePerSecond() <= 0) {
                        lastRatePerSecond = 0;
                        lastBurstCapacity = 0;
                        availableTokens = 0.0;
                    }
                }
            }
            return true;
        }
        int burst = currentBurstCapacity(rate);
        synchronized (this) {
            long now = nanoClock.getAsLong();
            if (lastRatePerSecond <= 0) {
                // 从不限流切换为开启限流时，按当前突发容量初始化可用令牌并重置时间基线。
                availableTokens = burst;
                lastRefillNanos = now;
            } else {
                long elapsedNanos = Math.max(0L, now - lastRefillNanos);
                if (elapsedNanos > 0L) {
                    double added = (elapsedNanos / NANOS_PER_SECOND) * rate;
                    availableTokens = Math.min(burst, availableTokens + added);
                    lastRefillNanos = now;
                }
                if (rate != lastRatePerSecond || burst != lastBurstCapacity) {
                    availableTokens = Math.min(burst, availableTokens);
                }
            }
            lastRatePerSecond = rate;
            lastBurstCapacity = burst;
            if (availableTokens >= 1.0) {
                availableTokens -= 1.0;
                return true;
            }
            return false;
        }
    }

    private int currentRatePerSecond() {
        return connectionConfig == null ? 0 : Math.max(0, connectionConfig.getAuthRateLimitPerSecond());
    }

    private int currentBurstCapacity(int rate) {
        if (rate <= 0 || connectionConfig == null) {
            return 0;
        }
        return Math.max(1, connectionConfig.getActualAuthRateLimitBurst());
    }
}
