package com.cheeseocean.im.common.core.store.conversation.redis;

import com.cheeseocean.im.common.core.constants.RedisKeys;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.infra.state.redis.RedisClusterSafeBatchExecutor;
import com.cheeseocean.im.infra.state.redis.RedisClusterSafeBatchExecutor.LuaInvocation;
import org.springframework.data.redis.connection.ReturnType;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 基于 Redis 的会话热水位状态存储。
 *
 * <p>为什么附带可配 TTL：活跃会话水位属于热缓存，持久化真相在 Mongo；
 * 为 {@code uc:*} 与 {@code conv:maxSeq:*} 设定默认 7 天 TTL 可防止百万用户冷会话永久占满 Redis 内存。</p>
 */
public class RedisConversationStateStore implements ConversationStateStore {

    /** 默认会话热状态保留 7 天，冷数据读缺失时由业务层从 Mongo 回源。 */
    public static final long DEFAULT_TTL_SECONDS = 604_800L;

    private static final DefaultRedisScript<List> ADVANCE_READ_STATE_SCRIPT =
            new DefaultRedisScript<>(advanceReadStateLua(), List.class);
    private static final DefaultRedisScript<Long> ADVANCE_USER_MAX_SCRIPT = new DefaultRedisScript<>("""
            local current = tonumber(redis.call('GET', KEYS[1])) or 0
            local requested = tonumber(ARGV[1]) or 0
            local ttlSeconds = tonumber(ARGV[3]) or 0
            if requested <= current then
                if ttlSeconds > 0 then
                    redis.call('EXPIRE', KEYS[1], ttlSeconds)
                end
                return current
            end
            redis.call('SET', KEYS[1], requested)
            local unreadDelta = tonumber(ARGV[2]) or 0
            if unreadDelta > 0 then redis.call('INCRBY', KEYS[2], unreadDelta) end
            if ttlSeconds > 0 then
                redis.call('EXPIRE', KEYS[1], ttlSeconds)
                if unreadDelta > 0 then
                    redis.call('EXPIRE', KEYS[2], ttlSeconds)
                end
            end
            return requested
            """, Long.class);

    private final StringRedisTemplate redisTemplate;
    private final long ttlSeconds;

    public RedisConversationStateStore(StringRedisTemplate redisTemplate) {
        this(redisTemplate, DEFAULT_TTL_SECONDS);
    }

    public RedisConversationStateStore(StringRedisTemplate redisTemplate, long ttlSeconds) {
        this.redisTemplate = Objects.requireNonNull(redisTemplate, "redisTemplate");
        this.ttlSeconds = ttlSeconds;
    }

    @Override
    public void setConversationMaxSeq(String conversationId, long seq) {
        setWithOptionalTtl(RedisKeys.convMaxSeq(conversationId), String.valueOf(seq));
    }

    @Override
    public Long getConversationMaxSeq(String conversationId) {
        return parseLong(redisTemplate.opsForValue().get(RedisKeys.convMaxSeq(conversationId)));
    }

    @Override
    public void setUserMaxSeq(String userId, String conversationId, long seq) {
        setWithOptionalTtl(RedisKeys.userMaxSeq(userId, conversationId), String.valueOf(seq));
    }

    @Override
    public void advanceUserMaxSeq(String userId, String conversationId, long maxSeq, int unreadDelta) {
        redisTemplate.execute(ADVANCE_USER_MAX_SCRIPT, List.of(
                        RedisKeys.userMaxSeq(userId, conversationId), RedisKeys.userUnread(userId, conversationId)),
                String.valueOf(maxSeq),
                String.valueOf(Math.max(0, unreadDelta)),
                String.valueOf(Math.max(0L, ttlSeconds)));
    }

    @Override
    public void advanceUserMaxSeqBatch(List<UserMaxSeqAdvance> updates) {
        if (updates == null || updates.isEmpty()) {
            return;
        }
        String ttlArg = String.valueOf(Math.max(0L, ttlSeconds));
        List<LuaInvocation> invocations = new ArrayList<>(updates.size());
        for (UserMaxSeqAdvance update : updates) {
            if (update == null || update.userId() == null || update.conversationId() == null) {
                continue;
            }
            invocations.add(new LuaInvocation(
                    List.of(
                            RedisKeys.userMaxSeq(update.userId(), update.conversationId()),
                            RedisKeys.userUnread(update.userId(), update.conversationId())),
                    List.of(
                            String.valueOf(update.maxSeq()),
                            String.valueOf(Math.max(0, update.unreadDelta())),
                            ttlArg)));
        }
        if (invocations.isEmpty()) {
            return;
        }
        RedisClusterSafeBatchExecutor.executeLuaBatch(
                redisTemplate, ADVANCE_USER_MAX_SCRIPT, ReturnType.INTEGER, invocations);
    }

