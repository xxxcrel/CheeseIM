package com.cheeseocean.im.infra.state.config;

import com.cheeseocean.im.common.core.gateway.GatewayPushEndpointRegistry;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.common.core.store.delivery.DeliveryStateStore;
import com.cheeseocean.im.common.core.store.lock.DistributedLeaseLock;
import com.cheeseocean.im.common.core.store.login.LoginLeaseStore;
import com.cheeseocean.im.common.core.store.rejection.SendRejectionStore;
import com.cheeseocean.im.common.core.store.route.OnlineRouteHeartbeatWriter;
import com.cheeseocean.im.common.core.store.route.OnlineRouteService;
import com.cheeseocean.im.common.core.store.typing.TypingStateStore;
import com.cheeseocean.im.infra.state.conversation.RedisConversationStateStore;
import com.cheeseocean.im.infra.state.delivery.RedisDeliveryStateStore;
import com.cheeseocean.im.infra.state.gateway.RedisGatewayPushEndpointRegistry;
import com.cheeseocean.im.infra.state.lock.RedisDistributedLeaseLock;
import com.cheeseocean.im.infra.state.login.RedisLoginLeaseStore;
import com.cheeseocean.im.infra.state.rejection.RedisSendRejectionStore;
import com.cheeseocean.im.infra.state.route.RedisOnlineRouteService;
import com.cheeseocean.im.infra.state.typing.RedisTypingStateStore;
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

import java.time.Duration;

/**
 * Redis 状态存储自动装配。
 *
 * @author xxxcrel
 */
@AutoConfiguration(afterName = "org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration")
@ConditionalOnProperty(prefix = "cheeseim.state", name = "auto-config-enabled",
        havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(StateStoreProperties.class)
public class StateStoreAutoConfiguration {

    @Bean
    @ConditionalOnBean(StringRedisTemplate.class)
    @ConditionalOnMissingBean(GatewayPushEndpointRegistry.class)
    public GatewayPushEndpointRegistry redisGatewayPushEndpointRegistry(StringRedisTemplate redisTemplate) {
        return new RedisGatewayPushEndpointRegistry(redisTemplate);
    }

    @Bean
    @ConditionalOnBean(StringRedisTemplate.class)
    @ConditionalOnMissingBean(DistributedLeaseLock.class)
    public DistributedLeaseLock redisDistributedLeaseLock(StringRedisTemplate redisTemplate) {
        return new RedisDistributedLeaseLock(redisTemplate);
    }

    @Bean
    @ConditionalOnBean(StringRedisTemplate.class)
    @ConditionalOnMissingBean({OnlineRouteService.class, OnlineRouteHeartbeatWriter.class})
    public RedisOnlineRouteService redisOnlineRouteService(
            StringRedisTemplate redisTemplate,
            ObjectMapper objectMapper,
            @Value("${cheeseim.postoffice.route.ttl-seconds:600}") long routeTtlSeconds) {
        return new RedisOnlineRouteService(
                redisTemplate,
                objectMapper,
                Duration.ofSeconds(Math.max(30L, routeTtlSeconds)));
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
    @ConditionalOnBean(StringRedisTemplate.class)
    @ConditionalOnMissingBean(SendRejectionStore.class)
    public SendRejectionStore redisSendRejectionStore(
            StringRedisTemplate redisTemplate,
            ObjectMapper objectMapper) {
        return new RedisSendRejectionStore(redisTemplate, objectMapper);
    }

    @Bean
    @ConditionalOnMissingBean
    @Conditional(RedisConfigurationConditions.RedisConfigured.class)
    public ConversationStateStore redisConversationStateStore(
            StringRedisTemplate redisTemplate,
            StateStoreProperties properties) {
        return new RedisConversationStateStore(
                redisTemplate,
                properties.getConversation().getTtlSeconds());
    }

    @Bean
    @ConditionalOnMissingBean
    @Conditional(RedisConfigurationConditions.RedisConfigured.class)
    public DeliveryStateStore redisDeliveryStateStore(
            StringRedisTemplate redisTemplate,
            StateStoreProperties properties) {
        return new RedisDeliveryStateStore(redisTemplate, properties.getConversation().getTtlSeconds());
    }

    @Bean
    @ConditionalOnMissingBean
    @Conditional(RedisConfigurationConditions.RedisConfigured.class)
    public TypingStateStore redisTypingStateStore(StringRedisTemplate redisTemplate) {
        return new RedisTypingStateStore(redisTemplate);
    }

    @Bean
    @ConditionalOnProperty(prefix = "cheeseim.state.redis", name = "share-native-connection",
            havingValue = "false", matchIfMissing = true)
    public static LettuceShareNativeConnectionPostProcessor lettuceShareNativeConnectionPostProcessor() {
        return new LettuceShareNativeConnectionPostProcessor();
    }

    @Bean
    @Conditional(RedisConfigurationConditions.ClusterModeWithoutRedis.class)
    public Object clusterStateStoreRequiresRedis() {
        throw new IllegalStateException("cluster mode requires spring.data.redis host/url/sentinel/cluster configuration");
    }
}
