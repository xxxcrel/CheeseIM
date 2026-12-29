package com.cheeseocean.im.infra.state.conversation;

import com.cheeseocean.im.common.core.constants.RedisKeys;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.infra.state.redis.RedisClusterSafeBatchExecutor;
import com.cheeseocean.im.infra.state.redis.RedisClusterSafeBatchExecutor.LuaInvocation;
import org.springframework.data.redis.connection.ReturnType;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

/**
 * 基于 Redis 的会话热水位状态存储。
 *
 * <p>单用户单会话状态收敛于单 HASH {@code uc:s:<userId>:<conversationId>}（字段 {@code r}=readSeq、
 * {@code m}=maxSeq、{@code u}=unread），天然单槽零 {@code CROSSSLOT}；活跃会话水位
 * （{@code uc:s:*} 与 {@code conv:maxSeq:*}）默认携带 7 天 TTL，冷读缺失时回源主存储；
 * {@code conv:view_ready:*} 独立使用较短 TTL（默认 600 秒），配合删除预占位 {@code DEL:*}、
 * 冷未命中探针 {@code P:*} 与版本化 CAS 防止陈旧就绪态长期驻留。</p>
 *
 * @author xxxcrel
 */
public class RedisConversationStateStore implements ConversationStateStore {

    /** 默认会话热状态保留 7 天，冷数据读缺失时由业务层从主存储回源。 */
    public static final long DEFAULT_TTL_SECONDS = 604_800L;
    /** 会话视图就绪标记独立默认 TTL（10 分钟），作为 Redis 极端故障下的硬收敛上界。 */
    public static final long DEFAULT_VIEW_READY_TTL_SECONDS = 600L;
    /** 删除事务进行中预占位令牌与冷未命中探针令牌的短 TTL 上限（30 秒 / 60 秒）。 */
    static final long DELETE_PENDING_TTL_SECONDS = 30L;
    static final long PROBE_TOKEN_TTL_SECONDS = 60L;

    static final String FIELD_READ_SEQ = "r";
    static final String FIELD_MAX_SEQ = "m";
    static final String FIELD_UNREAD = "u";

