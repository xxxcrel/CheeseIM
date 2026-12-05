package com.cheeseocean.im.postman.state;

import com.cheeseocean.im.common.api.enums.DeliveryState;
import com.cheeseocean.im.common.api.enums.PushAttemptState;
import com.cheeseocean.im.postman.entity.PushAttempt;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * 基于 Redis 单 key Lua 的离线推送租约状态存储。
 *
 * <p>每个 {@code serverMsgId} 使用一个 HASH 维护 {@code state:{userId}} 与 {@code attempt:{userId}}，
 * 保证 claim、租约过期恢复、ownerToken 围栏提交、上限收敛与已确认/已读抑制均在同一 Redis key 内原子完成，
 * 并兼容升级前遗留的 {@code createdAt|0} / {@code createdAt|1} 字段格式。</p>
 */
@Service
public class RedisPushStateStore implements PushStateStore {

    private static final String PUSH_STATE_KEY_PREFIX = "cheese_im:push_state:";
    private static final String DAILY_QUOTA_KEY_PREFIX = "cheese_im:push_daily_quota:";
    private static final String ATTEMPT_FIELD_PREFIX = "attempt:";
    private static final String STATE_FIELD_PREFIX = "state:";
    private static final String FORMAT_VERSION = "v2";
    private static final int    MAX_ERROR_LENGTH = 200;

    private final StringRedisTemplate      redisTemplate;
    private final long                     stateTtlSeconds;
    private final long                     leaseMillis;
    private final int                      maxAttempts;
    private final Clock                    clock;
    private final Supplier<String>         ownerTokenGenerator;
    private final DefaultRedisScript<List> claimPushScript;
    private final DefaultRedisScript<List> completeAttemptScript;
    private final DefaultRedisScript<Long> cancelAttemptScript;
    private final DefaultRedisScript<Long> recordStateScript;
    private final DefaultRedisScript<Long> claimDailyQuotaScript;
    private final DefaultRedisScript<Long> releaseDailyQuotaScript;

    @Autowired
    public RedisPushStateStore(StringRedisTemplate redisTemplate,
                               @Value("${cheeseim.push-state.ttl-seconds:86400}") long stateTtlSeconds,
                               @Value("${cheeseim.push-state.lease-ms:30000}") long leaseMillis,
                               @Value("${cheeseim.push-state.max-attempts:3}") int maxAttempts) {
        this(redisTemplate, stateTtlSeconds, leaseMillis, maxAttempts,
                Clock.systemUTC(), () -> UUID.randomUUID().toString());
    }

    RedisPushStateStore(StringRedisTemplate redisTemplate,
                        long stateTtlSeconds,
                        long leaseMillis,
                        int maxAttempts,
                        Clock clock,
                        Supplier<String> ownerTokenGenerator) {
        this.redisTemplate = redisTemplate;
        this.stateTtlSeconds = Math.max(1L, stateTtlSeconds);
        this.leaseMillis = Math.max(100L, leaseMillis);
        this.maxAttempts = Math.max(1, maxAttempts);
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.ownerTokenGenerator = ownerTokenGenerator == null
                ? () -> UUID.randomUUID().toString() : ownerTokenGenerator;
        this.claimPushScript = new DefaultRedisScript<>(claimPushLua(), List.class);
        this.completeAttemptScript = new DefaultRedisScript<>(completeAttemptLua(), List.class);
        this.cancelAttemptScript = new DefaultRedisScript<>(cancelAttemptLua(), Long.class);
        this.recordStateScript = new DefaultRedisScript<>(recordStateLua(), Long.class);
        this.claimDailyQuotaScript = new DefaultRedisScript<>(claimDailyQuotaLua(), Long.class);
        this.releaseDailyQuotaScript = new DefaultRedisScript<>(releaseDailyQuotaLua(), Long.class);
    }

