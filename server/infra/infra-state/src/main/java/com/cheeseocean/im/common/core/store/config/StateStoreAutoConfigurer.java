package com.cheeseocean.im.common.core.store.config;

import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.common.core.store.conversation.redis.RedisConversationStateStore;
import com.cheeseocean.im.common.core.store.delivery.DeliveryStateStore;
import com.cheeseocean.im.common.core.store.delivery.redis.RedisDeliveryStateStore;
import com.cheeseocean.im.common.core.store.idempotency.ingress.IngressMessageInboxProperties;
import com.cheeseocean.im.common.core.store.idempotency.ingress.IngressMessageInboxStore;
import com.cheeseocean.im.common.core.store.idempotency.ingress.redis.RedisIngressMessageInboxStore;
import com.cheeseocean.im.common.core.store.idempotency.message.MessageSendInboxProperties;
import com.cheeseocean.im.common.core.store.idempotency.message.MessageSendInboxStore;
import com.cheeseocean.im.common.core.store.idempotency.message.redis.RedisMessageSendInboxStore;
import com.cheeseocean.im.common.core.store.login.LoginLeaseStore;
import com.cheeseocean.im.common.core.store.route.OnlineRouteHeartbeatWriter;
import com.cheeseocean.im.common.core.store.route.OnlineRouteService;
import com.cheeseocean.im.common.core.store.session.SessionStateStore;
import com.cheeseocean.im.common.core.store.session.UserSecurityStateStore;
import com.cheeseocean.im.common.core.store.session.redis.RedisSessionStateStore;
import com.cheeseocean.im.common.core.store.session.redis.RedisUserSecurityStateStore;
import com.cheeseocean.im.common.core.store.session.refresh.RefreshTokenStateStore;
import com.cheeseocean.im.common.core.store.session.refresh.redis.RedisRefreshTokenStateStore;
import com.cheeseocean.im.common.core.store.typing.TypingStateStore;
import com.cheeseocean.im.common.core.store.typing.redis.RedisTypingStateStore;
import com.cheeseocean.im.infra.state.login.RedisLoginLeaseStore;
import com.cheeseocean.im.infra.state.route.RedisOnlineRouteService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * Redis 状态存储自动装配。
 */
@AutoConfiguration
@ConditionalOnProperty(prefix = "cheeseim.state", name = "auto-config-enabled",
        havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties({
        StateStoreProperties.class,
        MessageSendInboxProperties.class,
        IngressMessageInboxProperties.class
})
public class StateStoreAutoConfigurer {

    @Bean
    @ConditionalOnMissingBean
    @Conditional(RedisConfigurationConditions.RedisConfigured.class)
    public SessionStateStore redisSessionStateStore(StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
        return new RedisSessionStateStore(redisTemplate, objectMapper);
    }

    @Bean
    @ConditionalOnMissingBean
    @Conditional(RedisConfigurationConditions.RedisConfigured.class)
    public UserSecurityStateStore redisUserSecurityStateStore(StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
        return new RedisUserSecurityStateStore(redisTemplate, objectMapper);
    }

    @Bean
    @ConditionalOnMissingBean
    @Conditional(RedisConfigurationConditions.RedisConfigured.class)
    public RefreshTokenStateStore redisRefreshTokenStateStore(StringRedisTemplate redisTemplate) {
        return new RedisRefreshTokenStateStore(redisTemplate);
    }

    @Bean
    @ConditionalOnBean(StringRedisTemplate.class)
    @ConditionalOnMissingBean({OnlineRouteService.class, OnlineRouteHeartbeatWriter.class})
    public RedisOnlineRouteService redisOnlineRouteService(
            StringRedisTemplate redisTemplate,
            ObjectMapper objectMapper) {
        return new RedisOnlineRouteService(redisTemplate, objectMapper);
    }

    @Bean
    @ConditionalOnBean(StringRedisTemplate.class)
    @ConditionalOnMissingBean(LoginLeaseStore.class)
    public LoginLeaseStore redisLoginLeaseStore(
            StringRedisTemplate redisTemplate,
            ObjectMapper objectMapper,
            @Value("${cheeseim.postoffice.login-lease.ttl-ms:180000}") long ttlMs,
            @Value("${cheeseim.postoffice.login-lease.key-grace-ms:60000}") long keyGraceMs) {
        return new RedisLoginLeaseStore(redisTemplate, objectMapper, ttlMs, keyGraceMs);
    }

    @Bean
    @ConditionalOnMissingBean
    @Conditional(RedisConfigurationConditions.RedisConfigured.class)
    public MessageSendInboxStore redisMessageSendInboxStore(
            StringRedisTemplate redisTemplate,
            MessageSendInboxProperties properties) {
        return new RedisMessageSendInboxStore(redisTemplate, properties);
    }

    @Bean
    @ConditionalOnMissingBean
    @Conditional(RedisConfigurationConditions.RedisConfigured.class)
    public IngressMessageInboxStore redisIngressMessageInboxStore(
            StringRedisTemplate redisTemplate,
            IngressMessageInboxProperties properties) {
        return new RedisIngressMessageInboxStore(redisTemplate, properties);
    }

    @Bean
    @ConditionalOnMissingBean
    @Conditional(RedisConfigurationConditions.RedisConfigured.class)
    public ConversationStateStore redisConversationStateStore(
            StringRedisTemplate redisTemplate,
            StateStoreProperties properties) {
        return new RedisConversationStateStore(redisTemplate, properties.getConversation().getTtlSeconds());
    }

    @Bean
    @ConditionalOnMissingBean
    @Conditional(RedisConfigurationConditions.RedisConfigured.class)
    public DeliveryStateStore redisDeliveryStateStore(
            StringRedisTemplate redisTemplate,
            @Value("${cheeseim.delivery-state.redis-ttl-seconds:2592000}") long ttlSeconds) {
        return new RedisDeliveryStateStore(redisTemplate, ttlSeconds);
    }

    @Bean
    @ConditionalOnMissingBean
    @Conditional(RedisConfigurationConditions.RedisConfigured.class)
    public TypingStateStore redisTypingStateStore(StringRedisTemplate redisTemplate) {
        return new RedisTypingStateStore(redisTemplate);
    }

    @Bean
    @Conditional(RedisConfigurationConditions.ClusterModeWithoutRedis.class)
    public Object clusterStateStoreRequiresRedis() {
        throw new IllegalStateException("cluster mode requires spring.data.redis host/url/sentinel/cluster configuration");
    }
}
