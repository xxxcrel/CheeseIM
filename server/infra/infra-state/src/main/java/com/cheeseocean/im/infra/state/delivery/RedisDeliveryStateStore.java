package com.cheeseocean.im.infra.state.delivery;

import com.cheeseocean.im.common.core.constants.RedisKeys;
import com.cheeseocean.im.common.core.store.delivery.DeliveryStateStore;
import com.cheeseocean.im.infra.state.conversation.RedisConversationStateStore;
import com.cheeseocean.im.infra.state.redis.RedisClusterSafeBatchExecutor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.util.List;
import java.util.Objects;

/**
 * 基于单槽会话热状态 HASH {@code uc:s:<userId>:<conversationId>}（固定字段 {@code d}）的
 * Redis Lua 原子会话送达高水位存储。
 *
 * <p>默认 TTL 与 {@link RedisConversationStateStore#DEFAULT_TTL_SECONDS} 对齐（7 天），
 * 与 {@code r} 共享存活期，避免动态设备字段与长 TTL 放大内存。</p>
 *
 * @author xxxcrel
 */
public class RedisDeliveryStateStore implements DeliveryStateStore {

    public static final long DEFAULT_TTL_SECONDS = RedisConversationStateStore.DEFAULT_TTL_SECONDS;
    static final String FIELD_DELIVERED = "d";

    private static final DefaultRedisScript<List<?>> ADVANCE_FROM_PERSISTED_SCRIPT =
            RedisClusterSafeBatchExecutor.listScript("""
                    local current = tonumber(redis.call('HGET', KEYS[1], 'd')) or 0
                    local bounded = tonumber(ARGV[1]) or 0
                    local persisted = tonumber(ARGV[2]) or 0
                    local previous = math.max(current, persisted)
                    local delivered = math.max(previous, bounded)
                    if delivered > current then
                        local ttl = tonumber(ARGV[3]) or 0
                        local curTtl = ttl > 0 and redis.call('TTL', KEYS[1]) or -1
                        redis.call('HSET', KEYS[1], 'd', delivered)
                        if curTtl == -2 or (curTtl >= 0 and curTtl < ttl) then
                            redis.call('EXPIRE', KEYS[1], ttl)
                        end
                    end
                    return {delivered, bounded > previous and 1 or 0, bounded < previous and 1 or 0}
                    """);

    private static final DefaultRedisScript<List<?>> ADVANCE_IF_PRESENT_SCRIPT =
            RedisClusterSafeBatchExecutor.listScript("""
                    local current = tonumber(redis.call('HGET', KEYS[1], 'd'))
                    if not current then return {-1, 0, 0} end
                    local bounded = tonumber(ARGV[1]) or 0
                    if bounded <= 0 then return {current, 0, current > 0 and 1 or 0} end
                    if bounded <= current then return {current, 0, bounded < current and 1 or 0} end
                    redis.call('HSET', KEYS[1], 'd', bounded)
                    local ttl = tonumber(ARGV[2]) or 0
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
            String userId, String conversationId, long boundedSeq, long persistedSeq) {
        List<?> result = redisTemplate.execute(
                ADVANCE_FROM_PERSISTED_SCRIPT,
                List.of(RedisKeys.userConvState(userId, conversationId)),
                String.valueOf(boundedSeq),
                String.valueOf(persistedSeq),
                String.valueOf(ttlSeconds));
        return parseResult(result);
    }

    @Override
    public AdvanceResult advanceIfPresent(
            String userId, String conversationId, long boundedSeq) {
        List<?> result = redisTemplate.execute(
                ADVANCE_IF_PRESENT_SCRIPT,
                List.of(RedisKeys.userConvState(userId, conversationId)),
                String.valueOf(boundedSeq),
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
}
