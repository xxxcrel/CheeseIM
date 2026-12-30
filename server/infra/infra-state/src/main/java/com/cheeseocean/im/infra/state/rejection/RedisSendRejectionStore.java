package com.cheeseocean.im.infra.state.rejection;

import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
import com.cheeseocean.im.common.core.store.rejection.SendRejectionStore;
import com.cheeseocean.im.common.core.util.ObjectMapperFactory;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 基于单 key Redis HASH 的发送拒收终态存储实现。
 *
 * <p>Key 为 {@code cheese_im:send:rej:{senderId}}，field 为 {@code {conversationId}|{clientMsgId}}，
 * value 为紧凑 JSON，TTL 固定 7 天，避免引入独立 DB 表或线性散键。</p>
 *
 * @author xxxcrel
 */
public class RedisSendRejectionStore implements SendRejectionStore {

    private static final String KEY_PREFIX = "cheese_im:send:rej:";
    private static final Duration KEY_TTL = Duration.ofDays(7);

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
        String key = buildKey(senderId);
        String field = buildField(conversationId, clientMsgId);
        String json;
        try {
            json = objectMapper.writeValueAsString(new StoredPayload(serverMsgId, errorCode, rejectedAt));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to serialize send rejection record", ex);
        }
        redisTemplate.opsForHash().put(key, field, json);
        redisTemplate.expire(key, KEY_TTL);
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
        List<Object> rawValues = redisTemplate.opsForHash().multiGet(buildKey(senderId), fields);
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

    private static String buildKey(String senderId) {
        return KEY_PREFIX + senderId;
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