    @Override
    public PushClaim claimPush(String serverMsgId, String userId) {
        if (isBlank(serverMsgId) || isBlank(userId)) {
            return new PushClaim(null, DeliveryState.INBOXED, true, ClaimStatus.TERMINAL_FAILED);
        }
        long now = clock.millis();
        long leaseUntil = now + leaseMillis;
        String ownerToken = sanitizeField(ownerTokenGenerator.get());
        List<?> result = redisTemplate.execute(claimPushScript, Collections.singletonList(stateKey(serverMsgId)),
                ATTEMPT_FIELD_PREFIX + userId,
                STATE_FIELD_PREFIX + userId,
                Long.toString(now),
                Long.toString(stateTtlSeconds),
                DeliveryState.INBOXED.name(),
                DeliveryState.ONLINE_CONFIRMED.name(),
                DeliveryState.READ.name(),
                Long.toString(leaseUntil),
                ownerToken,
                Integer.toString(maxAttempts),
                DeliveryState.FAILED_FINAL.name());
        if (result == null || result.size() < 3) {
            return new PushClaim(null, DeliveryState.INBOXED, true, ClaimStatus.IN_FLIGHT);
        }
        boolean claimed = asLong(result.get(0)) == 1L;
        DeliveryState state = deliveryState(String.valueOf(result.get(1)));
        ClaimStatus status = parseClaimStatus(String.valueOf(result.get(2)));
        if (!claimed) {
            boolean duplicate = status != ClaimStatus.ALREADY_CONFIRMED;
            return new PushClaim(null, state, duplicate, status);
        }
        int attemptCount = result.size() > 3 ? (int) asLong(result.get(3)) : 1;
        String grantedOwner = result.size() > 4 ? String.valueOf(result.get(4)) : ownerToken;
        long grantedLeaseUntil = result.size() > 5 ? asLong(result.get(5)) : leaseUntil;
        long createdAtMillis = result.size() > 6 && !isBlank(String.valueOf(result.get(6)))
                ? asLong(result.get(6)) : now;
        PushAttempt attempt = new PushAttempt(
                serverMsgId,
                userId,
                Instant.ofEpochMilli(createdAtMillis),
                PushAttemptState.CLAIMED,
                attemptCount,
                grantedLeaseUntil,
                grantedOwner,
                null);
        return new PushClaim(attempt, state, false, ClaimStatus.CLAIMED);
    }

    @Override
    public boolean completeSuccess(String serverMsgId, String userId, String ownerToken) {
        return completeAttempt(serverMsgId, userId, ownerToken,
                PushAttemptState.SUCCEEDED, DeliveryState.PUSH_TRIGGERED, "")
                .updated();
    }

    @Override
    public PushAttemptState completeRetryableFailure(String serverMsgId,
                                                     String userId,
                                                     String ownerToken,
                                                     String errorMessage) {
        CompletionResult result = completeAttempt(serverMsgId, userId, ownerToken,
                PushAttemptState.RETRYABLE_FAILED, DeliveryState.FAILED_RECOVERABLE, errorMessage);
        if (result.resultingState() != null) {
            return result.resultingState();
        }
        return PushAttemptState.RETRYABLE_FAILED;
    }

    @Override
    public boolean completeAmbiguous(String serverMsgId,
                                     String userId,
                                     String ownerToken,
                                     String errorMessage) {
        return completeAttempt(serverMsgId, userId, ownerToken,
                PushAttemptState.AMBIGUOUS, DeliveryState.FAILED_RECOVERABLE, errorMessage)
                .updated();
    }

    @Override
    public boolean completeTerminalFailure(String serverMsgId,
                                           String userId,
                                           String ownerToken,
                                           String errorMessage) {
        return completeAttempt(serverMsgId, userId, ownerToken,
                PushAttemptState.TERMINAL_FAILED, DeliveryState.FAILED_FINAL, errorMessage)
                .updated();
    }

