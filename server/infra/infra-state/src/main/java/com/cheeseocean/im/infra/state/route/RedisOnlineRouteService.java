package com.cheeseocean.im.infra.state.route;

import com.cheeseocean.im.common.api.dto.route.RouteSnapshot;
import com.cheeseocean.im.common.core.cache.BoundedLocalCache;
import com.cheeseocean.im.common.core.constants.RedisKeys;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import com.cheeseocean.im.common.core.store.route.OnlineRouteHeartbeatWriter;
import com.cheeseocean.im.common.core.store.route.OnlineRouteService;
import com.cheeseocean.im.common.core.store.route.RouteHeartbeat;
import com.cheeseocean.im.infra.state.redis.RedisClusterSafeBatchExecutor;
import com.cheeseocean.im.infra.state.redis.RedisClusterSafeBatchExecutor.LuaInvocation;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.springframework.data.redis.connection.ReturnType;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

/**
 * 基于 Redis HASH + 单脚本 Lua 的在线路由与心跳批刷适配器。
 *
 * <p>单 key 多 field 结构（{@code online:user:{userId}}）将路由快照、心跳时间戳与
 * {@code connectionId} 围栏收敛到单次 Lua 执行，跨 slot 批刷统一经
 * {@link RedisClusterSafeBatchExecutor} 使用 {@code EVALSHA} 执行。</p>
 *
 * @author xxxcrel
 */
public class RedisOnlineRouteService implements OnlineRouteService, OnlineRouteHeartbeatWriter {

    private static final Logger logger = CommonLoggers.POSTOFFICE;

    private static final Duration DEFAULT_ROUTE_TTL = Duration.ofSeconds(600);
    private static final long DEFAULT_LOCAL_CACHE_TTL_MS = 2_000L;
    private static final int DEFAULT_LOCAL_CACHE_MAX_ENTRIES = 200_000;
    private static final String ROUTE_PREFIX = "route:";
    private static final String HEARTBEAT_PREFIX = "heartbeat:";
    private static final String CONNECTION_PREFIX = "connection:";

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final Duration routeTtl;
    private final LongSupplier currentTimeMillis;
    private final long localCacheTtlMs;
    private final BoundedLocalCache<String, List<RouteSnapshot>> localRouteCache;

    private final DefaultRedisScript<Long> registerScript;
    private final DefaultRedisScript<Long> registerSessionScript;
    private final DefaultRedisScript<Long> refreshGuardedScript;
    private final DefaultRedisScript<Long> refreshSessionGuardedScript;
    private final DefaultRedisScript<Long> unregisterScript;
    private final DefaultRedisScript<Long> unregisterSessionScript;
    private final ExecutorService staleCleanupExecutor;

    public RedisOnlineRouteService(StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
        this(redisTemplate, objectMapper, DEFAULT_ROUTE_TTL);
    }

    public RedisOnlineRouteService(
            StringRedisTemplate redisTemplate,
            ObjectMapper objectMapper,
            Duration routeTtl) {
        this(redisTemplate, objectMapper, routeTtl, System::currentTimeMillis);
    }

    RedisOnlineRouteService(
            StringRedisTemplate redisTemplate,
            ObjectMapper objectMapper,
            Duration routeTtl,
            LongSupplier currentTimeMillis) {
        this(redisTemplate, objectMapper, routeTtl, currentTimeMillis,
                DEFAULT_LOCAL_CACHE_TTL_MS, DEFAULT_LOCAL_CACHE_MAX_ENTRIES);
    }

