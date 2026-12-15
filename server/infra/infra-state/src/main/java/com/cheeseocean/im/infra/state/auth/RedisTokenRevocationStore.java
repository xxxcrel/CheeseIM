package com.cheeseocean.im.infra.state.auth;

import com.cheeseocean.im.common.core.constants.RedisKeys;
import com.cheeseocean.im.common.core.store.auth.TokenRevocationStore;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.util.ArrayList;
import java.util.List;

/**
 * 基于 Redis 单 key HASH + Lua 的无状态 IM Token 撤销状态存储。
 *
 * <p>单用户所有撤销维度（封禁、全端时间水位、设备时间水位、单条 jti 黑名单）收拢到
 * {@code cheese_im:auth:rev:{<tag>}} 同一槽内，校验时通过 {@code HMGET} 仅拉取固定 2–4 个字段；
 * 封禁状态使用 {@code PERSIST} 永不过期，普通登出/踢线随最大 Token TTL 自动回收。</p>
 *
 * @author xxxcrel
 */
public class RedisTokenRevocationStore implements TokenRevocationStore {

    private static final String FIELD_BANNED = "banned";
    private static final String FIELD_ALL_BEFORE = "all_before";
    private static final String FIELD_DEV_PREFIX = "dev:";
    private static final String FIELD_JTI_PREFIX = "jti:";

    private static final DefaultRedisScript<Long> SET_BANNED_SCRIPT = new DefaultRedisScript<>(
            "local key = KEYS[1]\n"
                    + "local banned = ARGV[1]\n"
                    + "local effMs = tonumber(ARGV[2])\n"
                    + "local ttlSec = tonumber(ARGV[3])\n"
                    + "redis.call('HSET', key, 'banned', banned)\n"
                    + "if banned == '1' then\n"
                    + "  local cur = tonumber(redis.call('HGET', key, 'all_before') or '0')\n"
                    + "  if effMs > cur then redis.call('HSET', key, 'all_before', tostring(effMs)) end\n"
                    + "  redis.call('PERSIST', key)\n"
                    + "else\n"
                    + "  if ttlSec > 0 then redis.call('EXPIRE', key, ttlSec) end\n"
                    + "end\n"
                    + "return 1\n",
            Long.class);

    private static final DefaultRedisScript<Long> ADVANCE_WATERMARK_SCRIPT = new DefaultRedisScript<>(
            "local key = KEYS[1]\n"
                    + "local field = ARGV[1]\n"
                    + "local beforeMs = tonumber(ARGV[2])\n"
                    + "local ttlSec = tonumber(ARGV[3])\n"
                    + "local cur = tonumber(redis.call('HGET', key, field) or '0')\n"
                    + "if beforeMs > cur then redis.call('HSET', key, field, tostring(beforeMs)) end\n"
                    + "local banned = redis.call('HGET', key, 'banned')\n"
                    + "if banned ~= '1' and ttlSec > 0 then redis.call('EXPIRE', key, ttlSec) end\n"
                    + "return 1\n",
            Long.class);

    private static final DefaultRedisScript<Long> REVOKE_JTI_SCRIPT = new DefaultRedisScript<>(
            "local key = KEYS[1]\n"
                    + "local field = ARGV[1]\n"
                    + "local expireAtMs = ARGV[2]\n"
                    + "local ttlSec = tonumber(ARGV[3])\n"
                    + "local nowMs = tonumber(ARGV[4])\n"
                    + "redis.call('HSET', key, field, expireAtMs)\n"
                    + "if nowMs and redis.call('HLEN', key) > 16 then\n"
                    + "  local entries = redis.call('HGETALL', key)\n"
                    + "  for i = 1, #entries, 2 do\n"
                    + "    local k = entries[i]\n"
                    + "    if string.sub(k, 1, 4) == 'jti:' then\n"
                    + "      local exp = tonumber(entries[i + 1] or '0')\n"
                    + "      if not exp or exp <= nowMs then\n"
                    + "        redis.call('HDEL', key, k)\n"
                    + "      end\n"
                    + "    end\n"
                    + "  end\n"
                    + "end\n"
                    + "local banned = redis.call('HGET', key, 'banned')\n"
                    + "if banned ~= '1' and ttlSec > 0 then\n"
                    + "  local curTtl = redis.call('TTL', key)\n"
                    + "  if curTtl < ttlSec then redis.call('EXPIRE', key, ttlSec) end\n"
                    + "end\n"
                    + "return 1\n",
            Long.class);

    private final StringRedisTemplate redisTemplate;
    private final long defaultTtlSeconds;