    @Override
    public boolean completeSkipped(String serverMsgId,
                                   String userId,
                                   String ownerToken,
                                   String reason) {
        return completeAttempt(serverMsgId, userId, ownerToken,
                PushAttemptState.SKIPPED, null, reason)
                .updated();
    }

    @Override
    public void cancelAttempt(String serverMsgId, String userId) {
        if (isBlank(serverMsgId) || isBlank(userId)) {
            return;
        }
        redisTemplate.execute(cancelAttemptScript, Collections.singletonList(stateKey(serverMsgId)),
                ATTEMPT_FIELD_PREFIX + userId, Long.toString(clock.millis()), Long.toString(stateTtlSeconds));
    }

    @Override
    public void recordDeliveryState(String serverMsgId, String userId, DeliveryState state) {
        if (isBlank(serverMsgId) || isBlank(userId) || state == null) {
            return;
        }
        redisTemplate.execute(recordStateScript, Collections.singletonList(stateKey(serverMsgId)),
                STATE_FIELD_PREFIX + userId, state.name(), Long.toString(stateTtlSeconds));
    }

    @Override
    public Optional<PushAttempt> findAttempt(String serverMsgId, String userId) {
        if (isBlank(serverMsgId) || isBlank(userId)) {
            return Optional.empty();
        }
        String value = (String) redisTemplate.opsForHash().get(stateKey(serverMsgId), ATTEMPT_FIELD_PREFIX + userId);
        return parseAttempt(serverMsgId, userId, value);
    }

    @Override
    public Optional<PushAttempt> findAnyAttempt(String serverMsgId) {
        if (isBlank(serverMsgId)) {
            return Optional.empty();
        }
        Map<Object, Object> fields = redisTemplate.opsForHash().entries(stateKey(serverMsgId));
        for (Map.Entry<Object, Object> entry : fields.entrySet()) {
            String field = String.valueOf(entry.getKey());
            if (field.startsWith(ATTEMPT_FIELD_PREFIX)) {
                Optional<PushAttempt> attempt = parseAttempt(serverMsgId,
                        field.substring(ATTEMPT_FIELD_PREFIX.length()), String.valueOf(entry.getValue()));
                if (attempt.isPresent()) {
                    return attempt;
                }
            }
        }
        return Optional.empty();
    }

    @Override
    public boolean claimDailyQuota(String userId, int maxDailyCount) {
        if (isBlank(userId) || maxDailyCount <= 0) {
            return false;
        }
        Long result = redisTemplate.execute(claimDailyQuotaScript, Collections.singletonList(dailyQuotaKey(userId)),
                Integer.toString(maxDailyCount), Long.toString(secondsUntilNextUtcDay()));
        return result != null && result == 1L;
    }

    @Override
    public void releaseDailyQuota(String userId) {
        if (isBlank(userId)) {
            return;
        }
        redisTemplate.execute(releaseDailyQuotaScript, Collections.singletonList(dailyQuotaKey(userId)));
    }