    private static final DefaultRedisScript<List<?>> ADVANCE_READ_STATE_SCRIPT =
            RedisClusterSafeBatchExecutor.listScript(advanceReadStateLua());
    private static final DefaultRedisScript<List<?>> ADVANCE_READ_WITHIN_HOT_MAX_SCRIPT =
            RedisClusterSafeBatchExecutor.listScript(advanceReadWithinHotMaxLua());
    private static final DefaultRedisScript<List<?>> ADVANCE_READ_SEQ_ONLY_SCRIPT =
            RedisClusterSafeBatchExecutor.listScript(advanceReadSeqOnlyLua());
    private static final DefaultRedisScript<Long> ADVANCE_PUBLISHED_STATE_SCRIPT = new DefaultRedisScript<>("""
            local raw = redis.call('GET', KEYS[1])
            local reqSeq = tonumber(ARGV[1]) or 0
            local reqVer = tonumber(ARGV[2]) or 0
            local ttlSeconds = tonumber(ARGV[3]) or 0
            local curSeq = 0
            local curVer = 0
            if raw ~= false and raw ~= nil then
                local sep = string.find(raw, ':', 1, true)
                if sep ~= nil then
                    curSeq = tonumber(string.sub(raw, 1, sep - 1)) or 0
                    curVer = tonumber(string.sub(raw, sep + 1)) or 0
                else
                    curSeq = tonumber(raw) or 0
                end
            end
            if reqSeq > curSeq or (reqSeq == curSeq and reqVer > curVer) then
                redis.call('SET', KEYS[1], tostring(reqSeq) .. ':' .. tostring(reqVer))
                curSeq = reqSeq
            end
            if ttlSeconds > 0 then
                redis.call('EXPIRE', KEYS[1], ttlSeconds)
            end
            return curSeq
            """, Long.class);
    // 先查 TTL 再写入，区分新建 HASH（-2）与已有永久 HASH（-1）。
    private static final DefaultRedisScript<Long> WRITE_USER_FIELD_SCRIPT = new DefaultRedisScript<>("""
            local stateKey = KEYS[1]
            local ttlSeconds = tonumber(ARGV[3]) or 0
            local curTtl = ttlSeconds > 0 and redis.call('TTL', stateKey) or -1
            if ARGV[4] == '1' then
                redis.call('HINCRBY', stateKey, ARGV[1], ARGV[2])
            else
                redis.call('HSET', stateKey, ARGV[1], ARGV[2])
            end
            if curTtl ~= -1 and curTtl < ttlSeconds then
                redis.call('EXPIRE', stateKey, ttlSeconds)
            end
            return 1
            """, Long.class);
    private static final DefaultRedisScript<Long> ADVANCE_USER_MAX_SEQ_AWARE_SCRIPT = new DefaultRedisScript<>("""
            local stateKey = KEYS[1]
            local requested = tonumber(ARGV[1]) or 0
            local ttlSeconds = tonumber(ARGV[2]) or 0
            local curTtl = ttlSeconds > 0 and redis.call('TTL', stateKey) or -1
            local vals = redis.call('HMGET', stateKey, 'm', 'u')
            local rawMax = vals[1]
            local rawUnread = vals[2]
            local current = tonumber(rawMax) or 0
            if requested <= current then
                if curTtl >= 0 and curTtl < ttlSeconds then
                    redis.call('EXPIRE', stateKey, ttlSeconds)
                end
                return current
            end
            redis.call('HSET', stateKey, 'm', requested)
            local delta = 0
            for i = 4, #ARGV do
                local seq = tonumber(ARGV[i]) or 0
                if seq > current then
                    delta = delta + 1
                end
            end
            if rawUnread ~= false and rawUnread ~= nil then
                if delta > 0 then
                    redis.call('HINCRBY', stateKey, 'u', delta)
                end
            end
            if curTtl ~= -1 and curTtl < ttlSeconds then
                redis.call('EXPIRE', stateKey, ttlSeconds)
            end
            return requested
            """, Long.class);
    private static final DefaultRedisScript<Long> ADVANCE_MAX_SEQ_SCRIPT = new DefaultRedisScript<>("""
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
            local stateKey = KEYS[1]
            local expectedReadSeq = tonumber(ARGV[1]) or 0
            local expectedMaxSeq = tonumber(ARGV[2]) or 0
            local exactUnread = tonumber(ARGV[3]) or 0
            local ttlSeconds = tonumber(ARGV[4]) or 0
            local vals = redis.call('HMGET', stateKey, 'r', 'm')
            local rawRead = vals[1]
            local rawMax = vals[2]
            local currentRead = tonumber(rawRead) or 0
            local currentMax = tonumber(rawMax) or 0
            if currentMax > expectedMaxSeq or currentRead > expectedReadSeq then
                return 0
            end
            local nextRead = currentRead
            if expectedReadSeq > nextRead then nextRead = expectedReadSeq end
            local nextMax = currentMax
            if expectedMaxSeq > nextMax then nextMax = expectedMaxSeq end
            if exactUnread < 0 then exactUnread = 0 end
            local args = {'u', exactUnread}
            if nextRead > 0 or (rawRead ~= false and rawRead ~= nil) then
                table.insert(args, 'r')
                table.insert(args, nextRead)
            end
            if nextMax > 0 or (rawMax ~= false and rawMax ~= nil) then
                table.insert(args, 'm')
                table.insert(args, nextMax)
            end
            local curTtl = ttlSeconds > 0 and redis.call('TTL', stateKey) or -1
            redis.call('HSET', stateKey, unpack(args))
            if curTtl ~= -1 and curTtl < ttlSeconds then
                redis.call('EXPIRE', stateKey, ttlSeconds)
            end
            return 1
            """, Long.class);
    private static final DefaultRedisScript<String> CLAIM_VIEW_PROBE_SCRIPT = new DefaultRedisScript<>("""
            local key = KEYS[1]
            local probeVal = ARGV[1]
            local ttlSeconds = tonumber(ARGV[2]) or 0
            local current = redis.call('GET', key)
            if current ~= false and current ~= nil then
                return current
            end
            if ttlSeconds > 0 then
                redis.call('SET', key, probeVal, 'EX', ttlSeconds)
            else
                redis.call('SET', key, probeVal)
            end
            return probeVal
            """, String.class);
    private static final DefaultRedisScript<Long> MARK_VIEW_READY_CAS_SCRIPT = new DefaultRedisScript<>("""
            local key = KEYS[1]
            local hasExpected = ARGV[1]
            local expected = ARGV[2]
            local readyVal = ARGV[3]
            local ttlSeconds = tonumber(ARGV[4]) or 0
            local current = redis.call('GET', key)
            if current == readyVal then
                if ttlSeconds > 0 then
                    redis.call('EXPIRE', key, ttlSeconds)
                end
                return 1
            end
            if current ~= false and current ~= nil and string.sub(current, 1, 4) == 'DEL:' then
                return 0
            end
            if string.sub(readyVal, 1, 2) == 'R:' and current ~= false and current ~= nil and string.sub(current, 1, 2) == 'R:' then
                local curVer = tonumber(string.sub(current, 3))
                local targetVer = tonumber(string.sub(readyVal, 3))
                if curVer ~= nil and targetVer ~= nil and curVer > targetVer then
                    return 0
                end
            end
            if hasExpected == '0' then
                if current ~= false and current ~= nil then
                    return 0
                end
            else
                if current ~= expected then
                    return 0
                end
            end
            redis.call('SET', key, readyVal)
            if ttlSeconds > 0 then
                redis.call('EXPIRE', key, ttlSeconds)
            end
            return 1
            """, Long.class);

