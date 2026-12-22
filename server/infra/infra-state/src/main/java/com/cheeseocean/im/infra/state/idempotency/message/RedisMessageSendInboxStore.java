package com.cheeseocean.im.infra.state.idempotency.message;

import com.cheeseocean.im.common.core.store.idempotency.message.MessageSendInboxStore;
import com.cheeseocean.im.infra.state.redis.RedisClusterSafeBatchExecutor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * 基于单 Redis HASH 的消息发送 inbox，所有状态迁移均由 Lua 原子完成。
 *
 * @author xxxcrel
 */
public class RedisMessageSendInboxStore implements MessageSendInboxStore {

    private static final DefaultRedisScript<List<?>> CLAIM_SCRIPT =
            RedisClusterSafeBatchExecutor.listScript(claimLua());
    private static final DefaultRedisScript<List<?>> ACCEPT_SCRIPT =
            RedisClusterSafeBatchExecutor.listScript(acceptLua());
    private static final DefaultRedisScript<Long> BIND_OFFLINE_PUSH_SCRIPT =
            new DefaultRedisScript<>(bindOfflinePushLua(), Long.class);
    private static final DefaultRedisScript<Long> RELEASE_SCRIPT =
            new DefaultRedisScript<>(releaseLua(), Long.class);

    private final StringRedisTemplate redisTemplate;
    private final MessageSendInboxProperties properties;

    public RedisMessageSendInboxStore(
            StringRedisTemplate redisTemplate,
            MessageSendInboxProperties properties) {
        this.redisTemplate = Objects.requireNonNull(redisTemplate, "redisTemplate");
        this.properties = Objects.requireNonNull(properties, "properties");
    }

    @Override
    public boolean supportsInlineOfflinePushClaim() {
        return true;
    }

    @Override
    public Claim claim(
            String key,
            String payloadFingerprint,
            String proposedServerMsgId,
            String ownerToken,
            long nowMillis) {
        return claim(key, payloadFingerprint, proposedServerMsgId, ownerToken, nowMillis, null);
    }

    @Override
    public Claim claim(
            String key,
            String payloadFingerprint,
            String proposedServerMsgId,
            String ownerToken,
            long nowMillis,
            Boolean defaultOfflinePush) {
        String defaultPushArg = defaultOfflinePush == null ? "-1" : (defaultOfflinePush ? "1" : "0");
        long leaseMillis = properties.normalizedLeaseMillis();
        long ttlSeconds = properties.normalizedTtlSeconds();
        List<?> result = redisTemplate.execute(
                CLAIM_SCRIPT,
                Collections.singletonList(key),
                payloadFingerprint,
                proposedServerMsgId,
                ownerToken,
                Long.toString(nowMillis),
                Long.toString(nowMillis + leaseMillis),
                Long.toString(ttlSeconds),
                defaultPushArg);
        if (result == null || result.size() < 5) {
            throw new IllegalStateException("Message send inbox claim returned invalid result");
        }
        return new Claim(
                ClaimStatus.valueOf(String.valueOf(result.get(0))),
                emptyToNull(result.get(1)),
                parseLong(result.get(2)),
                parseLong(result.get(3)),
                parseNullableBoolean(result.get(4)));
    }

    @Override
    public boolean bindEffectiveOfflinePush(
            String key,
            String ownerToken,
            boolean needOfflinePush) {
        Long result = redisTemplate.execute(
                BIND_OFFLINE_PUSH_SCRIPT,
                Collections.singletonList(key),
                ownerToken,
                needOfflinePush ? "1" : "0",
                Long.toString(properties.normalizedTtlSeconds()));
        if (result == null || result < 0L) {
            throw new IllegalStateException("Message send inbox policy binding lost its active lease");
        }
        return result == 1L;
    }

    @Override
    public Acceptance markAccepted(
            String key,
            String payloadFingerprint,
            String serverMsgId,
            long acceptedAt) {
        List<?> result = redisTemplate.execute(
                ACCEPT_SCRIPT,
                Collections.singletonList(key),
                payloadFingerprint,
                serverMsgId,
                Long.toString(acceptedAt),
                Long.toString(properties.normalizedTtlSeconds()));
        if (result == null || result.size() < 3 || parseLong(result.get(0)) != 1L) {
            throw new IllegalStateException("Message send inbox disappeared or changed before broker ACK");
        }
        return new Acceptance(parseLong(result.get(1)), parseLong(result.get(2)) == 1L);
    }

    @Override
    public void release(String key, String ownerToken) {
        redisTemplate.execute(
                RELEASE_SCRIPT,
                Collections.singletonList(key),
                ownerToken,
                Long.toString(properties.normalizedTtlSeconds()));
    }

    private static long parseLong(Object value) {
        if (value == null) {
            return 0L;
        }
        return Long.parseLong(String.valueOf(value));
    }

    private static String emptyToNull(Object value) {
        String text = value == null ? null : String.valueOf(value);
        return text == null || text.isBlank() ? null : text;
    }

