package com.cheeseocean.im.infra.state.rejection;

import com.cheeseocean.im.common.core.constants.RedisKeys;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
import com.cheeseocean.im.common.core.store.rejection.SendRejectionStore;
import com.cheeseocean.im.common.core.util.ObjectMapperFactory;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 基于单 key Redis HASH 的发送拒收终态存储实现。
 *
 * <p>Key 为 {@code cheese_im:send:rej:<senderId>}，field 为 {@code {conversationId}|{clientMsgId}}，
 * value 为紧凑 JSON，通过单次原子 Lua 脚本写入并设置 7 天 TTL，单发送者上限 {@value #MAX_ENTRIES_PER_SENDER} 条，
 * 避免引入独立 DB 表或线性散键及 BigKey 膨胀。</p>
 *
 * @author xxxcrel
 */
public class RedisSendRejectionStore implements SendRejectionStore {

    static final long KEY_TTL_SECONDS = Duration.ofDays(7).toSeconds();
    static final int MAX_ENTRIES_PER_SENDER = 2048;

    private static final DefaultRedisScript<Long> RECORD_SCRIPT = new DefaultRedisScript<>("""
            local key = KEYS[1]
            local field = ARGV[1]
            local value = ARGV[2]
            local ttl = tonumber(ARGV[3]) or 0
            local maxEntries = tonumber(ARGV[4]) or 0
            if maxEntries > 0 and redis.call('HEXISTS', key, field) == 0 then
                if redis.call('HLEN', key) >= maxEntries then
                    return 0
                end
            end
            redis.call('HSET', key, field, value)
            if ttl > 0 then
                local curTtl = redis.call('TTL', key)
                if curTtl == -2 or curTtl == -1 or curTtl < ttl then
                    redis.call('EXPIRE', key, ttl)
                end
            end
            return 1
            """, Long.class);

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    public RedisSendRejectionStore(StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper == null ? ObjectMapperFactory.createDefaultMapper() : objectMapper;
    }

    @Override
    public void recordRejection(
            String senderId,
            String conversationId,
            String clientMsgId,
            String serverMsgId,
            int errorCode,
            long rejectedAt) {
        if (isBlank(senderId) || isBlank(conversationId) || isBlank(clientMsgId)) {
            return;
        }
        String key = RedisKeys.sendRejection(senderId);
        String field = buildField(conversationId, clientMsgId);
        String json;
        try {
            json = objectMapper.writeValueAsString(new StoredPayload(serverMsgId, errorCode, rejectedAt));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to serialize send rejection record", ex);
        }
        Long stored = redisTemplate.execute(
                RECORD_SCRIPT,
                List.of(key),
                field,
                json,
                String.valueOf(KEY_TTL_SECONDS),
                String.valueOf(MAX_ENTRIES_PER_SENDER));
        if (Long.valueOf(0L).equals(stored)) {
            CommonLoggers.POSTMASTER.warn(
                    "event=send_rejection_cap_reached conversationId={} clientMsgId={} maxEntries={}",
                    conversationId, clientMsgId, MAX_ENTRIES_PER_SENDER);
        }
    }

    @Override
    public Map<String, RejectionRecord> findRejections(
            String senderId,
            String conversationId,
            Collection<String> clientMsgIds) {
        if (isBlank(senderId) || isBlank(conversationId) || clientMsgIds == null || clientMsgIds.isEmpty()) {
            return Map.of();
        }
        List<String> validIds = new ArrayList<>(clientMsgIds.size());
        List<Object> fields = new ArrayList<>(clientMsgIds.size());
        for (String clientMsgId : clientMsgIds) {
            if (!isBlank(clientMsgId)) {
                validIds.add(clientMsgId);
                fields.add(buildField(conversationId, clientMsgId));
            }
        }
        if (validIds.isEmpty()) {
            return Map.of();
        }
        List<Object> rawValues = redisTemplate.opsForHash().multiGet(RedisKeys.sendRejection(senderId), fields);
        if (rawValues == null || rawValues.isEmpty()) {
            return Map.of();
        }
        Map<String, RejectionRecord> results = new LinkedHashMap<>();
        int count = Math.min(validIds.size(), rawValues.size());
        for (int i = 0; i < count; i++) {
            Object raw = rawValues.get(i);
            if (!(raw instanceof String json) || json.isBlank()) {
                continue;
            }
            try {
                StoredPayload payload = objectMapper.readValue(json, StoredPayload.class);
                if (payload != null) {
                    results.put(
                            validIds.get(i),
                            new RejectionRecord(payload.serverMsgId(), payload.errorCode(), payload.rejectedAt()));
                }
            } catch (JsonProcessingException ex) {
                CommonLoggers.POSTMASTER.warn(
                        "event=send_rejection_decode_failed conversationId={} clientMsgId={}",
                        conversationId, validIds.get(i), SafeLogSanitizer.sanitizeThrowable(ex));
            }
        }
        return results;
    }

    private static String buildField(String conversationId, String clientMsgId) {
        return conversationId + "|" + clientMsgId;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private record StoredPayload(
            @JsonProperty("s") String serverMsgId,
            @JsonProperty("e") int errorCode,
            @JsonProperty("t") long rejectedAt) {
    }
}