    @Override
    public int getDailyPushCount(String userId) {
        if (isBlank(userId)) {
            return 0;
        }
        String value = redisTemplate.opsForValue().get(dailyQuotaKey(userId));
        try {
            return value == null ? 0 : Math.max(0, Integer.parseInt(value));
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private CompletionResult completeAttempt(String serverMsgId,
                                             String userId,
                                             String ownerToken,
                                             PushAttemptState targetState,
                                             DeliveryState deliveryState,
                                             String errorMessage) {
        if (isBlank(serverMsgId) || isBlank(userId) || isBlank(ownerToken) || targetState == null) {
            return new CompletionResult(false, null);
        }
        List<?> result = redisTemplate.execute(completeAttemptScript, Collections.singletonList(stateKey(serverMsgId)),
                ATTEMPT_FIELD_PREFIX + userId,
                STATE_FIELD_PREFIX + userId,
                sanitizeField(ownerToken),
                targetState.getCode(),
                deliveryState == null ? "" : deliveryState.name(),
                sanitizeError(errorMessage),
                Long.toString(stateTtlSeconds),
                Integer.toString(maxAttempts),
                DeliveryState.ONLINE_CONFIRMED.name(),
                DeliveryState.READ.name(),
                DeliveryState.FAILED_FINAL.name());
        if (result == null || result.size() < 2) {
            return new CompletionResult(false, null);
        }
        boolean updated = asLong(result.get(0)) == 1L;
        PushAttemptState settled = PushAttemptState.fromCode(String.valueOf(result.get(1)));
        return new CompletionResult(updated, settled);
    }

    Optional<PushAttempt> parseAttempt(String serverMsgId, String userId, String value) {
        if (value == null || value.isBlank()) {
            return Optional.empty();
        }
        if (value.startsWith(FORMAT_VERSION + "|")) {
            String[] parts = value.split("\\|", 7);
            if (parts.length < 7) {
                return Optional.empty();
            }
            try {
                Instant createdAt = Instant.ofEpochMilli(Long.parseLong(parts[1]));
                PushAttemptState state = PushAttemptState.fromCode(parts[2]);
                int count = Integer.parseInt(parts[3]);
                long leaseUntil = Long.parseLong(parts[4]);
                String owner = parts[5];
                String lastError = parts[6].isEmpty() ? null : parts[6];
                return Optional.of(new PushAttempt(
                        serverMsgId,
                        userId,
                        createdAt,
                        state == null ? PushAttemptState.CLAIMED : state,
                        count,
                        leaseUntil,
                        owner,
                        lastError));
            } catch (NumberFormatException ignored) {
                return Optional.empty();
            }
        }
        String[] parts = value.split("\\|", -1);
        try {
            boolean cancelled = parts.length > 1 && "1".equals(parts[1]);
            return Optional.of(new PushAttempt(
                    serverMsgId,
                    userId,
                    Instant.ofEpochMilli(Long.parseLong(parts[0])),
                    cancelled));
        } catch (NumberFormatException ignored) {
            return Optional.empty();
        }
    }

    private ClaimStatus parseClaimStatus(String raw) {
        try {
            return ClaimStatus.valueOf(raw);
        } catch (IllegalArgumentException ignored) {
            return ClaimStatus.IN_FLIGHT;
        }
    }

    private DeliveryState deliveryState(String value) {
        try {
            return DeliveryState.valueOf(value);
        } catch (IllegalArgumentException ignored) {
            return DeliveryState.INBOXED;
        }
    }

    private long secondsUntilNextUtcDay() {
        long now = clock.millis();
        long nextDay = LocalDate.ofInstant(Instant.ofEpochMilli(now), ZoneOffset.UTC)
                .plusDays(1)
                .atStartOfDay(ZoneOffset.UTC)
                .toInstant()
                .toEpochMilli();
        return Math.max(1L, (nextDay - now + 999L) / 1_000L);
    }

    private String stateKey(String serverMsgId) {
        return PUSH_STATE_KEY_PREFIX + serverMsgId;
    }

    private String dailyQuotaKey(String userId) {
        return DAILY_QUOTA_KEY_PREFIX + LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC) + ":" + userId;
    }

    private String sanitizeField(String value) {
        if (value == null) {
            return "";
        }
        return value.replace('|', '_').replace('\r', ' ').replace('\n', ' ');
    }

    private String sanitizeError(String errorMessage) {
        if (errorMessage == null || errorMessage.isBlank()) {
            return "";
        }
        String sanitized = sanitizeField(errorMessage).trim();
        return sanitized.length() <= MAX_ERROR_LENGTH ? sanitized : sanitized.substring(0, MAX_ERROR_LENGTH);
    }

    private boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private long asLong(Object value) {
        return value instanceof Number number ? number.longValue() : Long.parseLong(String.valueOf(value));
    }

    private record CompletionResult(boolean updated, PushAttemptState resultingState) {
    }

    private String claimPushLua() {
        return """
                local state = redis.call('HGET', KEYS[1], ARGV[2])
                if state == ARGV[6] or state == ARGV[7] then
                    return {0, state, 'ALREADY_CONFIRMED', 0, '', 0, ''}
                end
                local deliveryState = state or ARGV[5]
                local nowMs = tonumber(ARGV[3])
                local maxAttempts = tonumber(ARGV[10])
                local raw = redis.call('HGET', KEYS[1], ARGV[1])
                if not raw then
                    redis.call('HSET', KEYS[1], ARGV[1], 'v2|' .. ARGV[3] .. '|CLAIMED|1|' .. ARGV[8] .. '|' .. ARGV[9] .. '|')
                    redis.call('EXPIRE', KEYS[1], ARGV[4])
                    return {1, deliveryState, 'CLAIMED', 1, ARGV[9], tonumber(ARGV[8]), ARGV[3]}
                end
                local v, createdAt, attemptState, countStr, leaseUntilStr, owner, lastErr =
                    string.match(raw, '^(v2)|([^|]*)|([^|]*)|([^|]*)|([^|]*)|([^|]*)|(.*)$')
                if not v then
                    local sep = string.find(raw, '|')
                    local cancelled = sep and string.sub(raw, sep + 1) == '1'
                    if cancelled then
                        return {0, deliveryState, 'CANCELLED', 1, '', 0, ''}
                    end
                    return {0, deliveryState, 'LEGACY_CLAIMED', 1, '', 0, ''}
                end
                local count = tonumber(countStr) or 0
                local leaseUntil = tonumber(leaseUntilStr) or 0
                if attemptState == 'SUCCEEDED' then
                    return {0, deliveryState, 'ALREADY_SUCCEEDED', count, owner, leaseUntil, createdAt}
                end
                if attemptState == 'CANCELLED' then
                    return {0, deliveryState, 'CANCELLED', count, owner, leaseUntil, createdAt}
                end
                if attemptState == 'SKIPPED' then
                    return {0, deliveryState, 'SKIPPED', count, owner, leaseUntil, createdAt}
                end
                if attemptState == 'TERMINAL_FAILED' then
                    return {0, deliveryState, 'TERMINAL_FAILED', count, owner, leaseUntil, createdAt}
                end
                if attemptState == 'CLAIMED' and nowMs < leaseUntil then
                    return {0, deliveryState, 'IN_FLIGHT', count, owner, leaseUntil, createdAt}
                end
                if attemptState == 'AMBIGUOUS' and nowMs < leaseUntil then
                    return {0, deliveryState, 'AMBIGUOUS_ACTIVE', count, owner, leaseUntil, createdAt}
                end
                if count >= maxAttempts then
                    local reason = (lastErr and lastErr ~= '') and lastErr or 'max-attempts-exhausted'
                    redis.call('HSET', KEYS[1], ARGV[1], 'v2|' .. createdAt .. '|TERMINAL_FAILED|' .. tostring(count) .. '|0|' .. owner .. '|' .. reason)
                    redis.call('HSET', KEYS[1], ARGV[2], ARGV[11])
                    redis.call('EXPIRE', KEYS[1], ARGV[4])
                    return {0, ARGV[11], 'EXHAUSTED', count, owner, 0, createdAt}
                end
                local nextCount = count + 1
                redis.call('HSET', KEYS[1], ARGV[1], 'v2|' .. createdAt .. '|CLAIMED|' .. tostring(nextCount) .. '|' .. ARGV[8] .. '|' .. ARGV[9] .. '|')
                redis.call('EXPIRE', KEYS[1], ARGV[4])
                return {1, deliveryState, 'CLAIMED', nextCount, ARGV[9], tonumber(ARGV[8]), createdAt}
                """;
    }

    private String completeAttemptLua() {
        return """
                local raw = redis.call('HGET', KEYS[1], ARGV[1])
                if not raw then
                    return {0, 'MISSING'}
                end
                local v, createdAt, attemptState, countStr, leaseUntilStr, owner, lastErr =
                    string.match(raw, '^(v2)|([^|]*)|([^|]*)|([^|]*)|([^|]*)|([^|]*)|(.*)$')
                if not v then
                    return {0, 'LEGACY'}
                end
                if owner ~= ARGV[3] then
                    return {0, 'OWNER_MISMATCH'}
                end
                if attemptState ~= 'CLAIMED' and attemptState ~= 'AMBIGUOUS' then
                    return {0, attemptState}
                end
                local count = tonumber(countStr) or 1
                local maxAttempts = tonumber(ARGV[8])
                local finalState = ARGV[4]
                local finalDeliveryState = ARGV[5]
                if finalState == 'RETRYABLE_FAILED' and count >= maxAttempts then
                    finalState = 'TERMINAL_FAILED'
                    finalDeliveryState = ARGV[11]
                end
                local nextLeaseUntil = (finalState == 'AMBIGUOUS') and leaseUntilStr or '0'
                redis.call('HSET', KEYS[1], ARGV[1], 'v2|' .. createdAt .. '|' .. finalState .. '|' .. tostring(count) .. '|' .. nextLeaseUntil .. '|' .. owner .. '|' .. ARGV[6])
                if finalDeliveryState ~= '' then
                    local currentDeliveryState = redis.call('HGET', KEYS[1], ARGV[2])
                    if currentDeliveryState ~= ARGV[9] and currentDeliveryState ~= ARGV[10] then
                        redis.call('HSET', KEYS[1], ARGV[2], finalDeliveryState)
                    end
                end
                redis.call('EXPIRE', KEYS[1], ARGV[7])
                return {1, finalState}
                """;
    }

    private String cancelAttemptLua() {
        return """
                local current = redis.call('HGET', KEYS[1], ARGV[1])
                if current then
                    local v, createdAt, attemptState, countStr, leaseUntilStr, owner =
                        string.match(current, '^(v2)|([^|]*)|([^|]*)|([^|]*)|([^|]*)|([^|]*)|')
                    if v then
                        redis.call('HSET', KEYS[1], ARGV[1], 'v2|' .. createdAt .. '|CANCELLED|' .. countStr .. '|0|' .. owner .. '|cancelled')
                    else
                        local separator = string.find(current, '|')
                        local legacyCreatedAt = separator and string.sub(current, 1, separator - 1) or ARGV[2]
                        redis.call('HSET', KEYS[1], ARGV[1], 'v2|' .. legacyCreatedAt .. '|CANCELLED|1|0||cancelled')
                    end
                else
                    redis.call('HSET', KEYS[1], ARGV[1], 'v2|' .. ARGV[2] .. '|CANCELLED|0|0||cancelled')
                end
                redis.call('EXPIRE', KEYS[1], ARGV[3])
                return 1
                """;
    }

    private String recordStateLua() {
        return """
                redis.call('HSET', KEYS[1], ARGV[1], ARGV[2])
                redis.call('EXPIRE', KEYS[1], ARGV[3])
                return 1
                """;
    }

    private String claimDailyQuotaLua() {
        return """
                local current = tonumber(redis.call('GET', KEYS[1]) or '0')
                if current >= tonumber(ARGV[1]) then
                    return 0
                end
                local next = redis.call('INCR', KEYS[1])
                if next == 1 then
                    redis.call('EXPIRE', KEYS[1], ARGV[2])
                end
                return 1
                """;
    }

    private String releaseDailyQuotaLua() {
        return """
                local current = tonumber(redis.call('GET', KEYS[1]) or '0')
                if current <= 0 then
                    return 0
                end
                return redis.call('DECR', KEYS[1])
                """;
    }
}