    private static Boolean parseNullableBoolean(Object value) {
        long number = parseLong(value);
        return number < 0L ? null : number == 1L;
    }

    private static String claimLua() {
        return """
                local key = KEYS[1]
                local fingerprint = ARGV[1]
                local proposedServerMsgId = ARGV[2]
                local owner = ARGV[3]
                local now = tonumber(ARGV[4])
                local leaseUntil = tonumber(ARGV[5])
                local ttlSeconds = tonumber(ARGV[6])
                local defaultOfflinePush = tonumber(ARGV[7] or '-1')

                if redis.call('EXISTS', key) == 0 then
                    redis.call('HSET', key,
                        'fingerprint', fingerprint,
                        'serverMsgId', proposedServerMsgId,
                        'status', 'PENDING',
                        'owner', owner,
                        'leaseUntil', leaseUntil,
                        'createdAt', now,
                        'acceptedAt', 0,
                        'offlinePush', defaultOfflinePush,
                        'offlinePushBound', 0)
                    redis.call('EXPIRE', key, ttlSeconds)
                    return {'ACQUIRED', proposedServerMsgId, tostring(now), '0', '-1'}
                end

                local storedFingerprint = redis.call('HGET', key, 'fingerprint')
                local storedServerMsgId = redis.call('HGET', key, 'serverMsgId') or ''
                local createdAt = redis.call('HGET', key, 'createdAt') or '0'
                local acceptedAt = redis.call('HGET', key, 'acceptedAt') or '0'
                local offlinePush = redis.call('HGET', key, 'offlinePush') or '-1'
                local offlinePushBound = tonumber(redis.call('HGET', key, 'offlinePushBound') or '1')
                local exposedOfflinePush = offlinePushBound == 1 and offlinePush or '-1'
                if storedFingerprint ~= fingerprint then
                    return {'CONFLICT', storedServerMsgId, createdAt, acceptedAt, exposedOfflinePush}
                end
                if redis.call('HGET', key, 'status') == 'ACCEPTED' then
                    redis.call('EXPIRE', key, ttlSeconds)
                    return {'ACCEPTED', storedServerMsgId, createdAt, acceptedAt, offlinePush}
                end

                local storedLeaseUntil = tonumber(redis.call('HGET', key, 'leaseUntil') or '0')
                if storedLeaseUntil <= now then
                    redis.call('HSET', key, 'owner', owner, 'leaseUntil', leaseUntil)
                    redis.call('EXPIRE', key, ttlSeconds)
                    return {'ACQUIRED', storedServerMsgId, createdAt, '0', exposedOfflinePush}
                end
                return {'IN_PROGRESS', storedServerMsgId, createdAt, '0', exposedOfflinePush}
                """;
    }

    private static String bindOfflinePushLua() {
        return """
                local key = KEYS[1]
                if redis.call('EXISTS', key) == 0 then return -1 end
                if redis.call('HGET', key, 'status') ~= 'PENDING' then return -1 end
                if redis.call('HGET', key, 'owner') ~= ARGV[1] then return -1 end
                local stored = tonumber(redis.call('HGET', key, 'offlinePush') or '-1')
                local bound = tonumber(redis.call('HGET', key, 'offlinePushBound') or '0')
                if bound == 0 or stored < 0 then
                    stored = tonumber(ARGV[2])
                    redis.call('HSET', key, 'offlinePush', stored, 'offlinePushBound', 1)
                end
                redis.call('EXPIRE', key, tonumber(ARGV[3]))
                return stored
                """;
    }

    private static String acceptLua() {
        return """
                local key = KEYS[1]
                if redis.call('EXISTS', key) == 0 then return {0, 0} end
                if redis.call('HGET', key, 'fingerprint') ~= ARGV[1] then return {-1, 0} end
                if redis.call('HGET', key, 'serverMsgId') ~= ARGV[2] then return {-1, 0} end

                local acceptedAt = tonumber(redis.call('HGET', key, 'acceptedAt') or '0')
                local firstAccepted = 0
                if acceptedAt == 0 then
                    acceptedAt = tonumber(ARGV[3])
                    firstAccepted = 1
                end
                redis.call('HSET', key,
                    'status', 'ACCEPTED',
                    'acceptedAt', acceptedAt,
                    'offlinePushBound', 1,
                    'owner', '',
                    'leaseUntil', 0)
                redis.call('EXPIRE', key, tonumber(ARGV[4]))
                return {1, acceptedAt, firstAccepted}
                """;
    }

    private static String releaseLua() {
        return """
                local key = KEYS[1]
                if redis.call('EXISTS', key) == 0 then return 0 end
                if redis.call('HGET', key, 'status') ~= 'PENDING' then return 0 end
                if redis.call('HGET', key, 'owner') ~= ARGV[1] then return 0 end
                redis.call('HSET', key, 'owner', '', 'leaseUntil', 0)
                redis.call('EXPIRE', key, tonumber(ARGV[2]))
                return 1
                """;
    }
}
