package com.cheeseocean.im.infra.state.config;

import com.cheeseocean.im.common.core.auth.ImTokenAuthenticator;
import com.cheeseocean.im.common.core.auth.ImTokenProperties;
import com.cheeseocean.im.common.core.auth.ImTokenService;
import com.cheeseocean.im.common.core.store.auth.TokenRevocationStore;
import com.cheeseocean.im.infra.state.auth.RedisTokenRevocationStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * 无状态 IM Token 签发、验签与 Redis 撤销存储自动装配。
 *
 * <p>独立于 {@code cheeseim.state.auto-config-enabled}，使 {@code api-server} 与 {@code postoffice}
 * 均可在保持最小依赖边界的前提下直接本地验签与核查撤销状态。</p>
 *
 * @author xxxcrel
 */
@AutoConfiguration(afterName = "org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration")
@EnableConfigurationProperties(ImTokenProperties.class)
public class ImTokenAuthAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean(ImTokenService.class)
    public ImTokenService imTokenService(ImTokenProperties properties) {
        return new ImTokenService(properties);
    }

    @Bean
    @ConditionalOnBean(StringRedisTemplate.class)
    @ConditionalOnMissingBean(TokenRevocationStore.class)
    public TokenRevocationStore redisTokenRevocationStore(
            StringRedisTemplate redisTemplate,
            ImTokenProperties properties) {
        return new RedisTokenRevocationStore(redisTemplate, properties.getEffectiveRevocationTtlSeconds());
    }

    @Bean
    @ConditionalOnMissingBean(ImTokenAuthenticator.class)
    public ImTokenAuthenticator imTokenAuthenticator(
            ImTokenService tokenService,
            ObjectProvider<TokenRevocationStore> revocationStoreProvider) {
        return new ImTokenAuthenticator(tokenService, revocationStoreProvider.getIfAvailable());
    }
}
