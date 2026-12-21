package com.cheeseocean.im.infra.state.sequence;

import com.cheeseocean.im.common.core.store.sequence.conversation.ConversationSeqCacheResult;
import com.cheeseocean.im.common.core.store.sequence.conversation.ConversationSeqCacheStore;
import com.cheeseocean.im.common.core.store.sequence.conversation.ConversationSeqLockLostException;
import com.cheeseocean.im.common.core.store.sequence.conversation.ConversationSeqRangeState;
import com.cheeseocean.im.infra.state.redis.RedisClusterSafeBatchExecutor;
import com.cheeseocean.im.infra.state.redis.RedisClusterSafeBatchExecutor.LuaInvocation;
import org.springframework.data.redis.connection.ReturnType;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Redis 会话 seq 缓存段实现，单 key HASH 保存：
 * <ul>
 *   <li>{@code CURR}：当前已消费到的最大 seq</li>
 *   <li>{@code LAST}：当前缓存段上界</li>
 *   <li>{@code TIME}：最近分配时间</li>
 *   <li>{@code LOCK}：扩段锁 owner</li>
 * </ul>
 *
 * @author xxxcrel
 */
public class RedisConversationSeqCacheStore implements ConversationSeqCacheStore {

    private final StringRedisTemplate redisTemplate;
    private final long lockTtlSeconds;
    private final long dataTtlSeconds;
    private final DefaultRedisScript<List<?>> allocateScript;
    private final DefaultRedisScript<Long> installScript;
    private final DefaultRedisScript<Long> releaseLockScript;
    private final DefaultRedisScript<Long> discardUntrustedScript;

    public RedisConversationSeqCacheStore(StringRedisTemplate redisTemplate, long lockTtlSeconds, long dataTtlSeconds) {
        this.redisTemplate = Objects.requireNonNull(redisTemplate, "redisTemplate");
        this.lockTtlSeconds = lockTtlSeconds;
        this.dataTtlSeconds = dataTtlSeconds;
        this.allocateScript = RedisClusterSafeBatchExecutor.listScript(allocateLua());
        this.installScript = new DefaultRedisScript<>(installLua(), Long.class);
        this.releaseLockScript = new DefaultRedisScript<>(releaseLockLua(), Long.class);
        this.discardUntrustedScript = new DefaultRedisScript<>(discardUntrustedLua(), Long.class);
    }

    @Override
    public ConversationSeqCacheResult allocate(String conversationId, int size, long nowMillis) {
        Objects.requireNonNull(conversationId, "conversationId");
        // owner 在 MISS / EXHAUSTED 时用于 install 阶段校验扩段拥有者。
        String owner = UUID.randomUUID().toString();
        List<?> result = redisTemplate.execute(
                allocateScript,
                Collections.singletonList(key(conversationId)),
                String.valueOf(size),
                owner,
                String.valueOf(lockTtlSeconds),
                String.valueOf(dataTtlSeconds),
                String.valueOf(nowMillis)
        );
        if (result == null || result.isEmpty()) {
            throw new IllegalStateException("Redis conversation seq allocate returned empty result");
        }
        return parseAllocateResult(result, nowMillis);
    }

    @Override
    public Map<String, ConversationSeqCacheResult> allocateBatch(
            Map<String, Integer> sizeByConversation,
            long nowMillis) {
        if (sizeByConversation == null || sizeByConversation.isEmpty()) {
            return Map.of();
        }
        if (sizeByConversation.size() == 1) {
            Map.Entry<String, Integer> single = sizeByConversation.entrySet().iterator().next();
            return Map.of(single.getKey(), allocate(single.getKey(), single.getValue(), nowMillis));
        }
        List<String> conversationIds = new ArrayList<>(sizeByConversation.size());
        List<LuaInvocation> invocations = new ArrayList<>(sizeByConversation.size());
        String lockArg = String.valueOf(lockTtlSeconds);
        String dataArg = String.valueOf(dataTtlSeconds);
        String nowArg = String.valueOf(nowMillis);
        for (Map.Entry<String, Integer> entry : sizeByConversation.entrySet()) {
            String conversationId = Objects.requireNonNull(entry.getKey(), "conversationId");
            int size = Objects.requireNonNull(entry.getValue(), "size");
            conversationIds.add(conversationId);
            invocations.add(new LuaInvocation(
                    Collections.singletonList(key(conversationId)),
                    List.of(String.valueOf(size), UUID.randomUUID().toString(), lockArg, dataArg, nowArg)
            ));
        }
        List<Object> rawResults = RedisClusterSafeBatchExecutor.executeLuaBatch(
                redisTemplate,
                allocateScript,
                ReturnType.MULTI,
                invocations
        );
        if (rawResults.size() != conversationIds.size()) {
            throw new IllegalStateException("Redis conversation seq allocateBatch returned mismatched size: "
                    + rawResults.size() + " != " + conversationIds.size());
        }
        Map<String, ConversationSeqCacheResult> results = new LinkedHashMap<>(conversationIds.size());
        for (int i = 0; i < conversationIds.size(); i++) {
            Object raw = rawResults.get(i);
            if (!(raw instanceof List<?> list) || list.isEmpty()) {
                throw new IllegalStateException("Redis conversation seq allocateBatch returned empty result for "
                        + conversationIds.get(i));
            }
            results.put(conversationIds.get(i), parseAllocateResult(list, nowMillis));
        }
        return results;
    }

