package com.cheeseocean.im.postoffice.dedup;

import com.cheeseocean.im.common.core.constants.RedisKeys;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import io.lettuce.core.RedisFuture;
import io.lettuce.core.RedisNoScriptException;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.cluster.api.async.RedisClusterAsyncCommands;
import org.slf4j.Logger;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Redis 原子 claim/commit/abort 投递去重状态机。
 *
 * @author xxxcrel
 */
@Service
public class RedisDeliveryDedupStore implements DeliveryDedupStore {

    private static final Logger logger = CommonLoggers.POSTOFFICE;
    private static final String CLAIM_PREFIX = "claim:";
    private static final int LOCAL_DELIVERED_MAX_ENTRIES = 100_000;
    private static final long LOCAL_DELIVERED_MAX_TTL_MS = 60_000L;

    private static final DefaultRedisScript<Long> CLAIM_SCRIPT = new DefaultRedisScript<>("""
            local current = redis.call('GET', KEYS[1])
            if not current then
              redis.call('SET', KEYS[1], ARGV[1], 'EX', ARGV[2], 'NX')
              return 1
            end
            if current == 'delivered' then return 2 end
            return 3
            """, Long.class);
    private static final DefaultRedisScript<Long> COMMIT_SCRIPT = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[1]) == ARGV[1] then
              redis.call('SET', KEYS[1], 'delivered', 'EX', ARGV[2])
              return 1
            end
            return 0
            """, Long.class);
    private static final DefaultRedisScript<Long> ABORT_SCRIPT = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[1]) == ARGV[1] then
              return redis.call('DEL', KEYS[1])
            end
            return 0
            """, Long.class);

    private final StringRedisTemplate redisTemplate;
    private final long deliveredTtlSeconds;
    private final long claimTtlSeconds;
    private final long localDeliveredTtlMs;
    /** 本节点已确认 DELIVERED 终态的短 TTL 有界缓存，重放消息短路直返 DELIVERED 降低 Redis 写/读开销。 */
    private final ConcurrentHashMap<String, Long> localDeliveredCache = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicBoolean localEvicting = new java.util.concurrent.atomic.AtomicBoolean(false);

    public RedisDeliveryDedupStore(
            StringRedisTemplate redisTemplate,
            @Value("${cheeseim.delivery.dedup.ttl-seconds:600}") long deliveredTtlSeconds,
            @Value("${cheeseim.delivery.dedup.claim-ttl-seconds:30}") long claimTtlSeconds) {
        this.redisTemplate = Objects.requireNonNull(redisTemplate, "redisTemplate");
        this.deliveredTtlSeconds = Math.max(1L, deliveredTtlSeconds);
        this.claimTtlSeconds = Math.max(1L, claimTtlSeconds);
        this.localDeliveredTtlMs = Math.min(this.deliveredTtlSeconds * 1_000L, LOCAL_DELIVERED_MAX_TTL_MS);
    }

    @Override
    public Claim claim(String deliveryId, String userId, String deviceId) {
        if (deliveryId == null || userId == null) {
            ImMetrics.dedup("unavailable");
            return Claim.status(ClaimStatus.UNAVAILABLE);
        }
        String key = RedisKeys.deliveryIdem(deliveryId, userId, deviceId == null ? "*" : deviceId);
        if (isLocallyDelivered(key)) {
            ImMetrics.dedup("delivered");
            return Claim.status(ClaimStatus.DELIVERED);
        }
        String token = UUID.randomUUID().toString();
        try {
            Long result = redisTemplate.execute(CLAIM_SCRIPT, List.of(key),
                    CLAIM_PREFIX + token, Long.toString(claimTtlSeconds));
            if (result == null) {
                logger.warn("Redis delivery claim returned null for key={}", key);
                return Claim.status(ClaimStatus.UNAVAILABLE);
            }
            Claim claim = switch (result.intValue()) {
                case 1 -> Claim.acquired(key, token);
                case 2 -> {
                    markLocallyDelivered(key);
                    yield Claim.status(ClaimStatus.DELIVERED);
                }
                case 3 -> Claim.status(ClaimStatus.IN_PROGRESS);
                default -> Claim.status(ClaimStatus.UNAVAILABLE);
            };
            ImMetrics.dedup(claim.status().name().toLowerCase());
            return claim;
        } catch (RuntimeException e) {
            logger.error("Redis delivery claim failed for key={}", key, e);
            ImMetrics.dedup("unavailable");
            return Claim.status(ClaimStatus.UNAVAILABLE);
        }
    }

    @Override
    public boolean commit(Claim claim) {
        boolean committed = transition(COMMIT_SCRIPT, claim, Long.toString(deliveredTtlSeconds), "commit");
        if (committed && claim != null && claim.key() != null) {
            markLocallyDelivered(claim.key());
        }
        return committed;
    }

    @Override
    public boolean abort(Claim claim) {
        return transition(ABORT_SCRIPT, claim, null, "abort");
    }

    @Override
    public CompletableFuture<Claim> claimAsync(String deliveryId, String userId, String deviceId) {
        if (deliveryId == null || userId == null) {
            ImMetrics.dedup("unavailable");
            return CompletableFuture.completedFuture(Claim.status(ClaimStatus.UNAVAILABLE));
        }
        String key = RedisKeys.deliveryIdem(deliveryId, userId, deviceId == null ? "*" : deviceId);
        if (isLocallyDelivered(key)) {
            ImMetrics.dedup("delivered");
            return CompletableFuture.completedFuture(Claim.status(ClaimStatus.DELIVERED));
        }
        String token = UUID.randomUUID().toString();
        CompletableFuture<Object> evalFuture = tryAsyncEvalLong(
                CLAIM_SCRIPT, key, CLAIM_PREFIX + token, Long.toString(claimTtlSeconds));
        if (evalFuture == null) {
            return CompletableFuture.completedFuture(claim(deliveryId, userId, deviceId));
        }
        return evalFuture.handle((raw, throwable) -> {
            if (throwable != null) {
                logger.error("Redis async delivery claim failed for key={}", key, unwrap(throwable));
                ImMetrics.dedup("unavailable");
                return Claim.status(ClaimStatus.UNAVAILABLE);
            }
            Long result = toLong(raw);
            if (result == null) {
                logger.warn("Redis async delivery claim returned null for key={}", key);
                return Claim.status(ClaimStatus.UNAVAILABLE);
            }
            Claim claim = switch (result.intValue()) {
                case 1 -> Claim.acquired(key, token);
                case 2 -> {
                    markLocallyDelivered(key);
                    yield Claim.status(ClaimStatus.DELIVERED);
                }
                case 3 -> Claim.status(ClaimStatus.IN_PROGRESS);
                default -> Claim.status(ClaimStatus.UNAVAILABLE);
            };
            ImMetrics.dedup(claim.status().name().toLowerCase());
            return claim;
        });
    }

    @Override
    public CompletableFuture<Boolean> commitAsync(Claim claim) {
        return transitionAsync(COMMIT_SCRIPT, claim, Long.toString(deliveredTtlSeconds), "commit")
                .whenComplete((committed, throwable) -> {
                    if (throwable == null && Boolean.TRUE.equals(committed) && claim != null && claim.key() != null) {
                        markLocallyDelivered(claim.key());
                    }
                });
    }

    private boolean isLocallyDelivered(String key) {
        Long expiresAt = localDeliveredCache.get(key);
        if (expiresAt == null) {
            return false;
        }
        if (System.currentTimeMillis() < expiresAt) {
            return true;
        }
        localDeliveredCache.remove(key, expiresAt);
        return false;
    }

    private void markLocallyDelivered(String key) {
        long now = System.currentTimeMillis();
        if (localDeliveredCache.size() >= LOCAL_DELIVERED_MAX_ENTRIES
                && localEvicting.compareAndSet(false, true)) {
            try {
                localDeliveredCache.entrySet().removeIf(entry -> entry.getValue() <= now);
                if (localDeliveredCache.size() >= LOCAL_DELIVERED_MAX_ENTRIES) {
                    int targetRemove = Math.max(1, LOCAL_DELIVERED_MAX_ENTRIES / 5);
                    Iterator<String> iterator = localDeliveredCache.keySet().iterator();
                    int removed = 0;
                    while (iterator.hasNext() && removed < targetRemove) {
                        iterator.next();
                        iterator.remove();
                        removed++;
                    }
                }
            } finally {
                localEvicting.set(false);
            }
        }
        localDeliveredCache.put(key, now + localDeliveredTtlMs);
    }

    @Override
    public CompletableFuture<Boolean> abortAsync(Claim claim) {
        return transitionAsync(ABORT_SCRIPT, claim, null, "abort");
    }

    private CompletableFuture<Boolean> transitionAsync(
            DefaultRedisScript<Long> script,
            Claim claim,
            String ttl,
            String operation) {
        if (claim == null || claim.status() != ClaimStatus.ACQUIRED || claim.key() == null || claim.token() == null) {
            return CompletableFuture.completedFuture(false);
        }
        String claimValue = CLAIM_PREFIX + claim.token();
        CompletableFuture<Object> evalFuture = ttl == null
                ? tryAsyncEvalLong(script, claim.key(), claimValue)
                : tryAsyncEvalLong(script, claim.key(), claimValue, ttl);
        if (evalFuture == null) {
            return CompletableFuture.completedFuture(transition(script, claim, ttl, operation));
        }
        return evalFuture.handle((raw, throwable) -> {
            if (throwable != null) {
                logger.error("Redis async delivery {} failed for key={}", operation, claim.key(), unwrap(throwable));
                return false;
            }
            return Long.valueOf(1L).equals(toLong(raw));
        });
    }

    @SuppressWarnings("unchecked")
    private CompletableFuture<Object> tryAsyncEvalLong(
            DefaultRedisScript<Long> script,
            String key,
            String... args) {
        try {
            byte[][] keyBytes = new byte[][]{key.getBytes(StandardCharsets.UTF_8)};
            byte[][] argBytes = new byte[args.length][];
            for (int i = 0; i < args.length; i++) {
                argBytes[i] = args[i].getBytes(StandardCharsets.UTF_8);
            }
            return redisTemplate.execute((RedisCallback<CompletableFuture<Object>>) connection -> {
                Object nativeConn = connection.getNativeConnection();
                if (!(nativeConn instanceof RedisClusterAsyncCommands<?, ?> rawAsync)) {
                    return null;
                }
                RedisClusterAsyncCommands<byte[], byte[]> async =
                        (RedisClusterAsyncCommands<byte[], byte[]>) rawAsync;
                RedisFuture<Object> shaFuture = async.evalsha(
                        script.getSha1(), ScriptOutputType.INTEGER, keyBytes, argBytes);
                return shaFuture.toCompletableFuture().handle((value, throwable) -> {
                    if (throwable == null) {
                        return CompletableFuture.completedFuture(value);
                    }
                    if (isNoScript(throwable)) {
                        // 不复用可能已归还连接池的旧 nativeConn，切离 Lettuce I/O 线程后重新借用有效连接执行 EVAL。
                        return CompletableFuture.supplyAsync(() -> evalOnFreshConnection(script, key, keyBytes, argBytes, args))
                                .thenCompose(stage -> stage);
                    }
                    return CompletableFuture.<Object>failedFuture(unwrap(throwable));
                }).thenCompose(stage -> stage);
            });
        } catch (RuntimeException exception) {
            return CompletableFuture.failedFuture(exception);
        }
    }

    @SuppressWarnings("unchecked")
    private CompletableFuture<Object> evalOnFreshConnection(
            DefaultRedisScript<Long> script,
            String key,
            byte[][] keyBytes,
            byte[][] argBytes,
            String... args) {
        CompletableFuture<Object> asyncEval = redisTemplate.execute((RedisCallback<CompletableFuture<Object>>) conn -> {
            Object nativeConn = conn.getNativeConnection();
            if (!(nativeConn instanceof RedisClusterAsyncCommands<?, ?> rawAsync)) {
                return null;
            }
            RedisClusterAsyncCommands<byte[], byte[]> async =
                    (RedisClusterAsyncCommands<byte[], byte[]>) rawAsync;
            return async.eval(script.getScriptAsString(), ScriptOutputType.INTEGER, keyBytes, argBytes)
                    .toCompletableFuture();
        });
        if (asyncEval != null) {
            return asyncEval;
        }
        return CompletableFuture.completedFuture(redisTemplate.execute(script, List.of(key), (Object[]) args));
    }

    private static Long toLong(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Number number) {
            return number.longValue();
        }
        if (raw instanceof byte[] bytes) {
            return Long.parseLong(new String(bytes, StandardCharsets.UTF_8));
        }
        return Long.parseLong(String.valueOf(raw));
    }

    private static boolean isNoScript(Throwable throwable) {
        Throwable cursor = throwable;
        while (cursor != null) {
            if (cursor instanceof RedisNoScriptException) {
                return true;
            }
            String message = cursor.getMessage();
            if (message != null && message.contains("NOSCRIPT")) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    private static Throwable unwrap(Throwable throwable) {
        if (throwable instanceof CompletionException && throwable.getCause() != null) {
            return throwable.getCause();
        }
        return throwable;
    }

    private boolean transition(DefaultRedisScript<Long> script, Claim claim, String ttl, String operation) {
        if (claim == null || claim.status() != ClaimStatus.ACQUIRED || claim.key() == null || claim.token() == null) {
            return false;
        }
        try {
            String claimValue = CLAIM_PREFIX + claim.token();
            Long result = ttl == null
                    ? redisTemplate.execute(script, List.of(claim.key()), claimValue)
                    : redisTemplate.execute(script, List.of(claim.key()), claimValue, ttl);
            return Long.valueOf(1L).equals(result);
        } catch (RuntimeException e) {
            logger.error("Redis delivery {} failed for key={}", operation, claim.key(), e);
            return false;
        }
    }
}
