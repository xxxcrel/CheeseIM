package com.cheeseocean.im.postmaster.push;

import com.cheeseocean.im.common.core.constants.RedisKeys;
import com.cheeseocean.im.common.core.gateway.GatewayPushClientProperties;
import com.cheeseocean.im.common.core.gateway.GatewayPushTransport;
import com.cheeseocean.im.common.core.gateway.LocalAwareGatewayPushTransport;
import com.cheeseocean.im.common.core.gateway.LocalGatewayDeliveryHandler;
import com.cheeseocean.im.common.core.gateway.NettyGatewayPushTransport;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * postmaster 网关直连推流客户端装配。
 *
 * @author xxxcrel
 */
@Configuration
@EnableConfigurationProperties(GatewayPushClientProperties.class)
public class PostMasterGatewayPushConfiguration {

    @Bean
    @ConditionalOnMissingBean(GatewayPushTransport.class)
    @ConditionalOnProperty(prefix = "cheeseim.direct-push.client", name = "enabled", havingValue = "true", matchIfMissing = true)
    public GatewayPushTransport postmasterGatewayPushTransport(
            GatewayPushClientProperties properties,
            ObjectProvider<StringRedisTemplate> redisTemplateProvider,
            ObjectProvider<LocalGatewayDeliveryHandler> localHandlerProvider) {
        StringRedisTemplate redisTemplate = redisTemplateProvider.getIfAvailable();
        NettyGatewayPushTransport remote = new NettyGatewayPushTransport(
                properties,
                redisTemplate == null
                        ? ignored -> null
                        : nodeId -> redisTemplate.opsForValue().get(RedisKeys.gatewayPushEndpoint(nodeId)));
        return new LocalAwareGatewayPushTransport(remote, localHandlerProvider::getIfAvailable);
    }
}
