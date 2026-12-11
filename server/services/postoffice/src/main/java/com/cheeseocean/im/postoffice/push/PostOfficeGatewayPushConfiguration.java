package com.cheeseocean.im.postoffice.push;

import com.cheeseocean.im.common.core.constants.RedisKeys;
import com.cheeseocean.im.common.core.gateway.GatewayPushClientProperties;
import com.cheeseocean.im.common.core.gateway.GatewayPushTransport;
import com.cheeseocean.im.common.core.gateway.NettyGatewayPushTransport;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * postoffice 跨节点直连客户端装配，供踢线命令路由至目标网关节点。
 *
 * @author xxxcrel
 */
@Configuration
@EnableConfigurationProperties(GatewayPushClientProperties.class)
public class PostOfficeGatewayPushConfiguration {

    @Bean
    @ConditionalOnMissingBean(GatewayPushTransport.class)
    @ConditionalOnProperty(prefix = "cheeseim.direct-push.client", name = "enabled", havingValue = "true", matchIfMissing = true)
    public GatewayPushTransport postOfficeGatewayPushTransport(
            GatewayPushClientProperties properties,
            ObjectProvider<StringRedisTemplate> redisTemplateProvider,
            ObjectMapper objectMapper) {
        StringRedisTemplate redisTemplate = redisTemplateProvider.getIfAvailable();
        return new NettyGatewayPushTransport(
                properties,
                redisTemplate == null
                        ? ignored -> null
                        : nodeId -> redisTemplate.opsForValue().get(RedisKeys.gatewayPushEndpoint(nodeId)),
                objectMapper);
    }
}
