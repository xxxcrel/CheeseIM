package com.cheeseocean.im.infra.state.conversation;

import com.cheeseocean.im.common.core.constants.RedisKeys;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.infra.state.redis.RedisClusterSafeBatchExecutor;
import com.cheeseocean.im.infra.state.redis.RedisClusterSafeBatchExecutor.LuaInvocation;
import org.springframework.data.redis.connection.ReturnType;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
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
 * <p>单用户单会话状态收敛于单 HASH {@code uc:s:<userId>:<conversationId>}（仅保存 {@code r}=readSeq
 * 与 {@code d}=deliveredSeq），天然单槽零 {@code CROSSSLOT}；会话已发布上界统一维护在会话级
 * {@code conv:pubState:*} / {@code conv:maxSeq:*}，默认携带 7 天 TTL，冷读缺失时回源主存储。</p>
 *
 * @author xxxcrel
 */
public class RedisConversationStateStore implements ConversationStateStore {

    /** 默认会话热状态保留 7 天，冷数据读缺失时由业务层从主存储回源。 */
    public static final long DEFAULT_TTL_SECONDS = 604_800L;

    static final String FIELD_READ_SEQ = "r";
    static final int MAX_BATCH_CHUNK_SIZE = 500;

    private static final DefaultRedisScript<List<?>> ADVANCE_READ_SEQ_ONLY_SCRIPT =
            RedisClusterSafeBatchExecutor.listScript(advanceReadSeqOnlyLua());
    private static final DefaultRedisScript<List<?>> ADVANCE_READ_SEQ_IF_PRESENT_SCRIPT =
            RedisClusterSafeBatchExecutor.listScript(advanceReadSeqIfPresentLua());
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
        int count = valid.size();
        List<String> combinedKeys = new ArrayList<>(count * 2);
        for (String convId : valid) {
            combinedKeys.add(RedisKeys.convPublishedState(convId));
        }
        for (String convId : valid) {
            combinedKeys.add(RedisKeys.convMaxSeq(convId));
        }
        List<String> rawValues = RedisClusterSafeBatchExecutor.executeGets(redisTemplate, combinedKeys);
        Map<String, PublishedProgress> result = new LinkedHashMap<>(count);
        for (int i = 0; i < count; i++) {
            String convId = valid.get(i);
            PublishedProgress parsed = i < rawValues.size() ? parsePublishedProgress(rawValues.get(i)) : null;
            int maxIndex = count + i;
            Long maxSeq = maxIndex < rawValues.size() ? parseLong(rawValues.get(maxIndex)) : null;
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
    public ReadState advanceReadSeqIfPresent(
            String userId,
            String conversationId,
            long requestedReadSeq,
            long knownMaxSeq) {
        List<String> keys = List.of(RedisKeys.userConvState(userId, conversationId));
        List<?> result = redisTemplate.execute(
                ADVANCE_READ_SEQ_IF_PRESENT_SCRIPT,
                keys,
                String.valueOf(requestedReadSeq),
                String.valueOf(Math.max(knownMaxSeq, 0L)),
                String.valueOf(Math.max(0L, ttlSeconds)));
        return parseReadState(result, true);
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
        return parseReadState(result, false);
    }

    @Override
    public List<ReadState> advanceReadSeqIfPresentBatch(List<ReadAdvanceIfPresentInput> inputs) {
        if (inputs == null || inputs.isEmpty()) {
            return List.of();
        }
        if (inputs.size() == 1) {
            ReadAdvanceIfPresentInput single = inputs.get(0);
            if (single == null) {
                return Collections.singletonList(null);
            }
            return Collections.singletonList(advanceReadSeqIfPresent(
                    single.userId(),
                    single.conversationId(),
                    single.requestedReadSeq(),
                    single.knownMaxSeq()));
        }
        List<ReadState> results = new ArrayList<>(Collections.nCopies(inputs.size(), null));
        String ttlArg = String.valueOf(Math.max(0L, ttlSeconds));
        int initialChunkCapacity = Math.min(inputs.size(), MAX_BATCH_CHUNK_SIZE);
        List<Integer> positions = new ArrayList<>(initialChunkCapacity);
        List<LuaInvocation> chunk = new ArrayList<>(initialChunkCapacity);
        for (int i = 0; i < inputs.size(); i++) {
            ReadAdvanceIfPresentInput input = inputs.get(i);
            if (input == null) {
                continue;
            }
            positions.add(i);
            chunk.add(new LuaInvocation(
                    List.of(RedisKeys.userConvState(input.userId(), input.conversationId())),
                    List.of(
                            String.valueOf(input.requestedReadSeq()),
                            String.valueOf(Math.max(input.knownMaxSeq(), 0L)),
                            ttlArg)));
            if (chunk.size() >= MAX_BATCH_CHUNK_SIZE) {
                executeReadAdvanceBatchChunk(
                        ADVANCE_READ_SEQ_IF_PRESENT_SCRIPT, true, positions, chunk, results);
                positions.clear();
                chunk.clear();
            }
        }
        if (!chunk.isEmpty()) {
            executeReadAdvanceBatchChunk(
                    ADVANCE_READ_SEQ_IF_PRESENT_SCRIPT, true, positions, chunk, results);
        }
        return results;
    }

    @Override
    public List<ReadState> advanceReadSeqOnlyBatch(List<ReadAdvanceOnlyInput> inputs) {
        if (inputs == null || inputs.isEmpty()) {
            return List.of();
        }
        if (inputs.size() == 1) {
            ReadAdvanceOnlyInput single = inputs.get(0);
            if (single == null) {
                return Collections.singletonList(null);
            }
            return Collections.singletonList(advanceReadSeqOnly(
                    single.userId(),
                    single.conversationId(),
                    single.requestedReadSeq(),
                    single.knownReadSeq(),
                    single.knownMaxSeq()));
        }
        List<ReadState> results = new ArrayList<>(Collections.nCopies(inputs.size(), null));
        String ttlArg = String.valueOf(Math.max(0L, ttlSeconds));
        int initialChunkCapacity = Math.min(inputs.size(), MAX_BATCH_CHUNK_SIZE);
        List<Integer> positions = new ArrayList<>(initialChunkCapacity);
        List<LuaInvocation> chunk = new ArrayList<>(initialChunkCapacity);
        for (int i = 0; i < inputs.size(); i++) {
            ReadAdvanceOnlyInput input = inputs.get(i);
            if (input == null) {
                continue;
            }
            positions.add(i);
            chunk.add(new LuaInvocation(
                    List.of(RedisKeys.userConvState(input.userId(), input.conversationId())),
                    List.of(
                            String.valueOf(input.requestedReadSeq()),
                            String.valueOf(Math.max(input.knownReadSeq(), 0L)),
                            String.valueOf(Math.max(input.knownMaxSeq(), 0L)),
                            ttlArg)));
            if (chunk.size() >= MAX_BATCH_CHUNK_SIZE) {
                executeReadAdvanceBatchChunk(
                        ADVANCE_READ_SEQ_ONLY_SCRIPT, false, positions, chunk, results);
                positions.clear();
                chunk.clear();
            }
        }
        if (!chunk.isEmpty()) {
            executeReadAdvanceBatchChunk(
                    ADVANCE_READ_SEQ_ONLY_SCRIPT, false, positions, chunk, results);
        }
        return results;
    }

    private void executeReadAdvanceBatchChunk(
            DefaultRedisScript<List<?>> script,
            boolean allowMissing,
            List<Integer> positions,
            List<LuaInvocation> chunk,
            List<ReadState> results) {
        List<Object> rawResults = RedisClusterSafeBatchExecutor.executeLuaBatch(
                redisTemplate, script, ReturnType.MULTI, chunk);
        if (rawResults.size() != chunk.size()) {
            throw new IllegalStateException("Redis read advance batch returned mismatched result size");
        }
        for (int i = 0; i < chunk.size(); i++) {
            Object raw = rawResults.get(i);
            if (!(raw instanceof List<?> list)) {
                throw new IllegalStateException(allowMissing
                        ? "Redis advance read seq if present returned an invalid result"
                        : "Redis advance read seq only returned an invalid result");
            }
            results.set(positions.get(i), parseReadState(list, allowMissing));
        }
    }

    private static ReadState parseReadState(List<?> result, boolean allowMissing) {
        if (result == null || result.size() < 3) {
            throw new IllegalStateException(allowMissing
                    ? "Redis advance read seq if present returned an invalid result"
                    : "Redis advance read seq only returned an invalid result");
        }
        long readSeq = parseLongElement(result.get(0));
        if (allowMissing && readSeq < 0L) {
            return null;
        }
        long unread = parseLongElement(result.get(1));
        boolean changed = parseLongElement(result.get(2)) == 1L;
        return new ReadState(readSeq, (int) Math.min(Integer.MAX_VALUE, Math.max(0L, unread)), changed);
    }

    private static long parseLongElement(Object raw) {
        if (raw == null) {
            throw new IllegalStateException("Redis read advance returned a null element");
        }
        if (raw instanceof Number number) {
            return number.longValue();
        }
        if (raw instanceof byte[] bytes) {
            return Long.parseLong(new String(bytes, StandardCharsets.UTF_8));
        }
        return Long.parseLong(String.valueOf(raw));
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

    private static String decodeStringValue(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof byte[] bytes) {
            return new String(bytes, StandardCharsets.UTF_8);
        }
        return String.valueOf(raw);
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

    private static String advanceReadSeqIfPresentLua() {
        return """
                local stateKey = KEYS[1]
                local currentReadSeq = tonumber(redis.call('HGET', stateKey, 'r'))
                if not currentReadSeq then return {-1, 0, 0} end

                local requestedReadSeq = tonumber(ARGV[1]) or 0
                local knownMaxSeq = tonumber(ARGV[2]) or 0
                local ttlSeconds = tonumber(ARGV[3]) or 0

                local nextReadSeq = requestedReadSeq
                if nextReadSeq > knownMaxSeq then nextReadSeq = knownMaxSeq end
                if nextReadSeq < currentReadSeq then nextReadSeq = currentReadSeq end
                local changed = 0
                if nextReadSeq > currentReadSeq then
                    changed = 1
                    redis.call('HSET', stateKey, 'r', nextReadSeq)
                end
                if ttlSeconds > 0 then
                    local curTtl = redis.call('TTL', stateKey)
                    if curTtl >= 0 and curTtl < ttlSeconds then
                        redis.call('EXPIRE', stateKey, ttlSeconds)
                    end
                end
                local remaining = 0
                if knownMaxSeq > nextReadSeq then
                    remaining = knownMaxSeq - nextReadSeq
                end
                return {nextReadSeq, remaining, changed}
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
}