    /**
     * 创建带进程内短 TTL 正向路由缓存的 Redis 在线路由服务。
     * {@code localCacheTtlMs <= 0} 时禁用本地缓存。
     */
    public RedisOnlineRouteService(
            StringRedisTemplate redisTemplate,
            ObjectMapper objectMapper,
            Duration routeTtl,
            LongSupplier currentTimeMillis,
            long localCacheTtlMs,
            int localCacheMaxEntries) {
        this.redisTemplate = Objects.requireNonNull(redisTemplate, "redisTemplate");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
        this.routeTtl = Objects.requireNonNull(routeTtl, "routeTtl");
        this.currentTimeMillis = Objects.requireNonNull(currentTimeMillis, "currentTimeMillis");
        this.localCacheTtlMs = Math.max(0L, localCacheTtlMs);
        this.localRouteCache = new BoundedLocalCache<>(Math.max(1, localCacheMaxEntries));
        this.registerScript = new DefaultRedisScript<>(registerLua(), Long.class);
        this.registerSessionScript = new DefaultRedisScript<>(registerSessionLua(), Long.class);
        this.refreshGuardedScript = new DefaultRedisScript<>(refreshGuardedLua(), Long.class);
        this.refreshSessionGuardedScript = new DefaultRedisScript<>(refreshSessionGuardedLua(), Long.class);
        this.unregisterScript = new DefaultRedisScript<>(unregisterLua(), Long.class);
        this.unregisterSessionScript = new DefaultRedisScript<>(unregisterSessionLua(), Long.class);
        AtomicInteger cleanupSeq = new AtomicInteger();
        this.staleCleanupExecutor = new ThreadPoolExecutor(
                2,
                4,
                60L,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(4096),
                runnable -> {
                    Thread thread = new Thread(runnable, "route-stale-cleanup-" + cleanupSeq.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                },
                new ThreadPoolExecutor.AbortPolicy());
    }

    @Override
    public void register(RouteSnapshot snapshot) {
        Objects.requireNonNull(snapshot, "snapshot");
        String userId = snapshot.getUserId();
        String deviceId = snapshot.getDeviceId();
        if (userId == null || deviceId == null) {
            logger.warn("Register route skipped: userId or deviceId is null, userId={}, deviceId={}", userId, deviceId);
            return;
        }
        String routeJson;
        try {
            routeJson = objectMapper.writeValueAsString(snapshot);
        } catch (JsonProcessingException e) {
            logger.error("Failed to serialize RouteSnapshot: userId={}, deviceId={}", userId, deviceId, e);
            return;
        }
        Long heartbeatAt = snapshot.getHeartbeatAt() != null ? snapshot.getHeartbeatAt() : snapshot.getConnectedAt();
        if (heartbeatAt == null) {
            heartbeatAt = System.currentTimeMillis();
        }
        redisTemplate.execute(
                registerScript,
                Collections.singletonList(RedisKeys.onlineUser(userId)),
                deviceId,
                routeJson,
                String.valueOf(heartbeatAt),
                String.valueOf(routeTtl.toSeconds()),
                Objects.toString(snapshot.getConnectionId(), ""));
        registerSessionIndex(snapshot, routeJson);
        localRouteCache.invalidate(userId);
    }

    @Override
    public void refreshBatch(List<RouteHeartbeat> heartbeats) {
        if (heartbeats == null || heartbeats.isEmpty()) {
            return;
        }
        List<RouteHeartbeat> valid = heartbeats.stream()
                .filter(heartbeat -> heartbeat != null
                        && heartbeat.userId() != null
                        && heartbeat.deviceId() != null
                        && heartbeat.connectionId() != null)
                .toList();
        if (valid.isEmpty()) {
            return;
        }
        String ttlArg = Long.toString(routeTtl.toSeconds());
        List<LuaInvocation> userInvocations = new ArrayList<>(valid.size());
        for (RouteHeartbeat heartbeat : valid) {
            userInvocations.add(new LuaInvocation(
                    Collections.singletonList(RedisKeys.onlineUser(heartbeat.userId())),
                    List.of(
                            heartbeat.deviceId(),
                            heartbeat.connectionId(),
                            Long.toString(heartbeat.heartbeatAt()),
                            ttlArg)));
        }
        List<Object> userResults = RedisClusterSafeBatchExecutor.executeLuaBatch(
                redisTemplate, refreshGuardedScript, ReturnType.INTEGER, userInvocations);
        List<RouteHeartbeat> accepted = new ArrayList<>();
        for (int i = 0; i < valid.size() && i < userResults.size(); i++) {
            Object result = userResults.get(i);
            RouteHeartbeat heartbeat = valid.get(i);
            if (result instanceof Number number && number.longValue() == 1L
                    && heartbeat.sessionId() != null && !heartbeat.sessionId().isBlank()) {
                accepted.add(heartbeat);
            }
        }
        if (accepted.isEmpty()) {
            return;
        }
        List<LuaInvocation> sessionInvocations = new ArrayList<>(accepted.size());
        for (RouteHeartbeat heartbeat : accepted) {
            String field = sessionField(heartbeat.userId(), heartbeat.deviceId());
            sessionInvocations.add(new LuaInvocation(
                    Collections.singletonList(RedisKeys.onlineSession(heartbeat.sessionId())),
                    List.of(
                            field,
                            heartbeat.connectionId(),
                            Long.toString(heartbeat.heartbeatAt()),
                            ttlArg)));
        }
        RedisClusterSafeBatchExecutor.executeLuaBatch(
                redisTemplate, refreshSessionGuardedScript, ReturnType.INTEGER, sessionInvocations);
    }

    @Override
    public void unregister(String userId, String deviceId, String connectionId) {
        if (userId == null || deviceId == null) {
            return;
        }
        RouteSnapshot snapshot = findRouteByDevice(userId, deviceId);
        if (!matchesConnection(snapshot, connectionId)) {
            return;
        }
        Long removed = redisTemplate.execute(
                unregisterScript,
                Collections.singletonList(RedisKeys.onlineUser(userId)),
                deviceId,
                String.valueOf(routeTtl.toSeconds()),
                Objects.toString(connectionId, ""));
        if (Long.valueOf(1L).equals(removed)) {
            unregisterSessionIndex(snapshot, connectionId);
            localRouteCache.invalidate(userId);
        }
    }

    @Override
    public List<RouteSnapshot> findByUser(String userId) {
        if (userId == null) {
            return List.of();
        }
        Map<Object, Object> entries = redisTemplate.opsForHash().entries(RedisKeys.onlineUser(userId));
        return parseUserRoutes(userId, entries, false);
    }

    @Override
    public Map<String, List<RouteSnapshot>> findByUsers(Collection<String> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return Map.of();
        }
        long now = currentTimeMillis.getAsLong();
        boolean cacheEnabled = localCacheTtlMs > 0L;
        List<String> missedUserIds = new ArrayList<>(userIds.size());
        List<String> missedKeys = new ArrayList<>(userIds.size());
        Map<String, List<RouteSnapshot>> result = new LinkedHashMap<>();
        for (String userId : userIds) {
            if (userId == null || userId.isBlank() || result.containsKey(userId)) {
                continue;
            }
            if (cacheEnabled) {
                List<RouteSnapshot> cached = localRouteCache.getIfPresent(userId, now);
                if (cached != null && !cached.isEmpty()) {
                    result.put(userId, cached);
                    continue;
                }
            }
            result.put(userId, List.of());
            missedUserIds.add(userId);
            missedKeys.add(RedisKeys.onlineUser(userId));
        }
        if (missedKeys.isEmpty()) {
            return result;
        }
        if (missedKeys.size() == 1) {
            String userId = missedUserIds.get(0);
            List<RouteSnapshot> routes = findByUser(userId);
            List<RouteSnapshot> immutable = routes.isEmpty() ? List.of() : List.copyOf(routes);
            if (cacheEnabled && !immutable.isEmpty()) {
                localRouteCache.put(userId, immutable, localCacheTtlMs, now);
            }
            result.put(userId, immutable);
            return result;
        }
        List<Map<String, String>> rawHashes = RedisClusterSafeBatchExecutor.executeHashGetAlls(redisTemplate, missedKeys);
        for (int i = 0; i < missedUserIds.size(); i++) {
            String userId = missedUserIds.get(i);
            Map<String, String> entries = i < rawHashes.size() ? rawHashes.get(i) : Map.of();
            List<RouteSnapshot> parsed = parseUserRoutes(userId, entries, true);
            List<RouteSnapshot> immutable = parsed.isEmpty() ? List.of() : List.copyOf(parsed);
            if (cacheEnabled && !immutable.isEmpty()) {
                localRouteCache.put(userId, immutable, localCacheTtlMs, now);
            }
            result.put(userId, immutable);
        }
        return result;
    }

