package com.cheeseocean.im.infra.state.lock;

import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.store.lock.DistributedLeaseLock;
import org.slf4j.Logger;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * 基于 Redis {@code SET NX PX} 与原子 Lua compare-and-delete 的分布式租约锁实现。
 *
 * @author xxxcrel
 */
public class RedisDistributedLeaseLock implements DistributedLeaseLock {

    private static final Logger log = CommonLoggers.POSTMASTER;
    private static final DefaultRedisScript<Long> RELEASE_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) end return 0",
            Long.class);

    private final StringRedisTemplate redisTemplate;

    public RedisDistributedLeaseLock(StringRedisTemplate redisTemplate) {
        this.redisTemplate = Objects.requireNonNull(redisTemplate, "redisTemplate");
    }

    @Override
    public Optional<String> tryAcquire(String lockKey, long leaseMillis) {
        if (lockKey == null || lockKey.isBlank()) {
            return Optional.empty();
        }
        String ownerToken = UUID.randomUUID().toString();
        long boundedLeaseMillis = Math.max(1_000L, leaseMillis);
        try {
            Boolean acquired = redisTemplate.opsForValue()
                    .setIfAbsent(lockKey, ownerToken, Duration.ofMillis(boundedLeaseMillis));
            return Boolean.TRUE.equals(acquired) ? Optional.of(ownerToken) : Optional.empty();
        } catch (RuntimeException exception) {
            log.debug("Failed to acquire Redis lease lock, lockKey={}", lockKey, exception);
            return Optional.empty();
        }
    }

    @Override
    public void release(String lockKey, String ownerToken) {
        if (lockKey == null || lockKey.isBlank() || ownerToken == null || ownerToken.isBlank()) {
            return;
        }
        try {
            redisTemplate.execute(RELEASE_SCRIPT, List.of(lockKey), ownerToken);
        } catch (RuntimeException exception) {
            log.debug("Failed to release Redis lease lock, lockKey={}", lockKey, exception);
        }
    }
}
