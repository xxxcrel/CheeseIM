package com.cheeseocean.im.common.core.store.session.redis;

import com.cheeseocean.im.common.api.session.UserSecurityState;
import com.cheeseocean.im.common.core.constants.RedisKeys;
import com.cheeseocean.im.common.core.store.session.UserSecurityStateStore;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.util.Collections;
import java.util.Objects;

/**
 * {@link UserSecurityStateStore} 的 Redis 实现。
 *
 * <p>单 key Lua 以 {@code (tokenVersion, updatedAt)} 原子比较，防止慢回源或乱序写者覆盖较新的安全版本；
 * 持久化 JSON 格式与 {@code LocalAccessTokenVerifier} 直读契约保持一致。</p>
 */
public class RedisUserSecurityStateStore implements UserSecurityStateStore {

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final DefaultRedisScript<String> putIfNewerScript;

    public RedisUserSecurityStateStore(StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
        this.redisTemplate = Objects.requireNonNull(redisTemplate, "redisTemplate");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
        this.putIfNewerScript = new DefaultRedisScript<>(putIfNewerLua(), String.class);
    }

    @Override
    public UserSecurityState findByUserId(String userId) {
        if (userId == null || userId.isBlank()) {
            return null;
        }
        String json = redisTemplate.opsForValue().get(RedisKeys.userSecurity(userId));
        return readJson(json);
    }

    @Override
    public UserSecurityState putIfNewer(UserSecurityState state, long ttlMs) {
        Objects.requireNonNull(state, "state");
        if (state.getUserId() == null || state.getUserId().isBlank()) {
            throw new IllegalArgumentException("userId required");
        }
        String payload = writeJson(state);
        String effectiveJson = redisTemplate.execute(
                putIfNewerScript,
                Collections.singletonList(RedisKeys.userSecurity(state.getUserId())),
                payload,
                String.valueOf(state.getTokenVersion()),
                String.valueOf(state.getUpdatedAt()),
                String.valueOf(Math.max(0L, ttlMs))
        );
        UserSecurityState effective = readJson(effectiveJson);
        return effective == null ? state : effective;
    }

    @Override
    public void evict(String userId) {
        if (userId == null || userId.isBlank()) {
            return;
        }
        redisTemplate.delete(RedisKeys.userSecurity(userId));
    }

    private String putIfNewerLua() {
        return """
                local key = KEYS[1]
                local incomingJson = ARGV[1]
                local incomingVersion = tonumber(ARGV[2]) or 0
                local incomingUpdatedAt = tonumber(ARGV[3]) or 0
                local ttlMs = tonumber(ARGV[4]) or 0
                local existing = redis.call('GET', key)
                if existing then
                    local ok, parsed = pcall(cjson.decode, existing)
                    if ok and type(parsed) == 'table' then
                        local existingVersion = tonumber(parsed['tokenVersion']) or 0
                        local existingUpdatedAt = tonumber(parsed['updatedAt']) or 0
                        if existingVersion > incomingVersion then
                            return existing
                        end
                        if existingVersion == incomingVersion and existingUpdatedAt >= incomingUpdatedAt then
                            return existing
                        end
                    end
                end
                if ttlMs > 0 then
                    redis.call('SET', key, incomingJson, 'PX', ttlMs)
                else
                    redis.call('SET', key, incomingJson)
                end
                return incomingJson
                """;
    }

    private String writeJson(UserSecurityState state) {
        try {
            return objectMapper.writeValueAsString(state);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("用户安全状态序列化失败", exception);
        }
    }

    private UserSecurityState readJson(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(value, UserSecurityState.class);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("用户安全状态反序列化失败", exception);
        }
    }
}