    private ConversationSeqCacheResult parseAllocateResult(List<?> result, long nowMillis) {
        long state = parseLong(result.get(0));
        return switch ((int) state) {
            case 0 -> new ConversationSeqCacheResult(
                    ConversationSeqRangeState.ALLOCATED,
                    parseLong(result.get(1)),
                    parseLong(result.get(2)),
                    null,
                    parseLong(result.get(3))
            );
            case 1 -> new ConversationSeqCacheResult(
                    ConversationSeqRangeState.MISS,
                    0L,
                    0L,
                    decodeString(result.get(1)),
                    parseLong(result.get(2))
            );
            case 2 -> new ConversationSeqCacheResult(ConversationSeqRangeState.LOCKED, 0L, 0L, null, nowMillis);
            case 3 -> new ConversationSeqCacheResult(
                    ConversationSeqRangeState.EXHAUSTED,
                    parseLong(result.get(1)),
                    parseLong(result.get(2)),
                    decodeString(result.get(3)),
                    parseLong(result.get(4))
            );
            default -> throw new IllegalStateException("Unknown Redis conversation seq state: " + state);
        };
    }

    @Override
    public void install(
            String conversationId,
            String ownerToken,
            long currentSeq,
            long lastSeq,
            long timestampMillis) {
        // install 负责把 Mongo 已预留出的新号段写回 Redis，并释放锁。
        Long result = redisTemplate.execute(
                installScript,
                Collections.singletonList(key(conversationId)),
                ownerToken,
                String.valueOf(dataTtlSeconds),
                String.valueOf(currentSeq),
                String.valueOf(lastSeq),
                String.valueOf(timestampMillis)
        );
        if (result == null) {
            throw new IllegalStateException("Redis conversation seq install returned null");
        }
        if (result == 2L) {
            throw new ConversationSeqLockLostException(conversationId);
        }
    }

    @Override
    public void releaseLock(String conversationId, String ownerToken) {
        if (conversationId == null || conversationId.isBlank() || ownerToken == null || ownerToken.isBlank()) {
            return;
        }
        redisTemplate.execute(
                releaseLockScript,
                Collections.singletonList(key(conversationId)),
                ownerToken);
    }

    @Override
    public long getCachedMaxSeq(String conversationId) {
        Object value = redisTemplate.opsForHash().get(key(conversationId), "CURR");
        return value == null ? 0L : parseLong(value);
    }

    @Override
    public void discardUntrustedSegment(String conversationId, long maxLastSeqToDiscard) {
        if (conversationId == null || conversationId.isBlank() || maxLastSeqToDiscard <= 0L) {
            return;
        }
        redisTemplate.execute(
                discardUntrustedScript,
                Collections.singletonList(key(conversationId)),
                String.valueOf(maxLastSeqToDiscard));
    }

    @Override
    public void clear(String conversationId) {
        redisTemplate.delete(key(conversationId));
    }

    private String key(String conversationId) {
        return "im:seq:conv:" + conversationId;
    }

    private static String releaseLockLua() {
        return """
                if redis.call('HGET', KEYS[1], 'LOCK') == ARGV[1] then
                    redis.call('HDEL', KEYS[1], 'LOCK')
                    return 1
                end
                return 0
                """;
    }

    private long parseLong(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        return Long.parseLong(decodeString(value));
    }

    private String decodeString(Object value) {
        if (value instanceof byte[] bytes) {
            return new String(bytes, StandardCharsets.UTF_8);
        }
        return String.valueOf(value);
    }