    private final StringRedisTemplate redisTemplate;
    private final long ttlSeconds;
    private final long viewReadyTtlSeconds;

    public RedisConversationStateStore(StringRedisTemplate redisTemplate) {
        this(redisTemplate, DEFAULT_TTL_SECONDS, DEFAULT_VIEW_READY_TTL_SECONDS);
    }

    public RedisConversationStateStore(StringRedisTemplate redisTemplate, long ttlSeconds) {
        this(
                redisTemplate,
                ttlSeconds,
                ttlSeconds <= 0L ? 0L : Math.min(ttlSeconds, DEFAULT_VIEW_READY_TTL_SECONDS));
    }

    public RedisConversationStateStore(
            StringRedisTemplate redisTemplate,
            long ttlSeconds,
            long viewReadyTtlSeconds) {
        this.redisTemplate = Objects.requireNonNull(redisTemplate, "redisTemplate");
        this.ttlSeconds = ttlSeconds;
        this.viewReadyTtlSeconds = viewReadyTtlSeconds;
    }

    @Override
    public void setConversationMaxSeq(String conversationId, long seq) {
        if (conversationId == null || conversationId.isBlank() || seq <= 0L) {
            return;
        }
        // 使用单调递增 Lua 推进会话最大水位，防止 DLT 重放或延迟乱序覆盖回退 conv:maxSeq。
        redisTemplate.execute(
                ADVANCE_MAX_SEQ_SCRIPT,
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
                    redisTemplate, ADVANCE_MAX_SEQ_SCRIPT, ReturnType.INTEGER, invocations);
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
    public void advanceConversationPublished(String conversationId, long seq, long membershipVersion) {
        if (conversationId == null || conversationId.isBlank() || seq <= 0L) {
            return;
        }
        setConversationMaxSeq(conversationId, seq);
        if (membershipVersion > 0L) {
            redisTemplate.execute(
                    ADVANCE_PUBLISHED_STATE_SCRIPT,
                    List.of(RedisKeys.convPublishedState(conversationId)),
                    String.valueOf(seq),
                    String.valueOf(membershipVersion),
                    String.valueOf(Math.max(0L, ttlSeconds)));
        }
    }

    @Override
    public void advanceConversationPublishedBatch(Map<String, PublishedProgress> publishedByConversation) {
        if (publishedByConversation == null || publishedByConversation.isEmpty()) {
            return;
        }
        Map<String, Long> maxSeqs = new LinkedHashMap<>(publishedByConversation.size());
        String ttlArg = String.valueOf(Math.max(0L, ttlSeconds));
        List<LuaInvocation> versioned = new ArrayList<>();
        for (Map.Entry<String, PublishedProgress> entry : publishedByConversation.entrySet()) {
            String convId = entry.getKey();
            PublishedProgress progress = entry.getValue();
            if (convId == null || convId.isBlank() || progress == null || progress.seq() <= 0L) {
                continue;
            }
            maxSeqs.put(convId, progress.seq());
            if (progress.membershipVersion() > 0L) {
                versioned.add(new LuaInvocation(
                        List.of(RedisKeys.convPublishedState(convId)),
                        List.of(String.valueOf(progress.seq()), String.valueOf(progress.membershipVersion()), ttlArg)));
            }
        }
        if (!maxSeqs.isEmpty()) {
            setConversationMaxSeqBatch(maxSeqs);
        }
        if (versioned.size() == 1) {
            LuaInvocation single = versioned.get(0);
            redisTemplate.execute(
                    ADVANCE_PUBLISHED_STATE_SCRIPT, single.keys(), single.args().toArray(Object[]::new));
        } else if (!versioned.isEmpty()) {
            RedisClusterSafeBatchExecutor.executeLuaBatch(
                    redisTemplate, ADVANCE_PUBLISHED_STATE_SCRIPT, ReturnType.INTEGER, versioned);
        }
    }

    @Override
    public PublishedProgress getConversationPublished(String conversationId) {
        if (conversationId == null || conversationId.isBlank()) {
            return null;
        }
        PublishedProgress parsed = parsePublishedProgress(
                redisTemplate.opsForValue().get(RedisKeys.convPublishedState(conversationId)));
        Long maxSeq = getConversationMaxSeq(conversationId);
        if (parsed != null && (maxSeq == null || parsed.seq() >= maxSeq)) {
            return parsed;
        }
        if (maxSeq != null && maxSeq > 0L) {
            return new PublishedProgress(maxSeq, 0L);
        }
        return parsed;
    }

    @Override
    public Map<String, PublishedProgress> getConversationPublishedBatch(List<String> conversationIds) {
        if (conversationIds == null || conversationIds.isEmpty()) {
            return Map.of();
        }
        List<String> valid = conversationIds.stream()
                .filter(id -> id != null && !id.isBlank())
                .distinct()
                .toList();
        if (valid.isEmpty()) {
            return Map.of();
        }
        List<String> pubKeys = valid.stream().map(RedisKeys::convPublishedState).toList();
        List<String> rawPubs = RedisClusterSafeBatchExecutor.executeGets(redisTemplate, pubKeys);
        Map<String, Long> maxSeqs = getConversationMaxSeqBatch(valid);
        Map<String, PublishedProgress> result = new LinkedHashMap<>(valid.size());
        for (int i = 0; i < valid.size(); i++) {
            String convId = valid.get(i);
            PublishedProgress parsed = i < rawPubs.size() ? parsePublishedProgress(rawPubs.get(i)) : null;
            Long maxSeq = maxSeqs.get(convId);
            if (parsed != null && (maxSeq == null || parsed.seq() >= maxSeq)) {
                result.put(convId, parsed);
            } else if (maxSeq != null && maxSeq > 0L) {
                result.put(convId, new PublishedProgress(maxSeq, 0L));
            } else if (parsed != null) {
                result.put(convId, parsed);
            }
        }
        return result;
    }

    @Override
    public void setUserMaxSeq(String userId, String conversationId, long seq) {
        setHashFieldWithOptionalTtl(RedisKeys.userConvState(userId, conversationId), FIELD_MAX_SEQ, String.valueOf(seq));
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
                List.of(RedisKeys.userConvState(userId, conversationId)),
                args.toArray(Object[]::new));
    }