    @Override
    public Map<String, List<RouteSnapshot>> findByUsersFresh(Collection<String> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return Map.of();
        }
        long now = currentTimeMillis.getAsLong();
        boolean cacheEnabled = localCacheTtlMs > 0L;
        List<String> uniqueUserIds = new ArrayList<>(userIds.size());
        List<String> keys = new ArrayList<>(userIds.size());
        Map<String, List<RouteSnapshot>> result = new LinkedHashMap<>();
        for (String userId : userIds) {
            if (userId == null || userId.isBlank() || result.containsKey(userId)) {
                continue;
            }
            result.put(userId, List.of());
            uniqueUserIds.add(userId);
            keys.add(RedisKeys.onlineUser(userId));
        }
        if (keys.isEmpty()) {
            return Map.of();
        }
        if (keys.size() == 1) {
            String userId = uniqueUserIds.get(0);
            List<RouteSnapshot> routes = findByUser(userId);
            List<RouteSnapshot> immutable = routes.isEmpty() ? List.of() : List.copyOf(routes);
            if (cacheEnabled && !immutable.isEmpty()) {
                localRouteCache.put(userId, immutable, localCacheTtlMs, now);
            } else {
                localRouteCache.invalidate(userId);
            }
            result.put(userId, immutable);
            return result;
        }
        List<Map<String, String>> rawHashes = RedisClusterSafeBatchExecutor.executeHashGetAlls(redisTemplate, keys);
        for (int i = 0; i < uniqueUserIds.size(); i++) {
            String userId = uniqueUserIds.get(i);
            Map<String, String> entries = i < rawHashes.size() ? rawHashes.get(i) : Map.of();
            List<RouteSnapshot> parsed = parseUserRoutes(userId, entries, true);
            List<RouteSnapshot> immutable = parsed.isEmpty() ? List.of() : List.copyOf(parsed);
            if (cacheEnabled && !immutable.isEmpty()) {
                localRouteCache.put(userId, immutable, localCacheTtlMs, now);
            } else {
                localRouteCache.invalidate(userId);
            }
            result.put(userId, immutable);
        }
        return result;
    }

    @Override
    public void invalidateLocalRoutes(Collection<String> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return;
        }
        for (String userId : userIds) {
            if (userId != null && !userId.isBlank()) {
                localRouteCache.invalidate(userId);
            }
        }
    }

    private List<RouteSnapshot> parseUserRoutes(String userId, Map<?, ?> entries, boolean asyncCleanupStale) {
        if (entries == null || entries.isEmpty()) {
            ImMetrics.route("miss");
            return List.of();
        }
        List<RouteSnapshot> snapshots = new ArrayList<>(entries.size() / 2 + 1);
        for (Map.Entry<?, ?> entry : entries.entrySet()) {
            String field = String.valueOf(entry.getKey());
            if (!field.startsWith(ROUTE_PREFIX)) {
                continue;
            }
            String routeJson = String.valueOf(entry.getValue());
            try {
                RouteSnapshot snapshot = objectMapper.readValue(routeJson, RouteSnapshot.class);
                Object heartbeatValue = entries.get(HEARTBEAT_PREFIX + snapshot.getDeviceId());
                if (heartbeatValue != null) {
                    long hb = Long.parseLong(String.valueOf(heartbeatValue));
                    snapshot.setHeartbeatAt(hb);
                }
                if (isStale(snapshot)) {
                    ImMetrics.route("stale");
                    if (asyncCleanupStale) {
                        scheduleStaleUserRouteCleanup(userId, snapshot);
                    } else {
                        removeStaleUserRoute(userId, snapshot);
                    }
                    continue;
                }
                snapshots.add(snapshot);
            } catch (JsonProcessingException e) {
                logger.warn("Failed to deserialize RouteSnapshot: userId={}, field={}", userId, field, e);
            } catch (NumberFormatException e) {
                logger.warn("Failed to parse heartbeat timestamp: userId={}, field={}", userId, field, e);
            }
        }
        sortByDevice(snapshots);
        ImMetrics.route(snapshots.isEmpty() ? "miss" : "hit");
        return snapshots;
    }

    @Override
    public List<RouteSnapshot> findBySession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return List.of();
        }
        Map<Object, Object> entries = redisTemplate.opsForHash().entries(RedisKeys.onlineSession(sessionId));
        if (entries == null || entries.isEmpty()) {
            return List.of();
        }
        List<RouteSnapshot> snapshots = new ArrayList<>(entries.size());
        for (Map.Entry<Object, Object> entry : entries.entrySet()) {
            String field = String.valueOf(entry.getKey());
            if (field.startsWith(HEARTBEAT_PREFIX) || field.startsWith(CONNECTION_PREFIX)) {
                continue;
            }
            try {
                RouteSnapshot snapshot = objectMapper.readValue(String.valueOf(entry.getValue()), RouteSnapshot.class);
                Object heartbeatValue = entries.get(HEARTBEAT_PREFIX + field);
                if (heartbeatValue != null) {
                    snapshot.setHeartbeatAt(Long.parseLong(String.valueOf(heartbeatValue)));
                }
                if (isStale(snapshot)) {
                    removeStaleUserRoute(snapshot.getUserId(), snapshot);
                    continue;
                }
                snapshots.add(snapshot);
            } catch (JsonProcessingException e) {
                logger.warn("Failed to deserialize session RouteSnapshot: sessionId={}, field={}",
                        sessionId, entry.getKey(), e);
            } catch (NumberFormatException e) {
                logger.warn("Failed to parse session heartbeat: sessionId={}, field={}",
                        sessionId, entry.getKey(), e);
            }
        }
        sortByDevice(snapshots);
        return snapshots;
    }

    private String registerLua() {
        return """
                local key = KEYS[1]
                local deviceId = ARGV[1]
                local routeJson = ARGV[2]
                local heartbeatAt = ARGV[3]
                local ttlSeconds = tonumber(ARGV[4])
                redis.call('HSET', key, 'route:' .. deviceId, routeJson)
                redis.call('HSET', key, 'heartbeat:' .. deviceId, heartbeatAt)
                redis.call('HSET', key, 'connection:' .. deviceId, ARGV[5])
                redis.call('EXPIRE', key, ttlSeconds)
                return 1
                """;
    }

    private String refreshGuardedLua() {
        return """
                local key = KEYS[1]
                local deviceId = ARGV[1]
                if redis.call('HGET', key, 'connection:' .. deviceId) ~= ARGV[2] then return 0 end
                redis.call('HSET', key, 'heartbeat:' .. deviceId, ARGV[3])
                redis.call('EXPIRE', key, tonumber(ARGV[4]))
                return 1
                """;
    }

    private String refreshSessionGuardedLua() {
        return """
                local key = KEYS[1]
                local field = ARGV[1]
                if redis.call('HGET', key, 'connection:' .. field) ~= ARGV[2] then return 0 end
                redis.call('HSET', key, 'heartbeat:' .. field, ARGV[3])
                redis.call('EXPIRE', key, tonumber(ARGV[4]))
                return 1
                """;
    }

    private String unregisterLua() {
        return """
                local key = KEYS[1]
                local deviceId = ARGV[1]
                local ttlSeconds = tonumber(ARGV[2])
                local storedConnection = redis.call('HGET', key, 'connection:' .. deviceId)
                if storedConnection then
                    if storedConnection ~= ARGV[3] then return 0 end
                elseif ARGV[3] ~= '' then
                    return 0
                end
                local deleted = redis.call('HDEL', key, 'route:' .. deviceId, 'heartbeat:' .. deviceId, 'connection:' .. deviceId)
                if deleted == 0 then
                    return 0
                end
                local remaining = redis.call('HLEN', key)
                if remaining == 0 then
                    redis.call('DEL', key)
                    return 1
                end
                redis.call('EXPIRE', key, ttlSeconds)
                return 1
                """;
    }

    private String registerSessionLua() {
        return """
                local key = KEYS[1]
                local field = ARGV[1]
                redis.call('HSET', key, field, ARGV[2], 'heartbeat:' .. field, ARGV[3], 'connection:' .. field, ARGV[4])
                redis.call('EXPIRE', key, tonumber(ARGV[5]))
                return 1
                """;
    }

    private void registerSessionIndex(RouteSnapshot snapshot, String routeJson) {
        if (snapshot.getSessionId() == null || snapshot.getSessionId().isBlank()) {
            return;
        }
        String sessionKey = RedisKeys.onlineSession(snapshot.getSessionId());
        String field = sessionField(snapshot.getUserId(), snapshot.getDeviceId());
        String heartbeat = Objects.toString(
                snapshot.getHeartbeatAt(), Objects.toString(snapshot.getConnectedAt(), "0"));
        redisTemplate.execute(
                registerSessionScript,
                Collections.singletonList(sessionKey),
                field,
                routeJson,
                heartbeat,
                Objects.toString(snapshot.getConnectionId(), ""),
                String.valueOf(routeTtl.toSeconds()));
    }

    private String unregisterSessionLua() {
        return """
                local key = KEYS[1]
                local field = ARGV[1]
                local storedConnection = redis.call('HGET', key, 'connection:' .. field)
                if storedConnection then
                    if storedConnection ~= ARGV[2] then return 0 end
                elseif ARGV[2] ~= '' then
                    return 0
                end
                redis.call('HDEL', key, field, 'heartbeat:' .. field, 'connection:' .. field)
                if redis.call('HLEN', key) == 0 then redis.call('DEL', key) end
                return 1
                """;
    }

    private void unregisterSessionIndex(RouteSnapshot snapshot, String connectionId) {
        if (snapshot == null || snapshot.getSessionId() == null || snapshot.getSessionId().isBlank()) {
            return;
        }
        String sessionKey = RedisKeys.onlineSession(snapshot.getSessionId());
        String field = sessionField(snapshot.getUserId(), snapshot.getDeviceId());
        redisTemplate.execute(
                unregisterSessionScript,
                Collections.singletonList(sessionKey),
                field,
                Objects.toString(connectionId, ""));
    }

    private RouteSnapshot findRouteByDevice(String userId, String deviceId) {
        if (userId == null || deviceId == null) {
            return null;
        }
        Object routeJson = redisTemplate.opsForHash().get(RedisKeys.onlineUser(userId), ROUTE_PREFIX + deviceId);
        if (routeJson == null) {
            return null;
        }
        try {
            return objectMapper.readValue(String.valueOf(routeJson), RouteSnapshot.class);
        } catch (JsonProcessingException e) {
            logger.warn("Failed to deserialize RouteSnapshot by device: userId={}, deviceId={}", userId, deviceId, e);
            return null;
        }
    }

    private boolean isStale(RouteSnapshot snapshot) {
        Long heartbeatAt = snapshot.getHeartbeatAt() != null
                ? snapshot.getHeartbeatAt()
                : snapshot.getConnectedAt();
        return heartbeatAt == null
                || heartbeatAt < currentTimeMillis.getAsLong() - routeTtl.toMillis();
    }

    private void scheduleStaleUserRouteCleanup(String userId, RouteSnapshot snapshot) {
        if (userId == null || snapshot.getDeviceId() == null) {
            return;
        }
        try {
            staleCleanupExecutor.execute(() -> removeStaleUserRoute(userId, snapshot));
        } catch (RejectedExecutionException ignored) {
            // 清理队列满时放弃异步清理，由 Redis TTL 自动回收，绝不阻塞批量投递主线程。
        }
    }

    private void removeStaleUserRoute(String userId, RouteSnapshot snapshot) {
        if (userId == null || snapshot.getDeviceId() == null) {
            return;
        }
        // 已持有完整 snapshot，直接按已知 connectionId/sessionId 清理，避免多做 1 次多余的 HGET RTT。
        String expectedConnectionId = Objects.toString(snapshot.getConnectionId(), "");
        Long removed = redisTemplate.execute(
                unregisterScript,
                Collections.singletonList(RedisKeys.onlineUser(userId)),
                snapshot.getDeviceId(),
                String.valueOf(routeTtl.toSeconds()),
                expectedConnectionId);
        if (removed != null && removed > 0 && snapshot.getSessionId() != null && !snapshot.getSessionId().isBlank()) {
            unregisterSessionIndex(snapshot, expectedConnectionId);
        }
    }

    private static void sortByDevice(List<RouteSnapshot> snapshots) {
        snapshots.sort(Comparator.comparing(RouteSnapshot::getDeviceId, Comparator.nullsLast(String::compareTo)));
    }

    private static String sessionField(String userId, String deviceId) {
        return Objects.toString(userId, "") + ":" + Objects.toString(deviceId, "");
    }

    private static boolean matchesConnection(RouteSnapshot snapshot, String connectionId) {
        if (snapshot == null) {
            return false;
        }
        if (connectionId == null || connectionId.isBlank()) {
            return true;
        }
        return connectionId.equals(snapshot.getConnectionId());
    }
}
