package com.cheeseocean.im.postoffice.service;

import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.store.route.OnlineRouteHeartbeatWriter;
import com.cheeseocean.im.common.core.store.route.RouteHeartbeat;
import com.cheeseocean.im.postoffice.config.ServerProperties;
import com.cheeseocean.im.postoffice.connection.ConnectionManager;
import com.cheeseocean.im.postoffice.connection.UserConnection;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 节点本地路由心跳合并缓冲。
 *
 * <p>客户端心跳按 {@code connectionId} 确定性抖动分散至 {@code [persistInterval, persistInterval * 1.2)}
 * 窗口，并按 4 分片并行批刷（每片按 500 条切分写 Redis），同时跳过已断连条目，避免单线程全表扫描与无效 Redis 写入。</p>
 *
 * @author xxxcrel
 */
@Component
@EnableScheduling
public class RouteHeartbeatBuffer {

    private static final Logger log = CommonLoggers.POSTOFFICE;
    private static final int MAX_REDIS_CHUNK_SIZE = 500;
    private static final int SHARD_COUNT = 4;

    private final OnlineRouteHeartbeatWriter writer;
    private final ConnectionManager connectionManager;
    private final long persistIntervalMillis;
    private final int flushBatchSize;
    private final List<ConcurrentHashMap<String, PendingHeartbeat>> shards;
    private final ExecutorService flushExecutor;

    @Autowired
    public RouteHeartbeatBuffer(
            OnlineRouteHeartbeatWriter writer,
            ServerProperties properties,
            ObjectProvider<ConnectionManager> connectionManagerProvider) {
        this(writer, properties, connectionManagerProvider == null ? null : connectionManagerProvider.getIfAvailable());
    }

    public RouteHeartbeatBuffer(OnlineRouteHeartbeatWriter writer, ServerProperties properties) {
        this(writer, properties, (ConnectionManager) null);
    }

    private RouteHeartbeatBuffer(
            OnlineRouteHeartbeatWriter writer,
            ServerProperties properties,
            ConnectionManager connectionManager) {
        this.writer = writer;
        this.connectionManager = connectionManager;
        this.persistIntervalMillis = Math.max(
                30_000L, properties.getRouteHeartbeat().getPersistIntervalMs());
        this.flushBatchSize = Math.max(100, properties.getRouteHeartbeat().getFlushBatchSize());
        this.shards = new ArrayList<>(SHARD_COUNT);
        for (int i = 0; i < SHARD_COUNT; i++) {
            this.shards.add(new ConcurrentHashMap<>());
        }
        AtomicInteger threadIndex = new AtomicInteger(1);
        this.flushExecutor = Executors.newFixedThreadPool(SHARD_COUNT, r -> {
            Thread t = new Thread(r, "route-heartbeat-flush-" + threadIndex.getAndIncrement());
            t.setDaemon(true);
            return t;
        });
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
        shardFor(identity).compute(identity, (ignored, current) -> new PendingHeartbeat(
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

    /** 连接断开时立即摘除待刷路由心跳，避免后续到期白跑无效 Redis 批刷。 */
    public void remove(String connectionId) {
        if (connectionId == null || connectionId.isBlank()) {
            return;
        }
        shardFor(connectionId).remove(connectionId);
    }

    @Scheduled(fixedDelayString = "${cheeseim.postoffice.route-heartbeat.flush-interval-ms:1000}")
    public void flushDue() {
        long now = System.currentTimeMillis();
        int perShardLimit = Math.max(1, (flushBatchSize + SHARD_COUNT - 1) / SHARD_COUNT);
        List<CompletableFuture<Void>> futures = new ArrayList<>(SHARD_COUNT);
        for (ConcurrentHashMap<String, PendingHeartbeat> shard : shards) {
            if (shard.isEmpty()) {
                continue;
            }
            futures.add(CompletableFuture.runAsync(() -> flushShard(shard, now, perShardLimit), flushExecutor));
        }
        if (!futures.isEmpty()) {
            CompletableFuture.allOf(futures.toArray(new CompletableFuture<?>[0])).join();
        }
    }

    private void flushShard(ConcurrentHashMap<String, PendingHeartbeat> shard, long now, int shardLimit) {
        List<PendingHeartbeat> due = new ArrayList<>(Math.min(shardLimit, shard.size()));
        for (PendingHeartbeat heartbeat : shard.values()) {
            String connId = heartbeat.heartbeat().connectionId();
            if (connectionManager != null && connectionManager.getConnection(connId) == null) {
                shard.remove(connId, heartbeat);
                continue;
            }
            if (heartbeat.flushAt() <= now) {
                due.add(heartbeat);
                if (due.size() >= shardLimit) {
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
                    shard.remove(heartbeat.heartbeat().connectionId(), heartbeat);
                }
            } catch (RuntimeException exception) {
                long retryAt = System.currentTimeMillis() + 5_000L;
                for (PendingHeartbeat heartbeat : chunk) {
                    shard.computeIfPresent(
                            heartbeat.heartbeat().connectionId(),
                            (ignored, current) -> current == heartbeat
                                    ? new PendingHeartbeat(current.heartbeat(), retryAt)
                                    : current);
                }
                log.warn("批量刷新在线路由心跳分片失败，将保留待刷项重试: chunkSize={}", chunk.size(), exception);
            }
        }
    }

    private ConcurrentHashMap<String, PendingHeartbeat> shardFor(String connectionId) {
        int idx = Math.floorMod(mixHash(connectionId.hashCode()), SHARD_COUNT);
        return shards.get(idx);
    }

    private static int mixHash(int hash) {
        hash ^= (hash >>> 16);
        hash *= 0x85ebca6b;
        hash ^= (hash >>> 13);
        hash *= 0xc2b2ae35;
        hash ^= (hash >>> 16);
        return hash;
    }

    @PreDestroy
    public void shutdown() {
        flushExecutor.shutdown();
    }

    private record PendingHeartbeat(RouteHeartbeat heartbeat, long flushAt) {
    }
}