    @Override
    public void advanceUserMaxSeqBatch(List<UserMaxSeqAdvance> updates) {
        if (updates == null || updates.isEmpty()) {
            return;
        }
        List<LuaInvocation> invocations = new ArrayList<>(updates.size());
        for (UserMaxSeqAdvance update : updates) {
            if (update == null || update.userId() == null || update.conversationId() == null) {
                continue;
            }
            List<String> keys = List.of(RedisKeys.userConvState(update.userId(), update.conversationId()));
            invocations.add(new LuaInvocation(
                    keys,
                    seqAwareAdvanceArgs(update.maxSeq(), update.minBatchSeq(), update.unreadSeqs())));
        }
        if (!invocations.isEmpty()) {
            RedisClusterSafeBatchExecutor.executeLuaBatch(
                    redisTemplate, ADVANCE_USER_MAX_SEQ_AWARE_SCRIPT, ReturnType.INTEGER, invocations);
        }
    }

    @Override
    public Long getUserMaxSeq(String userId, String conversationId) {
        return parseLong(getHashFieldValue(RedisKeys.userConvState(userId, conversationId), FIELD_MAX_SEQ));
    }

    @Override
    public Map<String, Long> getUserMaxSeqBatch(String userId, List<String> conversationIds) {
        if (userId == null || conversationIds == null || conversationIds.isEmpty()) {
            return Map.of();
        }
        return batchGetHashFieldLongs(conversationIds, convId -> RedisKeys.userConvState(userId, convId), FIELD_MAX_SEQ);
    }

    @Override
    public void setUserReadSeq(String userId, String conversationId, long seq) {
        setHashFieldWithOptionalTtl(RedisKeys.userConvState(userId, conversationId), FIELD_READ_SEQ, String.valueOf(seq));
    }

    @Override
    public Long getUserReadSeq(String userId, String conversationId) {
        return parseLong(getHashFieldValue(RedisKeys.userConvState(userId, conversationId), FIELD_READ_SEQ));
    }

