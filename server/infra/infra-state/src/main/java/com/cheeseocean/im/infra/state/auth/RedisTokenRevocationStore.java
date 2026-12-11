package com.cheeseocean.im.infra.state.auth;

import com.cheeseocean.im.common.core.constants.RedisKeys;
import com.cheeseocean.im.common.core.store.auth.TokenRevocationStore;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.util.List;
import java.util.Map;

/**
 * 基于 Redis 单 key HASH + Lua 的无状态 IM Token 撤销状态存储。
 *
 * <p>单用户所有撤销维度（封禁、全端时间水位、设备时间水位、单条 jti 黑名单）收拢到
 * {@code cheese_im:auth:rev:{<tag>}} 同一槽内，单次 {@code HGETALL} 完成全量校验；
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
                    + "redis.call('HSET', key, field, expireAtMs)\n"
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
        Map<Object, Object> entries = redisTemplate.opsForHash().entries(RedisKeys.tokenRevocation(userId));
        if (entries == null || entries.isEmpty()) {
            return RevocationStatus.NONE;
        }
        boolean banned = "1".equals(stringValue(entries.get(FIELD_BANNED)));
        long allBefore = longValue(entries.get(FIELD_ALL_BEFORE));
        long devBefore = (deviceId == null || deviceId.isBlank())
                ? 0L
                : longValue(entries.get(FIELD_DEV_PREFIX + deviceId));
        boolean jtiRevoked = false;
        if (jti != null && !jti.isBlank()) {
            long jtiExpireAtMs = longValue(entries.get(FIELD_JTI_PREFIX + jti));
            jtiRevoked = jtiExpireAtMs > System.currentTimeMillis();
        }
        return new RevocationStatus(banned, allBefore, devBefore, jtiRevoked);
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
        long effectiveTtl = ttlSeconds > 0L ? ttlSeconds : defaultTtlSeconds;
        long expireAtMs = System.currentTimeMillis() + effectiveTtl * 1000L;
        redisTemplate.execute(
                REVOKE_JTI_SCRIPT,
                List.of(RedisKeys.tokenRevocation(userId)),
                FIELD_JTI_PREFIX + jti,
                String.valueOf(expireAtMs),
                String.valueOf(Math.max(effectiveTtl, defaultTtlSeconds)));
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
