package com.cheeseocean.im.infra.state.conversation;

import com.cheeseocean.im.common.core.constants.RedisKeys;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.infra.state.redis.RedisClusterSafeBatchExecutor;
import com.cheeseocean.im.infra.state.redis.RedisClusterSafeBatchExecutor.LuaInvocation;
import org.springframework.data.redis.connection.ReturnType;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * 基于 Redis 的会话热水位状态存储。
 *
 * <p>活跃会话水位（{@code uc:*} 与 {@code conv:maxSeq:*}）默认携带 7 天 TTL，冷读缺失时回源 Mongo。</p>
 *
 * @author xxxcrel
 */
public class RedisConversationStateStore implements ConversationStateStore {

    /** 默认会话热状态保留 7 天，冷数据读缺失时由业务层从 Mongo 回源。 */
    public static final long DEFAULT_TTL_SECONDS = 604_800L;

    private static final DefaultRedisScript<List<?>> ADVANCE_READ_STATE_SCRIPT =
            RedisClusterSafeBatchExecutor.listScript(advanceReadStateLua());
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
    private static final DefaultRedisScript<Long> ADVANCE_USER_MAX_SEQ_AWARE_SCRIPT = new DefaultRedisScript<>("""
            local maxKey = KEYS[1]
            local unreadKey = KEYS[2]
            local requested = tonumber(ARGV[1]) or 0
            local ttlSeconds = tonumber(ARGV[2]) or 0
            local minBatchSeq = tonumber(ARGV[3]) or 0
            local rawMax = redis.call('GET', maxKey)
            local current = tonumber(rawMax) or 0
            local rawUnread = redis.call('GET', unreadKey)
            if requested <= current then
                if ttlSeconds > 0 then
                    redis.call('EXPIRE', maxKey, ttlSeconds)
                    if rawUnread ~= false and rawUnread ~= nil then
                        redis.call('EXPIRE', unreadKey, ttlSeconds)
                    end
                end
                return current
            end
            redis.call('SET', maxKey, requested)
            if ttlSeconds > 0 then
                redis.call('EXPIRE', maxKey, ttlSeconds)
            end
            local delta = 0
            for i = 4, #ARGV do
                local seq = tonumber(ARGV[i]) or 0
                if seq > current then
                    delta = delta + 1
                end
            end
            if rawUnread ~= false and rawUnread ~= nil then
                if delta > 0 then
                    redis.call('INCRBY', unreadKey, delta)
                end
                if ttlSeconds > 0 then
                    redis.call('EXPIRE', unreadKey, ttlSeconds)
                end
            elseif rawMax == false or rawMax == nil then
                if minBatchSeq == 1 then
                    redis.call('SET', unreadKey, delta)
                    if ttlSeconds > 0 then
                        redis.call('EXPIRE', unreadKey, ttlSeconds)
                    end
                end
            end
            return requested
            """, Long.class);
    private static final DefaultRedisScript<Long> ADVANCE_DURABLE_SEQ_SCRIPT = new DefaultRedisScript<>("""
            local current = tonumber(redis.call('GET', KEYS[1])) or 0
            local requested = tonumber(ARGV[1]) or 0
            local ttlSeconds = tonumber(ARGV[2]) or 0
            if requested > current then
                redis.call('SET', KEYS[1], requested)
                current = requested
            end
            if ttlSeconds > 0 then
                redis.call('EXPIRE', KEYS[1], ttlSeconds)
            end
            return current
            """, Long.class);
    private static final DefaultRedisScript<Long> WARM_UNREAD_STATE_SCRIPT = new DefaultRedisScript<>("""
            local readKey = KEYS[1]
            local maxKey = KEYS[2]
            local unreadKey = KEYS[3]
            local expectedReadSeq = tonumber(ARGV[1]) or 0
            local expectedMaxSeq = tonumber(ARGV[2]) or 0
            local exactUnread = tonumber(ARGV[3]) or 0
            local ttlSeconds = tonumber(ARGV[4]) or 0
            local currentRead = tonumber(redis.call('GET', readKey)) or 0
            local currentMax = tonumber(redis.call('GET', maxKey)) or 0
            if currentMax > expectedMaxSeq or currentRead > expectedReadSeq then
                return 0
            end
            if expectedReadSeq > currentRead then
                redis.call('SET', readKey, expectedReadSeq)
            end
            if expectedMaxSeq > currentMax then
                redis.call('SET', maxKey, expectedMaxSeq)
            end
            if exactUnread < 0 then exactUnread = 0 end
            redis.call('SET', unreadKey, exactUnread)
            if ttlSeconds > 0 then
                if expectedReadSeq > 0 or currentRead > 0 then
                    redis.call('EXPIRE', readKey, ttlSeconds)
                end
                if expectedMaxSeq > 0 or currentMax > 0 then
                    redis.call('EXPIRE', maxKey, ttlSeconds)
                end
                redis.call('EXPIRE', unreadKey, ttlSeconds)
            end
            return 1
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
        if (conversationId == null || conversationId.isBlank() || seq <= 0L) {
            return;
        }
        // 使用单调递增 Lua 推进会话最大水位，防止 DLT 重放或延迟乱序覆盖回退 conv:maxSeq。
        redisTemplate.execute(
                ADVANCE_DURABLE_SEQ_SCRIPT,
                List.of(RedisKeys.convMaxSeq(conversationId)),
                String.valueOf(seq),
                String.valueOf(Math.max(0L, ttlSeconds)));
    }

    @Override
    public void setConversationMaxSeqBatch(Map<String, Long> maxSeqByConversation) {
        if (maxSeqByConversation == null || maxSeqByConversation.isEmpty()) {
            return;
        }
        if (maxSeqByConversation.size() == 1) {
            Map.Entry<String, Long> single = maxSeqByConversation.entrySet().iterator().next();
            if (single.getKey() != null && single.getValue() != null) {
                setConversationMaxSeq(single.getKey(), single.getValue());
            }
            return;
        }
        String ttlArg = String.valueOf(Math.max(0L, ttlSeconds));
        List<LuaInvocation> invocations = new ArrayList<>(maxSeqByConversation.size());
        for (Map.Entry<String, Long> entry : maxSeqByConversation.entrySet()) {
            if (entry.getKey() != null && !entry.getKey().isBlank() && entry.getValue() != null && entry.getValue() > 0L) {
                invocations.add(new LuaInvocation(
                        List.of(RedisKeys.convMaxSeq(entry.getKey())),
                        List.of(String.valueOf(entry.getValue()), ttlArg)));
            }
        }
        if (!invocations.isEmpty()) {
            RedisClusterSafeBatchExecutor.executeLuaBatch(
                    redisTemplate, ADVANCE_DURABLE_SEQ_SCRIPT, ReturnType.INTEGER, invocations);
        }
    }

    @Override
    public Long getConversationMaxSeq(String conversationId) {
        return parseLong(redisTemplate.opsForValue().get(RedisKeys.convMaxSeq(conversationId)));
    }

    @Override
    public Map<String, Long> getConversationMaxSeqBatch(List<String> conversationIds) {
        return batchGetLongs(conversationIds, RedisKeys::convMaxSeq);
    }

    @Override
    public void advanceConversationDurableSeqBatch(Map<String, Long> durableSeqByConversation) {
        if (durableSeqByConversation == null || durableSeqByConversation.isEmpty()) {
            return;
        }
        String ttlArg = String.valueOf(Math.max(0L, ttlSeconds));
        List<LuaInvocation> invocations = new ArrayList<>(durableSeqByConversation.size());
        for (Map.Entry<String, Long> entry : durableSeqByConversation.entrySet()) {
            if (entry.getKey() != null && !entry.getKey().isBlank()
                    && entry.getValue() != null && entry.getValue() > 0L) {
                invocations.add(new LuaInvocation(
                        List.of(RedisKeys.convDurableSeq(entry.getKey())),
                        List.of(String.valueOf(entry.getValue()), ttlArg)));
            }
        }
        if (invocations.isEmpty()) {
            return;
        }
        if (invocations.size() == 1) {
            LuaInvocation single = invocations.get(0);
            redisTemplate.execute(ADVANCE_DURABLE_SEQ_SCRIPT, single.keys(), single.args().toArray(Object[]::new));
            return;
        }
        RedisClusterSafeBatchExecutor.executeLuaBatch(
                redisTemplate, ADVANCE_DURABLE_SEQ_SCRIPT, ReturnType.INTEGER, invocations);
    }

    @Override
    public Long getConversationDurableSeq(String conversationId) {
        if (conversationId == null || conversationId.isBlank()) {
            return null;
        }
        return parseLong(redisTemplate.opsForValue().get(RedisKeys.convDurableSeq(conversationId)));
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
    public void advanceUserMaxSeq(
            String userId,
            String conversationId,
            long maxSeq,
            long minBatchSeq,
            List<Long> unreadSeqs) {
        List<String> args = seqAwareAdvanceArgs(maxSeq, minBatchSeq, unreadSeqs);
        redisTemplate.execute(
                ADVANCE_USER_MAX_SEQ_AWARE_SCRIPT,
                List.of(RedisKeys.userMaxSeq(userId, conversationId), RedisKeys.userUnread(userId, conversationId)),
                args.toArray(Object[]::new));
    }

    @Override
    public void advanceUserMaxSeqBatch(List<UserMaxSeqAdvance> updates) {
        if (updates == null || updates.isEmpty()) {
            return;
        }
        String ttlArg = String.valueOf(Math.max(0L, ttlSeconds));
        List<LuaInvocation> legacyInvocations = new ArrayList<>();
        List<LuaInvocation> seqAwareInvocations = new ArrayList<>();
        for (UserMaxSeqAdvance update : updates) {
            if (update == null || update.userId() == null || update.conversationId() == null) {
                continue;
            }
            List<String> keys = List.of(
                    RedisKeys.userMaxSeq(update.userId(), update.conversationId()),
                    RedisKeys.userUnread(update.userId(), update.conversationId()));
            if (update.minBatchSeq() > 0L) {
                seqAwareInvocations.add(new LuaInvocation(
                        keys,
                        seqAwareAdvanceArgs(update.maxSeq(), update.minBatchSeq(), update.unreadSeqs())));
            } else {
                legacyInvocations.add(new LuaInvocation(
                        keys,
                        List.of(
                                String.valueOf(update.maxSeq()),
                                String.valueOf(Math.max(0, update.unreadDelta())),
                                ttlArg)));
            }
        }
        if (!legacyInvocations.isEmpty()) {
            RedisClusterSafeBatchExecutor.executeLuaBatch(
                    redisTemplate, ADVANCE_USER_MAX_SCRIPT, ReturnType.INTEGER, legacyInvocations);
        }
        if (!seqAwareInvocations.isEmpty()) {
            RedisClusterSafeBatchExecutor.executeLuaBatch(
                    redisTemplate, ADVANCE_USER_MAX_SEQ_AWARE_SCRIPT, ReturnType.INTEGER, seqAwareInvocations);
        }
    }

    @Override
    public Long getUserMaxSeq(String userId, String conversationId) {
        return parseLong(redisTemplate.opsForValue().get(RedisKeys.userMaxSeq(userId, conversationId)));
    }

    @Override
    public Map<String, Long> getUserMaxSeqBatch(String userId, List<String> conversationIds) {
        if (userId == null || conversationIds == null || conversationIds.isEmpty()) {
            return Map.of();
        }
        return batchGetLongs(conversationIds, convId -> RedisKeys.userMaxSeq(userId, convId));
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
    public Map<String, Long> getUserReadSeqBatch(String userId, List<String> conversationIds) {
        if (userId == null || conversationIds == null || conversationIds.isEmpty()) {
            return Map.of();
        }
        return batchGetLongs(conversationIds, convId -> RedisKeys.userReadSeq(userId, convId));
    }

    @Override
    public ReadState advanceReadState(
            String userId,
            String conversationId,
            long requestedReadSeq,
            long knownReadSeq,
            long knownMaxSeq) {
        return advanceReadState(userId, conversationId, requestedReadSeq, knownReadSeq, knownMaxSeq, null);
    }

    @Override
    public ReadState advanceReadState(
            String userId,
            String conversationId,
            long requestedReadSeq,
            long knownReadSeq,
            long knownMaxSeq,
            Integer exactUnreadAfterRead) {
        List<String> keys = List.of(
                RedisKeys.userReadSeq(userId, conversationId),
                RedisKeys.userMaxSeq(userId, conversationId),
                RedisKeys.userUnread(userId, conversationId));
        List<?> result = exactUnreadAfterRead == null
                ? redisTemplate.execute(
                        ADVANCE_READ_STATE_SCRIPT,
                        keys,
                        String.valueOf(requestedReadSeq),
                        String.valueOf(Math.max(knownReadSeq, 0L)),
                        String.valueOf(Math.max(knownMaxSeq, 0L)),
                        String.valueOf(Math.max(0L, ttlSeconds)))
                : redisTemplate.execute(
                        ADVANCE_READ_STATE_SCRIPT,
                        keys,
                        String.valueOf(requestedReadSeq),
                        String.valueOf(Math.max(knownReadSeq, 0L)),
                        String.valueOf(Math.max(knownMaxSeq, 0L)),
                        String.valueOf(Math.max(0L, ttlSeconds)),
                        String.valueOf(Math.max(0, exactUnreadAfterRead)));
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
        Integer value = getUnreadOrNull(userId, conversationId);
        return value == null ? 0 : value;
    }

    @Override
    public Integer getUnreadOrNull(String userId, String conversationId) {
        Long value = parseLong(redisTemplate.opsForValue().get(RedisKeys.userUnread(userId, conversationId)));
        return value == null ? null : (int) Math.min(Integer.MAX_VALUE, Math.max(0L, value));
    }

    @Override
    public Map<String, Integer> getUnreadOrNullBatch(String userId, List<String> conversationIds) {
        if (userId == null || conversationIds == null || conversationIds.isEmpty()) {
            return Map.of();
        }
        Map<String, Long> raw = batchGetLongs(conversationIds, convId -> RedisKeys.userUnread(userId, convId));
        if (raw.isEmpty()) {
            return Map.of();
        }
        Map<String, Integer> result = new LinkedHashMap<>(raw.size());
        for (Map.Entry<String, Long> entry : raw.entrySet()) {
            result.put(entry.getKey(), (int) Math.min(Integer.MAX_VALUE, Math.max(0L, entry.getValue())));
        }
        return result;
    }

    private Map<String, Long> batchGetLongs(
            List<String> conversationIds,
            Function<String, String> keyBuilder) {
        if (conversationIds == null || conversationIds.isEmpty()) {
            return Map.of();
        }
        List<String> distinctIds = new ArrayList<>(conversationIds.size());
        List<String> keys = new ArrayList<>(conversationIds.size());
        Set<String> seen = new HashSet<>(conversationIds.size());
        for (String convId : conversationIds) {
            if (convId != null && seen.add(convId)) {
                distinctIds.add(convId);
                keys.add(keyBuilder.apply(convId));
            }
        }
        if (keys.isEmpty()) {
            return Map.of();
        }
        List<String> values = RedisClusterSafeBatchExecutor.executeGets(redisTemplate, keys);
        Map<String, Long> result = new LinkedHashMap<>(distinctIds.size());
        for (int i = 0; i < distinctIds.size() && i < values.size(); i++) {
            Long parsed = parseLong(values.get(i));
            if (parsed != null) {
                result.put(distinctIds.get(i), parsed);
            }
        }
        return result;
    }

    @Override
    public void warmUnreadState(
            String userId,
            String conversationId,
            long expectedMaxSeq,
            long expectedReadSeq,
            int exactUnread) {
        redisTemplate.execute(
                WARM_UNREAD_STATE_SCRIPT,
                List.of(
                        RedisKeys.userReadSeq(userId, conversationId),
                        RedisKeys.userMaxSeq(userId, conversationId),
                        RedisKeys.userUnread(userId, conversationId)),
                String.valueOf(Math.max(0L, expectedReadSeq)),
                String.valueOf(Math.max(0L, expectedMaxSeq)),
                String.valueOf(Math.max(0, exactUnread)),
                String.valueOf(Math.max(0L, ttlSeconds)));
    }

    @Override
    public void invalidateUnread(String userId, String conversationId) {
        redisTemplate.delete(RedisKeys.userUnread(userId, conversationId));
    }

    @Override
    public void invalidateUnreadBatch(Collection<String> userIds, String conversationId) {
        if (userIds == null || userIds.isEmpty() || conversationId == null || conversationId.isBlank()) {
            return;
        }
        List<String> keys = new ArrayList<>(userIds.size());
        for (String userId : userIds) {
            if (userId != null && !userId.isBlank()) {
                keys.add(RedisKeys.userUnread(userId, conversationId));
            }
        }
        if (keys.isEmpty()) {
            return;
        }
        if (keys.size() == 1) {
            redisTemplate.delete(keys.get(0));
            return;
        }
        RedisClusterSafeBatchExecutor.executeDeletes(redisTemplate, keys);
    }

    @Override
    public void setUnread(String userId, String conversationId, int unreadCount) {
        setWithOptionalTtl(
                RedisKeys.userUnread(userId, conversationId),
                String.valueOf(Math.max(unreadCount, 0)));
    }

    private List<String> seqAwareAdvanceArgs(long maxSeq, long minBatchSeq, List<Long> unreadSeqs) {
        List<String> args = new ArrayList<>(3 + (unreadSeqs == null ? 0 : unreadSeqs.size()));
        args.add(String.valueOf(maxSeq));
        args.add(String.valueOf(Math.max(0L, ttlSeconds)));
        args.add(String.valueOf(Math.max(0L, minBatchSeq)));
        if (unreadSeqs != null) {
            for (Long seq : unreadSeqs) {
                if (seq != null && seq > 0L) {
                    args.add(String.valueOf(seq));
                }
            }
        }
        return args;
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
                local exactUnread = tonumber(ARGV[5])

                local currentReadSeq = tonumber(redis.call('GET', readKey)) or knownReadSeq
                if currentReadSeq < knownReadSeq then currentReadSeq = knownReadSeq end
                local currentMaxSeq = tonumber(redis.call('GET', maxKey)) or knownMaxSeq
                if currentMaxSeq < knownMaxSeq then currentMaxSeq = knownMaxSeq end

                local nextReadSeq = requestedReadSeq
                if nextReadSeq > currentMaxSeq then nextReadSeq = currentMaxSeq end
                if nextReadSeq < currentReadSeq then nextReadSeq = currentReadSeq end
                local changed = 0
                if nextReadSeq > currentReadSeq then changed = 1 end

                local rawUnread = redis.call('GET', unreadKey)
                local storedUnread = tonumber(rawUnread)
                local unread = storedUnread or 0
                local writeUnread = false
                local deleteUnread = false

                if changed == 1 then
                    if nextReadSeq >= currentMaxSeq then
                        unread = 0
                        writeUnread = true
                    elseif exactUnread ~= nil and exactUnread >= 0 and currentMaxSeq <= knownMaxSeq then
                        unread = exactUnread
                        writeUnread = true
                    else
                        unread = 0
                        deleteUnread = true
                    end
                else
                    if storedUnread == nil then
                        if nextReadSeq >= currentMaxSeq then
                            unread = 0
                            writeUnread = true
                        elseif exactUnread ~= nil and exactUnread >= 0 and currentMaxSeq <= knownMaxSeq then
                            unread = exactUnread
                            writeUnread = true
                        end
                    end
                end

                redis.call('SET', readKey, nextReadSeq)
                redis.call('SET', maxKey, currentMaxSeq)
                if deleteUnread then
                    redis.call('DEL', unreadKey)
                elseif writeUnread then
                    redis.call('SET', unreadKey, unread)
                end
                if ttlSeconds > 0 then
                    redis.call('EXPIRE', readKey, ttlSeconds)
                    redis.call('EXPIRE', maxKey, ttlSeconds)
                    if not deleteUnread and (writeUnread or storedUnread ~= nil) then
                        redis.call('EXPIRE', unreadKey, ttlSeconds)
                    end
                end
                return {nextReadSeq, unread, changed}
                """;
    }
}