    @Override
    public Map<String, Long> getUserReadSeqBatch(String userId, List<String> conversationIds) {
        if (userId == null || conversationIds == null || conversationIds.isEmpty()) {
            return Map.of();
        }
        return batchGetHashFieldLongs(conversationIds, convId -> RedisKeys.userConvState(userId, convId), FIELD_READ_SEQ);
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
        List<String> keys = List.of(RedisKeys.userConvState(userId, conversationId));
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
    public HotReadAdvanceResult advanceReadWithinHotMax(
            String userId,
            String conversationId,
            long requestedReadSeq,
            boolean approximateUnread) {
        if (userId == null || conversationId == null || requestedReadSeq <= 0L) {
            return null;
        }
        List<String> keys = List.of(RedisKeys.userConvState(userId, conversationId));
        List<?> result = redisTemplate.execute(
                ADVANCE_READ_WITHIN_HOT_MAX_SCRIPT,
                keys,
                String.valueOf(requestedReadSeq),
                approximateUnread ? "1" : "0",
                String.valueOf(Math.max(0L, ttlSeconds)));
        if (result == null || result.size() < 4) {
            return null;
        }
        long readSeq = Long.parseLong(String.valueOf(result.get(0)));
        long unread = Long.parseLong(String.valueOf(result.get(1)));
        boolean changed = Long.parseLong(String.valueOf(result.get(2))) == 1L;
        long hotMax = Long.parseLong(String.valueOf(result.get(3)));
        return new HotReadAdvanceResult(
                new ReadState(readSeq, (int) Math.min(Integer.MAX_VALUE, Math.max(0L, unread)), changed),
                hotMax);
    }

    @Override
    public ReadState advanceReadSeqOnly(
            String userId,
            String conversationId,
            long requestedReadSeq,
            long knownReadSeq,
            long knownMaxSeq) {
        List<String> keys = List.of(RedisKeys.userConvState(userId, conversationId));
        List<?> result = redisTemplate.execute(
                ADVANCE_READ_SEQ_ONLY_SCRIPT,
                keys,
                String.valueOf(requestedReadSeq),
                String.valueOf(Math.max(knownReadSeq, 0L)),
                String.valueOf(Math.max(knownMaxSeq, 0L)),
                String.valueOf(Math.max(0L, ttlSeconds)));
        if (result == null || result.size() < 3) {
            throw new IllegalStateException("Redis advance read seq only returned an invalid result");
        }
        long readSeq = Long.parseLong(String.valueOf(result.get(0)));
        long unread = Long.parseLong(String.valueOf(result.get(1)));
        boolean changed = Long.parseLong(String.valueOf(result.get(2))) == 1L;
        return new ReadState(readSeq, (int) Math.min(Integer.MAX_VALUE, Math.max(0L, unread)), changed);
    }

    @Override
    public void incrementUnread(String userId, String conversationId) {
        redisTemplate.execute(WRITE_USER_FIELD_SCRIPT, List.of(RedisKeys.userConvState(userId, conversationId)),
                FIELD_UNREAD, "1", String.valueOf(ttlSeconds), "1");
    }

    @Override
    public int getUnread(String userId, String conversationId) {
        Integer value = getUnreadOrNull(userId, conversationId);
        return value == null ? 0 : value;
    }

    @Override
    public Integer getUnreadOrNull(String userId, String conversationId) {
        Long value = parseLong(getHashFieldValue(RedisKeys.userConvState(userId, conversationId), FIELD_UNREAD));
        return value == null ? null : (int) Math.min(Integer.MAX_VALUE, Math.max(0L, value));
    }

    @Override
    public Map<String, Integer> getUnreadOrNullBatch(String userId, List<String> conversationIds) {
        if (userId == null || conversationIds == null || conversationIds.isEmpty()) {
            return Map.of();
        }
        Map<String, Long> raw = batchGetHashFieldLongs(
                conversationIds, convId -> RedisKeys.userConvState(userId, convId), FIELD_UNREAD);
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

    private Map<String, Long> batchGetHashFieldLongs(
            List<String> conversationIds,
            Function<String, String> keyBuilder,
            String field) {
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
        List<String> values = RedisClusterSafeBatchExecutor.executeHashFieldGets(redisTemplate, keys, field);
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
                List.of(RedisKeys.userConvState(userId, conversationId)),
                String.valueOf(Math.max(0L, expectedReadSeq)),
                String.valueOf(Math.max(0L, expectedMaxSeq)),
                String.valueOf(Math.max(0, exactUnread)),
                String.valueOf(Math.max(0L, ttlSeconds)));
    }

    @Override
    public void invalidateUnread(String userId, String conversationId) {
        redisTemplate.opsForHash().delete(RedisKeys.userConvState(userId, conversationId), FIELD_UNREAD);
    }

    @Override
    public void invalidateUnreadBatch(Collection<String> userIds, String conversationId) {
        if (userIds == null || userIds.isEmpty() || conversationId == null || conversationId.isBlank()) {
            return;
        }
        List<String> keys = new ArrayList<>(userIds.size());
        for (String userId : userIds) {
            if (userId != null && !userId.isBlank()) {
                keys.add(RedisKeys.userConvState(userId, conversationId));
            }
        }
        if (keys.isEmpty()) {
            return;
        }
        if (keys.size() == 1) {
            redisTemplate.opsForHash().delete(keys.get(0), FIELD_UNREAD);
            return;
        }
        RedisClusterSafeBatchExecutor.executeHashFieldDeletes(redisTemplate, keys, FIELD_UNREAD);
    }

    @Override
    public void setUnread(String userId, String conversationId, int unreadCount) {
        setHashFieldWithOptionalTtl(
                RedisKeys.userConvState(userId, conversationId),
                FIELD_UNREAD,
                String.valueOf(Math.max(unreadCount, 0)));
    }

    @Override
    public String getConversationViewReadyToken(String conversationId) {
        if (conversationId == null || conversationId.isBlank()) {
            return null;
        }
        return redisTemplate.opsForValue().get(RedisKeys.convViewReady(conversationId));
    }

    @Override
    public Map<String, String> getConversationViewReadyTokens(Collection<String> conversationIds) {
        if (conversationIds == null || conversationIds.isEmpty()) {
            return Map.of();
        }
        List<String> distinctIds = new ArrayList<>(conversationIds.size());
        Set<String> seen = new HashSet<>(conversationIds.size());
        for (String conversationId : conversationIds) {
            if (conversationId != null && !conversationId.isBlank() && seen.add(conversationId)) {
                distinctIds.add(conversationId);
            }
        }
        if (distinctIds.isEmpty()) {
            return Map.of();
        }
        if (distinctIds.size() == 1) {
            String singleId = distinctIds.get(0);
            String token = getConversationViewReadyToken(singleId);
            return token == null ? Map.of() : Map.of(singleId, token);
        }
        List<String> keys = new ArrayList<>(distinctIds.size());
        for (String conversationId : distinctIds) {
            keys.add(RedisKeys.convViewReady(conversationId));
        }
        List<String> values = RedisClusterSafeBatchExecutor.executeGets(redisTemplate, keys);
        Map<String, String> result = new LinkedHashMap<>(distinctIds.size());
        for (int i = 0; i < distinctIds.size() && i < values.size(); i++) {
            String value = values.get(i);
            if (value != null) {
                result.put(distinctIds.get(i), value);
            }
        }
        return result;
    }

    @Override
    public String claimConversationViewProbeTokenIfAbsent(String conversationId) {
        if (conversationId == null || conversationId.isBlank()) {
            return null;
        }
        String probeToken = VIEW_PENDING_PROBE_PREFIX + UUID.randomUUID();
        long effectiveProbeTtl = viewReadyTtlSeconds <= 0L
                ? 0L
                : Math.min(viewReadyTtlSeconds, PROBE_TOKEN_TTL_SECONDS);
        return redisTemplate.execute(
                CLAIM_VIEW_PROBE_SCRIPT,
                List.of(RedisKeys.convViewReady(conversationId)),
                probeToken,
                String.valueOf(effectiveProbeTtl));
    }

    @Override
    public Map<String, String> claimConversationViewProbeTokensIfAbsent(Collection<String> conversationIds) {
        if (conversationIds == null || conversationIds.isEmpty()) {
            return Map.of();
        }
        List<String> distinctIds = new ArrayList<>(conversationIds.size());
        Set<String> seen = new HashSet<>(conversationIds.size());
        for (String conversationId : conversationIds) {
            if (conversationId != null && !conversationId.isBlank() && seen.add(conversationId)) {
                distinctIds.add(conversationId);
            }
        }
        if (distinctIds.isEmpty()) {
            return Map.of();
        }
        if (distinctIds.size() == 1) {
            String singleId = distinctIds.get(0);
            String token = claimConversationViewProbeTokenIfAbsent(singleId);
            return token == null ? Map.of() : Map.of(singleId, token);
        }
        long effectiveProbeTtl = viewReadyTtlSeconds <= 0L
                ? 0L
                : Math.min(viewReadyTtlSeconds, PROBE_TOKEN_TTL_SECONDS);
        String ttlArg = String.valueOf(effectiveProbeTtl);
        List<LuaInvocation> invocations = new ArrayList<>(distinctIds.size());
        for (String conversationId : distinctIds) {
            invocations.add(new LuaInvocation(
                    List.of(RedisKeys.convViewReady(conversationId)),
                    List.of(VIEW_PENDING_PROBE_PREFIX + UUID.randomUUID(), ttlArg)));
        }
        List<Object> rawResults = RedisClusterSafeBatchExecutor.executeLuaBatch(
                redisTemplate, CLAIM_VIEW_PROBE_SCRIPT, ReturnType.VALUE, invocations);
        Map<String, String> result = new LinkedHashMap<>(distinctIds.size());
        for (int i = 0; i < distinctIds.size() && i < rawResults.size(); i++) {
            String token = decodeStringValue(rawResults.get(i));
            if (token != null) {
                result.put(distinctIds.get(i), token);
            }
        }
        return result;
    }

    @Override
    public boolean markConversationViewReadyIfUnchanged(
            String conversationId,
            String expectedToken,
            String readyValue) {
        if (conversationId == null || conversationId.isBlank()
                || readyValue == null || readyValue.isBlank()) {
            return false;
        }
        Long updated = redisTemplate.execute(
                MARK_VIEW_READY_CAS_SCRIPT,
                List.of(RedisKeys.convViewReady(conversationId)),
                expectedToken == null ? "0" : "1",
                expectedToken == null ? "" : expectedToken,
                readyValue,
                String.valueOf(Math.max(0L, viewReadyTtlSeconds)));
        return updated != null && updated == 1L;
    }

    @Override
    public void markConversationViewsReadyIfUnchanged(List<ViewReadyCasUpdate> updates) {
        if (updates == null || updates.isEmpty()) {
            return;
        }
        String ttlArg = String.valueOf(Math.max(0L, viewReadyTtlSeconds));
        List<LuaInvocation> invocations = new ArrayList<>(updates.size());
        for (ViewReadyCasUpdate update : updates) {
            if (update == null || update.conversationId() == null || update.conversationId().isBlank()
                    || update.readyValue() == null || update.readyValue().isBlank()) {
                continue;
            }
            String expected = update.expectedToken();
            invocations.add(new LuaInvocation(
                    List.of(RedisKeys.convViewReady(update.conversationId())),
                    List.of(
                            expected == null ? "0" : "1",
                            expected == null ? "" : expected,
                            update.readyValue(),
                            ttlArg)));
        }
        if (invocations.isEmpty()) {
            return;
        }
        if (invocations.size() == 1) {
            LuaInvocation single = invocations.get(0);
            redisTemplate.execute(MARK_VIEW_READY_CAS_SCRIPT, single.keys(), single.args().toArray(Object[]::new));
            return;
        }
        RedisClusterSafeBatchExecutor.executeLuaBatch(
                redisTemplate, MARK_VIEW_READY_CAS_SCRIPT, ReturnType.INTEGER, invocations);
    }

    @Override
    public void markConversationViewDeletePending(String conversationId) {
        if (conversationId == null || conversationId.isBlank()) {
            return;
        }
        long pendingTtl = viewReadyTtlSeconds <= 0L
                ? 0L
                : Math.min(viewReadyTtlSeconds, DELETE_PENDING_TTL_SECONDS);
        setWithExplicitTtl(
                RedisKeys.convViewReady(conversationId),
                VIEW_DELETE_PENDING_PREFIX + UUID.randomUUID(),
                pendingTtl);
    }

    @Override
    public void invalidateConversationViewReady(String conversationId) {
        if (conversationId == null || conversationId.isBlank()) {
            return;
        }
        setWithExplicitTtl(
                RedisKeys.convViewReady(conversationId),
                VIEW_DELETED_PREFIX + UUID.randomUUID(),
                viewReadyTtlSeconds);
    }

    private static String decodeStringValue(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof byte[] bytes) {
            return new String(bytes, StandardCharsets.UTF_8);
        }
        return String.valueOf(raw);
    }

