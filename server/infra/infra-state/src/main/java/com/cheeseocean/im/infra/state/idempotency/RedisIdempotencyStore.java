package com.cheeseocean.im.infra.state.idempotency;

import com.cheeseocean.im.common.core.store.idempotency.IdempotencyStore;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.Objects;

/**
 * 基于 Redis 的跨节点幂等键存储实现。
 *
 * @author xxxcrel
 */
public class RedisIdempotencyStore implements IdempotencyStore {

    private final StringRedisTemplate redisTemplate;

    public RedisIdempotencyStore(StringRedisTemplate redisTemplate) {
        this.redisTemplate = Objects.requireNonNull(redisTemplate, "redisTemplate");
    }

    @Override
    public boolean putIfAbsent(String key, Duration ttl) {
        Boolean inserted = redisTemplate.opsForValue().setIfAbsent(key, "1", ttl);
        return Boolean.TRUE.equals(inserted);
    }

    @Override
    public void release(String key) {
        if (key == null || key.isBlank()) {
            return;
        }
        redisTemplate.delete(key);
    }
}