    public RedisTokenRevocationStore(StringRedisTemplate redisTemplate, long defaultTtlSeconds) {
        this.redisTemplate = redisTemplate;
        this.defaultTtlSeconds = Math.max(60L, defaultTtlSeconds);
    }

    @Override
    public RevocationStatus check(String userId, String deviceId, String jti) {
        if (userId == null || userId.isBlank()) {
            return RevocationStatus.NONE;
        }
        boolean hasDevice = deviceId != null && !deviceId.isBlank();
        boolean hasJti = jti != null && !jti.isBlank();
        List<Object> fields = new ArrayList<>(4);
        fields.add(FIELD_BANNED);
        fields.add(FIELD_ALL_BEFORE);
        int deviceIdx = -1;
        if (hasDevice) {
            deviceIdx = fields.size();
            fields.add(FIELD_DEV_PREFIX + deviceId);
        }
        int jtiIdx = -1;
        if (hasJti) {
            jtiIdx = fields.size();
            fields.add(FIELD_JTI_PREFIX + jti);
        }

        List<Object> values = redisTemplate.opsForHash().multiGet(RedisKeys.tokenRevocation(userId), fields);
        if (values == null || values.isEmpty()) {
            return RevocationStatus.NONE;
        }
        boolean banned = "1".equals(stringValue(valueAt(values, 0)));
        long allBefore = longValue(valueAt(values, 1));
        long devBefore = deviceIdx >= 0 ? longValue(valueAt(values, deviceIdx)) : 0L;
        boolean jtiRevoked = false;
        if (jtiIdx >= 0) {
            long jtiExpireAtMs = longValue(valueAt(values, jtiIdx));
            jtiRevoked = jtiExpireAtMs > System.currentTimeMillis();
        }
        if (!banned && allBefore == 0L && devBefore == 0L && !jtiRevoked) {
            return RevocationStatus.NONE;
        }
        return new RevocationStatus(banned, allBefore, devBefore, jtiRevoked);
    }

    private static Object valueAt(List<Object> values, int index) {
        return index >= 0 && index < values.size() ? values.get(index) : null;
    }

    @Override
    public void setBanned(String userId, boolean banned, long effectiveAtMs) {
        if (userId == null || userId.isBlank()) {
            return;
        }
        long eff = effectiveAtMs > 0L ? effectiveAtMs : System.currentTimeMillis();
        redisTemplate.execute(
                SET_BANNED_SCRIPT,
                List.of(RedisKeys.tokenRevocation(userId)),
                banned ? "1" : "0",
                String.valueOf(eff),
                String.valueOf(defaultTtlSeconds));
    }

    @Override
    public void revokeAllBefore(String userId, long beforeMs) {
        if (userId == null || userId.isBlank()) {
            return;
        }
        long eff = beforeMs > 0L ? beforeMs : System.currentTimeMillis();
        redisTemplate.execute(
                ADVANCE_WATERMARK_SCRIPT,
                List.of(RedisKeys.tokenRevocation(userId)),
                FIELD_ALL_BEFORE,
                String.valueOf(eff),
                String.valueOf(defaultTtlSeconds));
    }

    @Override
    public void revokeDeviceBefore(String userId, String deviceId, long beforeMs) {
        if (userId == null || userId.isBlank() || deviceId == null || deviceId.isBlank()) {
            return;
        }
        long eff = beforeMs > 0L ? beforeMs : System.currentTimeMillis();
        redisTemplate.execute(
                ADVANCE_WATERMARK_SCRIPT,
                List.of(RedisKeys.tokenRevocation(userId)),
                FIELD_DEV_PREFIX + deviceId,
                String.valueOf(eff),
                String.valueOf(defaultTtlSeconds));
    }

    @Override
    public void revokeJti(String userId, String jti, long ttlSeconds) {
        if (userId == null || userId.isBlank() || jti == null || jti.isBlank()) {
            return;
        }
        long nowMs = System.currentTimeMillis();
        long effectiveTtl = ttlSeconds > 0L ? ttlSeconds : defaultTtlSeconds;
        long expireAtMs = nowMs + effectiveTtl * 1000L;
        redisTemplate.execute(
                REVOKE_JTI_SCRIPT,
                List.of(RedisKeys.tokenRevocation(userId)),
                FIELD_JTI_PREFIX + jti,
                String.valueOf(expireAtMs),
                String.valueOf(Math.max(effectiveTtl, defaultTtlSeconds)),
                String.valueOf(nowMs));
    }

    private static String stringValue(Object raw) {
        return raw == null ? null : String.valueOf(raw);
    }

    private static long longValue(Object raw) {
        if (raw == null) {
            return 0L;
        }
        try {
            return Long.parseLong(String.valueOf(raw));
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }
}
