package com.cheeseocean.im.postoffice.push;

import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageReq;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageResp;
import com.cheeseocean.im.common.api.enums.GatewayPushStatus;
import com.cheeseocean.im.common.api.dispatch.OnlineDispatcher;
import com.cheeseocean.im.common.core.constants.RedisKeys;
import com.cheeseocean.im.common.core.gateway.GatewayPushClientProperties;
import com.cheeseocean.im.common.core.gateway.GatewayPushResult;
import com.cheeseocean.im.common.core.gateway.GatewayPushTransport;
import com.cheeseocean.im.common.core.gateway.LocalAwareGatewayPushTransport;
import com.cheeseocean.im.common.core.gateway.LocalGatewayDeliveryHandler;
import com.cheeseocean.im.common.core.gateway.NettyGatewayPushTransport;
import com.cheeseocean.im.common.core.node.LifecycleStateProvider;
import com.cheeseocean.im.postoffice.delivery.AsyncOnlineDispatcher;
import com.cheeseocean.im.common.core.node.NodeIdentityProvider;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.concurrent.CompletableFuture;

/**
 * postoffice 跨节点直连客户端与同 JVM 本地投递扩展装配。
 *
 * @author xxxcrel
 */
@Configuration
@EnableConfigurationProperties(GatewayPushClientProperties.class)
public class PostOfficeGatewayPushConfiguration {

    @Bean
    @ConditionalOnMissingBean(LocalGatewayDeliveryHandler.class)
    public LocalGatewayDeliveryHandler postOfficeLocalGatewayDeliveryHandler(
            NodeIdentityProvider nodeIdentityProvider,
            OnlineDispatcher onlineDispatcher,
            ObjectProvider<LifecycleStateProvider> lifecycleStateProvider) {
        LifecycleStateProvider lifecycle = lifecycleStateProvider.getIfAvailable();
        return new LocalGatewayDeliveryHandler() {
            @Override
            public String localNodeId() {
                return nodeIdentityProvider.getNodeId();
            }

            @Override
            public CompletableFuture<GatewayPushResult> dispatchLocalAsync(DispatchMessageReq req) {
                if (onlineDispatcher instanceof AsyncOnlineDispatcher asyncDispatcher) {
                    return asyncDispatcher.dispatchMessageAsync(req)
                            .handle((resp, throwable) -> {
                                if (throwable != null) {
                                    return GatewayPushResult.failed(throwable.getMessage());
                                }
                                return toPushResult(classifyWithDrain(resp, lifecycle));
                            });
                }
                try {
                    DispatchMessageResp resp = onlineDispatcher.dispatchMessage(req);
                    return CompletableFuture.completedFuture(
                            toPushResult(classifyWithDrain(resp, lifecycle)));
                } catch (RuntimeException ex) {
                    return CompletableFuture.completedFuture(GatewayPushResult.failed(ex.getMessage()));
                }
            }
        };
    }

    @Bean
    @ConditionalOnMissingBean(GatewayPushTransport.class)
    @ConditionalOnProperty(prefix = "cheeseim.direct-push.client", name = "enabled", havingValue = "true", matchIfMissing = true)
    public GatewayPushTransport postOfficeGatewayPushTransport(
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

    private static GatewayPushStatus classifyWithDrain(
            DispatchMessageResp resp,
            LifecycleStateProvider lifecycle) {
        GatewayPushStatus status = GatewayPushServerHandler.classifyDispatchResp(resp);
        if (status == GatewayPushStatus.NO_CONN && lifecycle != null && lifecycle.isDrainingOrStopping()) {
            return GatewayPushStatus.REJECTED;
        }
        return status;
    }

    private static GatewayPushResult toPushResult(GatewayPushStatus status) {
        return switch (status) {
            case DELIVERED -> GatewayPushResult.delivered();
            case NO_CONN -> GatewayPushResult.noConn();
            case UNWRITABLE -> GatewayPushResult.unwritable(status.getDesc());
            case REJECTED -> GatewayPushResult.rejected(status.getDesc());
            case FAILED -> GatewayPushResult.failed(status.getDesc());
        };
    }
}
