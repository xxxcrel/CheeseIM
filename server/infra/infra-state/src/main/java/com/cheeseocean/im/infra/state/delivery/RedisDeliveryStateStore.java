package com.cheeseocean.im.infra.state.delivery;

import com.cheeseocean.im.common.core.constants.RedisKeys;
import com.cheeseocean.im.common.core.store.delivery.DeliveryStateStore;
import com.cheeseocean.im.infra.state.redis.RedisClusterSafeBatchExecutor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.util.List;
import java.util.Objects;

/**
 * 基于单槽会话热状态 HASH {@code uc:s:<userId>:<conversationId>}（字段 {@code d:<deviceId>}）的
 * Redis Lua 原子设备送达高水位存储。
 *
 * @author xxxcrel
 */
public class RedisDeliveryStateStore implements DeliveryStateStore {

    public static final long DEFAULT_TTL_SECONDS = 30L * 24 * 60 * 60;
    static final String FIELD_DELIVERED_PREFIX = "d:";

    private static final DefaultRedisScript<List<?>> ADVANCE_FROM_PERSISTED_SCRIPT =
            RedisClusterSafeBatchExecutor.listScript("""
                    local current = tonumber(redis.call('HGET', KEYS[1], ARGV[1])) or 0
                    local bounded = tonumber(ARGV[2]) or 0
                    local persisted = tonumber(ARGV[3]) or 0
                    local previous = math.max(current, persisted)
                    local delivered = math.max(previous, bounded)
                    if delivered > current then
                        local ttl = tonumber(ARGV[4]) or 0
                        local curTtl = ttl > 0 and redis.call('TTL', KEYS[1]) or -1
                        redis.call('HSET', KEYS[1], ARGV[1], delivered)
                        if curTtl == -2 or (curTtl >= 0 and curTtl < ttl) then
                            redis.call('EXPIRE', KEYS[1], ttl)
                        end
                    end
                    return {delivered, bounded > previous and 1 or 0, bounded < previous and 1 or 0}
                    """);

    private static final DefaultRedisScript<List<?>> ADVANCE_WITHIN_HOT_MAX_SCRIPT =
            RedisClusterSafeBatchExecutor.listScript("""
                    local vals = redis.call('HMGET', KEYS[1], 'm', ARGV[1])
                    local maxSeq = tonumber(vals[1]) or 0
                    local current = tonumber(vals[2])
                    if maxSeq <= 0 or not current then return {-1, 0, 0} end
                    local requested = tonumber(ARGV[2]) or 0
                    local bounded = math.min(requested, maxSeq)
                    if bounded <= 0 then return {0, 0, 0} end
                    if bounded <= current then return {current, 0, bounded < current and 1 or 0} end
                    redis.call('HSET', KEYS[1], ARGV[1], bounded)
                    local ttl = tonumber(ARGV[3]) or 0
                    if ttl > 0 then
                        local curTtl = redis.call('TTL', KEYS[1])
                        if curTtl >= 0 and curTtl < ttl then redis.call('EXPIRE', KEYS[1], ttl) end
                    end
                    return {bounded, 1, 0}
                    """);

    private final StringRedisTemplate redisTemplate;
    private final long ttlSeconds;

    public RedisDeliveryStateStore(StringRedisTemplate redisTemplate) {
        this(redisTemplate, DEFAULT_TTL_SECONDS);
    }

    public RedisDeliveryStateStore(StringRedisTemplate redisTemplate, long ttlSeconds) {
        this.redisTemplate = Objects.requireNonNull(redisTemplate, "redisTemplate");
        this.ttlSeconds = Math.max(0L, ttlSeconds);
    }

    @Override
    public AdvanceResult advanceFromPersisted(
            String userId, String deviceId, String conversationId, long boundedSeq, long persistedSeq) {
        List<?> result = redisTemplate.execute(
                ADVANCE_FROM_PERSISTED_SCRIPT,
                List.of(RedisKeys.userConvState(userId, conversationId)),
                deviceDeliveredField(deviceId),
                String.valueOf(boundedSeq),
                String.valueOf(persistedSeq),
                String.valueOf(ttlSeconds));
        return parseResult(result);
    }

    @Override
    public AdvanceResult advanceWithinHotMax(
            String userId, String deviceId, String conversationId, long requestedSeq) {
        List<?> result = redisTemplate.execute(
                ADVANCE_WITHIN_HOT_MAX_SCRIPT,
                List.of(RedisKeys.userConvState(userId, conversationId)),
                deviceDeliveredField(deviceId),
                String.valueOf(requestedSeq),
                String.valueOf(ttlSeconds));
        return parseResult(result);
    }

    private static AdvanceResult parseResult(List<?> result) {
        if (result == null || result.size() != 3) {
            throw new IllegalStateException("Redis delivery state returned an invalid result");
        }
        long deliveredSeq = Long.parseLong(String.valueOf(result.get(0)));
        if (deliveredSeq < 0L) {
            return null;
        }
        return new AdvanceResult(
                deliveredSeq,
                Long.parseLong(String.valueOf(result.get(1))) == 1L,
                Long.parseLong(String.valueOf(result.get(2))) == 1L);
    }

    static String deviceDeliveredField(String deviceId) {
        return FIELD_DELIVERED_PREFIX + deviceId;
    }
}
