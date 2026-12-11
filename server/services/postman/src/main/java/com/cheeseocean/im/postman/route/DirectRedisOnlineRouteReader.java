package com.cheeseocean.im.postman.route;

import com.cheeseocean.im.common.api.dto.route.RouteSnapshot;
import com.cheeseocean.im.common.core.constants.RedisKeys;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import com.cheeseocean.im.common.core.store.route.OnlineRouteService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongSupplier;

/**
 * postman 侧直读 Redis 在线路由表。
 *
 * <p>为什么跳过 Dubbo 查路由：在线路由真相位于 Redis HASH {@code online:user:v2:{userId}}，
 * 原本 postman 每条投递都要跨进程 Dubbo 调用随机一台 postoffice 再由 postoffice 查 Redis，
 * 放大 2 倍网络跳数且在峰值下把 postoffice Dubbo 线程池打满。
 * 本组件直连 Redis 只读解析（不修改路由状态），在无 Redis 时调用方自动回退到 Dubbo {@code OnlineRouteQueryService}。</p>
 */
@Component
@ConditionalOnBean(StringRedisTemplate.class)
public class DirectRedisOnlineRouteReader {

    private static final Logger log = CommonLoggers.POSTMAN;
    private static final String ROUTE_PREFIX = "route:";
    private static final String HEARTBEAT_PREFIX = "heartbeat:";
    private static final long DEFAULT_ROUTE_TTL_SECONDS = 1_800L;

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final Duration routeTtl;
    private final LongSupplier currentTimeMillis;
    private final OnlineRouteService onlineRouteService;

    @Autowired
    public DirectRedisOnlineRouteReader(
            StringRedisTemplate redisTemplate,
            ObjectMapper objectMapper,
            @Value("${cheeseim.online-route.ttl-seconds:1800}") long routeTtlSeconds,
            ObjectProvider<OnlineRouteService> onlineRouteServiceProvider) {
        this(redisTemplate, objectMapper,
                Duration.ofSeconds(routeTtlSeconds > 0L ? routeTtlSeconds : DEFAULT_ROUTE_TTL_SECONDS),
                System::currentTimeMillis,
                onlineRouteServiceProvider.getIfAvailable());
    }

    public DirectRedisOnlineRouteReader(
            StringRedisTemplate redisTemplate,
            ObjectMapper objectMapper,
            long routeTtlSeconds) {
        this(redisTemplate, objectMapper,
                Duration.ofSeconds(routeTtlSeconds > 0L ? routeTtlSeconds : DEFAULT_ROUTE_TTL_SECONDS),
                System::currentTimeMillis,
                null);
    }

    DirectRedisOnlineRouteReader(StringRedisTemplate redisTemplate,
            ObjectMapper objectMapper,
            Duration routeTtl,
            LongSupplier currentTimeMillis) {
        this(redisTemplate, objectMapper, routeTtl, currentTimeMillis, null);
    }

    DirectRedisOnlineRouteReader(StringRedisTemplate redisTemplate,
            ObjectMapper objectMapper,
            Duration routeTtl,
            LongSupplier currentTimeMillis,
            OnlineRouteService onlineRouteService) {
        this.redisTemplate = Objects.requireNonNull(redisTemplate, "redisTemplate");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
        this.routeTtl = Objects.requireNonNull(routeTtl, "routeTtl");
        this.currentTimeMillis = Objects.requireNonNull(currentTimeMillis, "currentTimeMillis");
        this.onlineRouteService = onlineRouteService;
    }

    /**
     * 批量查询多个用户的在线路由：优先委托 {@link OnlineRouteService#findByUsers} 走集群安全的单 RTT pipeline/异步命令。
     */
    public Map<String, List<RouteSnapshot>> findByUsers(Collection<String> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return Map.of();
        }
        if (onlineRouteService != null) {
            return onlineRouteService.findByUsers(userIds);
        }
        Map<String, List<RouteSnapshot>> result = new LinkedHashMap<>();
        for (String userId : userIds) {
            if (userId != null && !userId.isBlank() && !result.containsKey(userId)) {
                result.put(userId, findByUser(userId));
            }
        }
        return result;
    }

    public List<RouteSnapshot> findByUser(String userId) {
        if (userId == null || userId.isBlank()) {
            return List.of();
        }
        Map<Object, Object> entries = redisTemplate.opsForHash().entries(RedisKeys.onlineUser(userId));
        if (entries == null || entries.isEmpty()) {
            ImMetrics.route("miss");
            return List.of();
        }
        List<RouteSnapshot> snapshots = new ArrayList<>(entries.size() / 2 + 1);
        long staleBefore = currentTimeMillis.getAsLong() - routeTtl.toMillis();
        for (Map.Entry<Object, Object> entry : entries.entrySet()) {
            String field = String.valueOf(entry.getKey());
            if (!field.startsWith(ROUTE_PREFIX)) {
                continue;
            }
            try {
                RouteSnapshot snapshot = objectMapper.readValue(String.valueOf(entry.getValue()), RouteSnapshot.class);
                Object heartbeatValue = entries.get(HEARTBEAT_PREFIX + snapshot.getDeviceId());
                if (heartbeatValue != null) {
                    snapshot.setHeartbeatAt(Long.parseLong(String.valueOf(heartbeatValue)));
                }
                Long heartbeatAt = snapshot.getHeartbeatAt() != null
                        ? snapshot.getHeartbeatAt()
                        : snapshot.getConnectedAt();
                if (heartbeatAt == null || heartbeatAt < staleBefore) {
                    ImMetrics.route("stale");
                    continue;
                }
                snapshots.add(snapshot);
            } catch (JsonProcessingException | NumberFormatException exception) {
                log.warn("Failed to parse Redis online route snapshot: userId={}, field={}", userId, field, exception);
            }
        }
        snapshots.sort(Comparator.comparing(RouteSnapshot::getDeviceId, Comparator.nullsLast(String::compareTo)));
        ImMetrics.route(snapshots.isEmpty() ? "miss" : "hit");
        return snapshots;
    }
}