    private String allocateLua() {
        return """
                local key = KEYS[1]
                local size = tonumber(ARGV[1])
                local owner = ARGV[2]
                local lockSeconds = tonumber(ARGV[3])
                local dataSeconds = tonumber(ARGV[4])
                -- 统一使用 Redis 服务端时钟判锁过期，消除多 Pod 间 NTP 时钟漂移破坏互斥性。
                local redisTime = redis.call('TIME')
                local nowMillis = tonumber(redisTime[1]) * 1000 + math.floor(tonumber(redisTime[2]) / 1000)
                if redis.call('EXISTS', key) == 0 then
                    -- 首次 miss：当前调用方拿锁并写入 LOCK_UNTIL，后续回源存储层初始化缓存段
                    redis.call('HSET', key, 'LOCK', owner, 'LOCK_UNTIL', nowMillis + lockSeconds * 1000)
                    redis.call('EXPIRE', key, lockSeconds)
                    return {1, owner, nowMillis}
                end
                local lockOwner = redis.call('HGET', key, 'LOCK')
                if lockOwner then
                    local lockUntil = tonumber(redis.call('HGET', key, 'LOCK_UNTIL')) or 0
                    if lockUntil == 0 or nowMillis < lockUntil then
                        -- 已被其他节点锁定且租约未过期，当前调用方等待重试
                        return {2}
                    end
                    -- 租约已过期：必须立即清除旧 LOCK，避免原锁持有者唤醒后在 installLua 中凭旧 owner 覆盖新分配的 CURR。
                    redis.call('HDEL', key, 'LOCK', 'LOCK_UNTIL')
                end
                local currSeq = tonumber(redis.call('HGET', key, 'CURR'))
                local lastSeq = tonumber(redis.call('HGET', key, 'LAST'))
                if not currSeq or not lastSeq then
                    -- 仅剩过期 MISS 占位键时重新由当前调用方接管初始化
                    redis.call('HSET', key, 'LOCK', owner, 'LOCK_UNTIL', nowMillis + lockSeconds * 1000)
                    redis.call('EXPIRE', key, lockSeconds)
                    return {1, owner, nowMillis}
                end
                if size == 0 then
                    -- 读取当前 maxSeq，不触发扩段
                    redis.call('EXPIRE', key, dataSeconds)
                    local setTime = redis.call('HGET', key, 'TIME')
                    if not setTime then setTime = 0 end
                    return {0, currSeq, lastSeq, setTime}
                end
                local nextSeq = currSeq + size
                if nextSeq > lastSeq then
                    -- 当前缓存段已耗尽，仅写入带过期时间戳的锁字段，不将整条 seq Hash 的 TTL 缩短为 3s。
                    redis.call('HSET', key, 'LOCK', owner, 'LOCK_UNTIL', nowMillis + lockSeconds * 1000)
                    redis.call('HSET', key, 'TIME', nowMillis)
                    redis.call('EXPIRE', key, dataSeconds)
                    return {3, currSeq, lastSeq, owner, nowMillis}
                end
                redis.call('HSET', key, 'CURR', nextSeq)
                redis.call('HSET', key, 'TIME', nowMillis)
                redis.call('EXPIRE', key, dataSeconds)
                -- 正常命中缓存段时，返回分配前 currentSeq
                return {0, currSeq, lastSeq, nowMillis}
                """;
    }

    private static String discardUntrustedLua() {
        return """
                local key = KEYS[1]
                local maxLast = tonumber(ARGV[1]) or 0
                local lastSeq = tonumber(redis.call('HGET', key, 'LAST'))
                if lastSeq ~= nil and lastSeq <= maxLast then
                    redis.call('DEL', key)
                    return 1
                end
                return 0
                """;
    }

    private String installLua() {
        return """
                local key = KEYS[1]
                local owner = ARGV[1]
                local dataSeconds = tonumber(ARGV[2])
                local currSeq = tonumber(ARGV[3])
                local lastSeq = tonumber(ARGV[4])
                local nowMillis = tonumber(ARGV[5])
                if redis.call('EXISTS', key) == 0 then
                    -- key 已过期、被清理或 Redis 切主丢失：调用方已失去扩段锁，禁止盲写潜在陈旧号段，强制重试重新申请。
                    return 2
                end
                if redis.call('HGET', key, 'LOCK') ~= owner then
                    -- 只允许锁拥有者安装新段，避免并发扩段互相覆盖
                    return 2
                end
                local existingCurr = tonumber(redis.call('HGET', key, 'CURR'))
                local existingLast = tonumber(redis.call('HGET', key, 'LAST'))
                if (existingCurr ~= nil and currSeq < existingCurr)
                        or (existingLast ~= nil and lastSeq < existingLast) then
                    -- 禁止任何路径将 CURR 或 LAST 回退到更小值
                    redis.call('HDEL', key, 'LOCK', 'LOCK_UNTIL')
                    return 2
                end
                redis.call('HDEL', key, 'LOCK', 'LOCK_UNTIL')
                redis.call('HSET', key, 'CURR', currSeq, 'LAST', lastSeq, 'TIME', nowMillis)
                redis.call('EXPIRE', key, dataSeconds)
                return 0
                """;
    }
}
