package com.cheeseocean.im.infra.state.cache.config;

import com.cheeseocean.im.common.core.cache.CacheStore;
import com.cheeseocean.im.common.core.cache.PostCommitCacheInvalidator;
import com.cheeseocean.im.infra.state.cache.RedisCacheStore;
import com.cheeseocean.im.infra.state.config.RedisConfigurationConditions;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * 状态存储二级缓存自动装配配置。
 *
 * @author xxxcrel
 */
@AutoConfiguration(afterName = "org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration")
@ConditionalOnProperty(prefix = "cheeseim.state", name = "auto-config-enabled",
        havingValue = "true", matchIfMissing = true)
public class CacheAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    @Conditional(RedisConfigurationConditions.RedisConfigured.class)
    public CacheStore cacheStore(StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
        return new RedisCacheStore(redisTemplate, objectMapper);
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean
    public PostCommitCacheInvalidator postCommitCacheInvalidator() {
        return new PostCommitCacheInvalidator();
    }
}
