package com.cheeseocean.im.infra.state.idempotency.ingress;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * ingress inbox 保留期与处理租约配置。
 *
 * @author xxxcrel
 */
@Data
@ConfigurationProperties(prefix = "cheeseim.ingress-inbox")
public class IngressMessageInboxProperties {

    private long ttlSeconds = 604_800L;
    private long leaseSeconds = 30L;

    public long normalizedTtlSeconds() {
        return Math.max(60L, ttlSeconds);
    }

    public long normalizedLeaseMillis() {
        return Math.max(1L, leaseSeconds) * 1_000L;
    }
}