    @Override
    public Long getUserMaxSeq(String userId, String conversationId) {
        return parseLong(redisTemplate.opsForValue().get(RedisKeys.userMaxSeq(userId, conversationId)));
    }

    @Override
    public void setUserReadSeq(String userId, String conversationId, long seq) {
        setWithOptionalTtl(RedisKeys.userReadSeq(userId, conversationId), String.valueOf(seq));
    }

    @Override
    public Long getUserReadSeq(String userId, String conversationId) {
        return parseLong(redisTemplate.opsForValue().get(RedisKeys.userReadSeq(userId, conversationId)));
    }

    @Override
    public ReadState advanceReadState(String userId, String conversationId, long requestedReadSeq,
                                      long knownReadSeq, long knownMaxSeq) {
        List<String> keys = List.of(
                RedisKeys.userReadSeq(userId, conversationId),
                RedisKeys.userMaxSeq(userId, conversationId),
                RedisKeys.userUnread(userId, conversationId));
        List<?> result = redisTemplate.execute(
                ADVANCE_READ_STATE_SCRIPT,
                keys,
                String.valueOf(requestedReadSeq),
                String.valueOf(Math.max(knownReadSeq, 0L)),
                String.valueOf(Math.max(knownMaxSeq, 0L)),
                String.valueOf(Math.max(0L, ttlSeconds)));
        if (result == null || result.size() < 3) {
            throw new IllegalStateException("Redis advance read state returned an invalid result");
        }
        long readSeq = Long.parseLong(String.valueOf(result.get(0)));
        long unread = Long.parseLong(String.valueOf(result.get(1)));
        boolean changed = Long.parseLong(String.valueOf(result.get(2))) == 1L;
        return new ReadState(readSeq, (int) Math.min(Integer.MAX_VALUE, Math.max(0L, unread)), changed);
    }

    @Override
    public void incrementUnread(String userId, String conversationId) {
        String key = RedisKeys.userUnread(userId, conversationId);
        redisTemplate.opsForValue().increment(key);
        if (ttlSeconds > 0L) {
            redisTemplate.expire(key, Duration.ofSeconds(ttlSeconds));
        }
    }

    @Override
    public int getUnread(String userId, String conversationId) {
        Long value = parseLong(redisTemplate.opsForValue().get(RedisKeys.userUnread(userId, conversationId)));
        return value == null ? 0 : value.intValue();
    }

    @Override
    public void setUnread(String userId, String conversationId, int unreadCount) {
        setWithOptionalTtl(
                RedisKeys.userUnread(userId, conversationId),
                String.valueOf(Math.max(unreadCount, 0)));
    }

    private void setWithOptionalTtl(String key, String value) {
        if (ttlSeconds > 0L) {
            redisTemplate.opsForValue().set(key, value, Duration.ofSeconds(ttlSeconds));
        } else {
            redisTemplate.opsForValue().set(key, value);
        }
    }

    private Long parseLong(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String advanceReadStateLua() {
        return """
                local readKey = KEYS[1]
                local maxKey = KEYS[2]
                local unreadKey = KEYS[3]
                local requestedReadSeq = tonumber(ARGV[1]) or 0
                local knownReadSeq = tonumber(ARGV[2]) or 0
                local knownMaxSeq = tonumber(ARGV[3]) or 0
                local ttlSeconds = tonumber(ARGV[4]) or 0

                local currentReadSeq = tonumber(redis.call('GET', readKey)) or knownReadSeq
                if currentReadSeq < knownReadSeq then currentReadSeq = knownReadSeq end
                local currentMaxSeq = tonumber(redis.call('GET', maxKey)) or knownMaxSeq
                if currentMaxSeq < knownMaxSeq then currentMaxSeq = knownMaxSeq end

                local nextReadSeq = requestedReadSeq
                if nextReadSeq > currentMaxSeq then nextReadSeq = currentMaxSeq end
                if nextReadSeq < currentReadSeq then nextReadSeq = currentReadSeq end
                local changed = 0
                if nextReadSeq > currentReadSeq then changed = 1 end
                local unread = currentMaxSeq - nextReadSeq
                if unread < 0 then unread = 0 end

                redis.call('SET', readKey, nextReadSeq)
                redis.call('SET', maxKey, currentMaxSeq)
                redis.call('SET', unreadKey, unread)
                if ttlSeconds > 0 then
                    redis.call('EXPIRE', readKey, ttlSeconds)
                    redis.call('EXPIRE', maxKey, ttlSeconds)
                    redis.call('EXPIRE', unreadKey, ttlSeconds)
                end
                return {nextReadSeq, unread, changed}
                """;
    }
}
