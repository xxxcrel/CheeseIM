package com.cheeseocean.im.postoffice.service;

import com.cheeseocean.im.common.core.store.route.OnlineRouteHeartbeatWriter;
import com.cheeseocean.im.common.core.store.route.RouteHeartbeat;

import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.postoffice.config.ServerProperties;
import com.cheeseocean.im.postoffice.connection.ConnectionManager;
import com.cheeseocean.im.postoffice.connection.UserConnection;
import org.slf4j.Logger;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 节点本地路由心跳合并缓冲。
 *
 * <p>客户端心跳按 {@code connectionId} 确定性抖动分散至 {@code [persistInterval, persistInterval * 1.2)}
 * 窗口，到期后按 500 条分片批量写 Redis，避免重连风暴后的同步续期尖峰与单次超大 Lua 阻塞。</p>
 *
 * @author xxxcrel
 */
@Component
@EnableScheduling
public class RouteHeartbeatBuffer {

    private static final Logger log = CommonLoggers.POSTOFFICE;
    private static final int MAX_REDIS_CHUNK_SIZE = 500;

    private final OnlineRouteHeartbeatWriter writer;
    private final long persistIntervalMillis;
    private final int flushBatchSize;
    private final ConcurrentHashMap<String, PendingHeartbeat> pending = new ConcurrentHashMap<>();

    public RouteHeartbeatBuffer(OnlineRouteHeartbeatWriter writer, ServerProperties properties) {
        this.writer = writer;
        this.persistIntervalMillis = Math.max(
                30_000L, properties.getRouteHeartbeat().getPersistIntervalMs());
        this.flushBatchSize = Math.max(100, properties.getRouteHeartbeat().getFlushBatchSize());
    }

    public void record(UserConnection connection) {
        String deviceId = ConnectionManager.routeDeviceId(connection);
        if (connection == null || connection.getUserID() == null || deviceId == null
                || connection.getConnectionID() == null) {
            return;
        }
        String identity = connection.getConnectionID();
        long jitterWindow = Math.max(1_000L, persistIntervalMillis / 5L);
        long jitterMs = Math.floorMod(mixHash(identity.hashCode()), jitterWindow);
        pending.compute(identity, (ignored, current) -> new PendingHeartbeat(
                new RouteHeartbeat(
                        connection.getUserID(),
                        deviceId,
                        connection.getSessionId(),
                        connection.getConnectionID(),
                        connection.getLastActiveTime()),
                current == null
                        ? System.currentTimeMillis() + persistIntervalMillis + jitterMs
                        : current.flushAt()));
    }

    @Scheduled(fixedDelayString = "${cheeseim.postoffice.route-heartbeat.flush-interval-ms:1000}")
    public void flushDue() {
        long now = System.currentTimeMillis();
        List<PendingHeartbeat> due = new ArrayList<>(Math.min(flushBatchSize, pending.size()));
        for (PendingHeartbeat heartbeat : pending.values()) {
            if (heartbeat.flushAt() <= now) {
                due.add(heartbeat);
                if (due.size() >= flushBatchSize) {
                    break;
                }
            }
        }
        if (due.isEmpty()) {
            return;
        }
        for (int start = 0; start < due.size(); start += MAX_REDIS_CHUNK_SIZE) {
            int end = Math.min(due.size(), start + MAX_REDIS_CHUNK_SIZE);
            List<PendingHeartbeat> chunk = due.subList(start, end);
            try {
                writer.refreshBatch(chunk.stream().map(PendingHeartbeat::heartbeat).toList());
                for (PendingHeartbeat heartbeat : chunk) {
                    pending.remove(heartbeat.heartbeat().connectionId(), heartbeat);
                }
            } catch (RuntimeException exception) {
                long retryAt = System.currentTimeMillis() + 5_000L;
                for (PendingHeartbeat heartbeat : chunk) {
                    pending.computeIfPresent(
                            heartbeat.heartbeat().connectionId(),
                            (ignored, current) -> current == heartbeat
                                    ? new PendingHeartbeat(current.heartbeat(), retryAt)
                                    : current);
                }
                log.warn("批量刷新在线路由心跳分片失败，将保留待刷项重试: chunkSize={}", chunk.size(), exception);
            }
        }
    }

    private static int mixHash(int hash) {
        hash ^= (hash >>> 16);
        hash *= 0x85ebca6b;
        hash ^= (hash >>> 13);
        hash *= 0xc2b2ae35;
        hash ^= (hash >>> 16);
        return hash;
    }

    private record PendingHeartbeat(RouteHeartbeat heartbeat, long flushAt) {
    }
}