    private void setWithExplicitTtl(String key, String value, long explicitTtlSeconds) {
        if (explicitTtlSeconds > 0L) {
            redisTemplate.opsForValue().set(key, value, Duration.ofSeconds(explicitTtlSeconds));
        } else {
            redisTemplate.opsForValue().set(key, value);
        }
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

    private void setHashFieldWithOptionalTtl(String key, String field, String value) {
        redisTemplate.execute(WRITE_USER_FIELD_SCRIPT, List.of(key), field, value, String.valueOf(ttlSeconds), "0");
    }

    private String getHashFieldValue(String key, String field) {
        return decodeStringValue(redisTemplate.opsForHash().get(key, field));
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

    private PublishedProgress parsePublishedProgress(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        int sep = raw.indexOf(':');
        try {
            if (sep < 0) {
                long seq = Long.parseLong(raw.trim());
                return seq > 0L ? new PublishedProgress(seq, 0L) : null;
            }
            long seq = Long.parseLong(raw.substring(0, sep).trim());
            long ver = Long.parseLong(raw.substring(sep + 1).trim());
            return seq > 0L ? new PublishedProgress(seq, Math.max(0L, ver)) : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String advanceReadWithinHotMaxLua() {
        return """
                local stateKey = KEYS[1]
                local requestedReadSeq = tonumber(ARGV[1]) or 0
                local approximateUnread = tonumber(ARGV[2]) == 1
                local ttlSeconds = tonumber(ARGV[3]) or 0

                local vals = redis.call('HMGET', stateKey, 'r', 'm', 'u')
                local currentRead = tonumber(vals[1])
                local hotMax = tonumber(vals[2])
                if not currentRead or not hotMax or hotMax <= 0 then
                    return nil
                end
                local target = math.min(requestedReadSeq, hotMax)
                if target <= currentRead then
                    return {currentRead, tonumber(vals[3]) or 0, 0, hotMax}
                end
                if target < hotMax and not approximateUnread then
                    return nil
                end
                if target == hotMax then
                    redis.call('HSET', stateKey, 'r', target, 'u', 0)
                else
                    redis.call('HSET', stateKey, 'r', target)
                    redis.call('HDEL', stateKey, 'u')
                end
                if ttlSeconds > 0 then
                    local curTtl = redis.call('TTL', stateKey)
                    if curTtl >= 0 and curTtl < ttlSeconds then
                        redis.call('EXPIRE', stateKey, ttlSeconds)
                    end
                end
                return {target, hotMax - target, 1, hotMax}
                """;
    }

    private static String advanceReadSeqOnlyLua() {
        return """
                local stateKey = KEYS[1]
                local requestedReadSeq = tonumber(ARGV[1]) or 0
                local knownReadSeq = tonumber(ARGV[2]) or 0
                local knownMaxSeq = tonumber(ARGV[3]) or 0
                local ttlSeconds = tonumber(ARGV[4]) or 0

                local currentReadSeq = tonumber(redis.call('HGET', stateKey, 'r')) or knownReadSeq
                if currentReadSeq < knownReadSeq then currentReadSeq = knownReadSeq end

                local nextReadSeq = requestedReadSeq
                if nextReadSeq > knownMaxSeq then nextReadSeq = knownMaxSeq end
                if nextReadSeq < currentReadSeq then nextReadSeq = currentReadSeq end
                local changed = 0
                if nextReadSeq > currentReadSeq then changed = 1 end

                local curTtl = ttlSeconds > 0 and redis.call('TTL', stateKey) or -1
                redis.call('HSET', stateKey, 'r', nextReadSeq)
                redis.call('HDEL', stateKey, 'm', 'u')
                if curTtl ~= -1 and curTtl < ttlSeconds then
                    redis.call('EXPIRE', stateKey, ttlSeconds)
                end
                local remaining = 0
                if knownMaxSeq > nextReadSeq then
                    remaining = knownMaxSeq - nextReadSeq
                end
                return {nextReadSeq, remaining, changed}
                """;
    }

    private static String advanceReadStateLua() {
        return """
                local stateKey = KEYS[1]
                local requestedReadSeq = tonumber(ARGV[1]) or 0
                local knownReadSeq = tonumber(ARGV[2]) or 0
                local knownMaxSeq = tonumber(ARGV[3]) or 0
                local ttlSeconds = tonumber(ARGV[4]) or 0
                local exactUnread = tonumber(ARGV[5])

                local vals = redis.call('HMGET', stateKey, 'r', 'm', 'u')
                local currentReadSeq = tonumber(vals[1]) or knownReadSeq
                if currentReadSeq < knownReadSeq then currentReadSeq = knownReadSeq end
                local currentMaxSeq = tonumber(vals[2]) or knownMaxSeq
                if currentMaxSeq < knownMaxSeq then currentMaxSeq = knownMaxSeq end

                local nextReadSeq = requestedReadSeq
                if nextReadSeq > currentMaxSeq then nextReadSeq = currentMaxSeq end
                if nextReadSeq < currentReadSeq then nextReadSeq = currentReadSeq end
                local changed = 0
                if nextReadSeq > currentReadSeq then changed = 1 end

                local storedUnread = tonumber(vals[3])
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
                end

                local curTtl = ttlSeconds > 0 and redis.call('TTL', stateKey) or -1
                if writeUnread then
                    redis.call('HSET', stateKey, 'r', nextReadSeq, 'm', currentMaxSeq, 'u', unread)
                else
                    redis.call('HSET', stateKey, 'r', nextReadSeq, 'm', currentMaxSeq)
                    if deleteUnread then
                        redis.call('HDEL', stateKey, 'u')
                    end
                end
                if curTtl ~= -1 and curTtl < ttlSeconds then
                    redis.call('EXPIRE', stateKey, ttlSeconds)
                end
                return {nextReadSeq, unread, changed}
                """;
    }
}
