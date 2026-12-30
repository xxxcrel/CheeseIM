package com.cheeseocean.im.infra.state.gateway;

import com.cheeseocean.im.common.core.constants.RedisKeys;
import com.cheeseocean.im.common.core.gateway.GatewayPushEndpointRegistry;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;

/**
 * 基于 Redis 的网关直连推流端点注册与发现适配器。
 *
 * @author xxxcrel
 */
public class RedisGatewayPushEndpointRegistry implements GatewayPushEndpointRegistry {

    private final StringRedisTemplate redisTemplate;

    public RedisGatewayPushEndpointRegistry(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    @Override
    public void register(String nodeId, String endpoint, Duration ttl) {
        if (nodeId == null || nodeId.isBlank() || endpoint == null || endpoint.isBlank()) {
            return;
        }
        String key = RedisKeys.gatewayPushEndpoint(nodeId);
        redisTemplate.opsForValue().set(key, endpoint, ttl);
    }

    @Override
    public String lookup(String nodeId) {
        if (nodeId == null || nodeId.isBlank()) {
            return null;
        }
        return redisTemplate.opsForValue().get(RedisKeys.gatewayPushEndpoint(nodeId));
    }

    @Override
    public void unregisterIfMatches(String nodeId, String expectedEndpoint) {
        if (nodeId == null || nodeId.isBlank() || expectedEndpoint == null || expectedEndpoint.isBlank()) {
            return;
        }
        String key = RedisKeys.gatewayPushEndpoint(nodeId);
        String current = redisTemplate.opsForValue().get(key);
        if (expectedEndpoint.equals(current)) {
            redisTemplate.delete(key);
        }
    }
}
