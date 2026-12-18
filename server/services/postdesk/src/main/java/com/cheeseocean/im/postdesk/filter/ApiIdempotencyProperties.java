package com.cheeseocean.im.postdesk.filter;

import com.cheeseocean.im.common.api.enums.RuntimeConfigGroupEnum;
import com.cheeseocean.im.common.core.ops.RuntimeTunable;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * HTTP 写接口 {@code Idempotency-Key} 幂等防重运行时配置（绑定 {@code cheeseim.api.idempotency.*}）。
 *
 * @author xxxcrel
 */
@Data
@Component
@ConfigurationProperties(prefix = "cheeseim.api.idempotency")
public class ApiIdempotencyProperties {

    @RuntimeTunable(
            group = RuntimeConfigGroupEnum.RATE_LIMIT_AND_CACHE,
            description = "HTTP 写接口 Idempotency-Key 幂等防重开关",
            confirmRequired = true)
    private volatile boolean enabled = true;

    @RuntimeTunable(
            group = RuntimeConfigGroupEnum.RATE_LIMIT_AND_CACHE,
            description = "HTTP 写接口幂等记录保留时长（秒）",
            min = 30,
            max = 3_600)
    private volatile long ttlSeconds = 300L;
}
