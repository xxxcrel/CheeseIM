package com.cheeseocean.im.infra.state.config;

import com.cheeseocean.im.common.core.store.idempotency.IdempotencyStore;
import com.cheeseocean.im.infra.state.idempotency.RedisIdempotencyStore;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * 幂等状态存储自动装配。
 *
 * <p>独立于完整 {@code StateStoreAutoConfiguration}，使仅需 Redis 幂等能力的入口（如 {@code postdesk}）
 * 可在关闭其余状态存储装配的前提下通过 port 透明获取 {@link IdempotencyStore}。</p>
 *
 * @author xxxcrel
 */
@AutoConfiguration(afterName = "org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration")
@ConditionalOnProperty(prefix = "cheeseim.idempotency", name = "auto-config-enabled",
        havingValue = "true", matchIfMissing = true)
public class IdempotencyStoreAutoConfiguration {

    @Bean
    @ConditionalOnBean(StringRedisTemplate.class)
    @ConditionalOnMissingBean(IdempotencyStore.class)
    public IdempotencyStore redisIdempotencyStore(StringRedisTemplate redisTemplate) {
        return new RedisIdempotencyStore(redisTemplate);
    }
}
