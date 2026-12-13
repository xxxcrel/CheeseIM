package com.cheeseocean.im.postoffice.service;

import com.cheeseocean.im.common.core.concurrent.HashMix;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.store.route.OnlineRouteHeartbeatWriter;
import com.cheeseocean.im.common.core.store.route.RouteHeartbeat;
import com.cheeseocean.im.postoffice.concurrent.ShardedPeriodicBatchBuffer;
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

/**
 * 节点本地路由心跳合并缓冲，委托 {@link ShardedPeriodicBatchBuffer} 执行 4 分片并行批刷与失效连接过滤。
 *
 * @author xxxcrel
 */
@Component
@EnableScheduling
public class RouteHeartbeatBuffer {

    private static final Logger log = CommonLoggers.POSTOFFICE;
    private static final int MAX_REDIS_CHUNK_SIZE = 500;
    private static final int SHARD_COUNT = 4;

    private final long persistIntervalMillis;
    private final ShardedPeriodicBatchBuffer<RouteHeartbeat> buffer;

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
        this.persistIntervalMillis = Math.max(
                30_000L, properties.getRouteHeartbeat().getPersistIntervalMs());
        int flushBatchSize = Math.max(100, properties.getRouteHeartbeat().getFlushBatchSize());
        this.buffer = new ShardedPeriodicBatchBuffer<>(
                "route-heartbeat-flush-",
                SHARD_COUNT,
                MAX_REDIS_CHUNK_SIZE,
                flushBatchSize,
                RouteHeartbeat::connectionId,
                connectionManager == null ? null : connId -> connectionManager.getConnection(connId) == null,
                writer::refreshBatch,
                log,
                "在线路由心跳");
    }

    public void record(UserConnection connection) {
        String deviceId = ConnectionManager.routeDeviceId(connection);
        if (connection == null || connection.getUserID() == null || deviceId == null
                || connection.getConnectionID() == null) {
            return;
        }
        String identity = connection.getConnectionID();
        long jitterWindow = Math.max(1_000L, persistIntervalMillis / 5L);
        long jitterMs = Math.floorMod(HashMix.fmix32(identity.hashCode()), jitterWindow);
        buffer.upsertKeepExistingDueAt(
                identity,
                new RouteHeartbeat(
                        connection.getUserID(),
                        deviceId,
                        connection.getSessionId(),
                        connection.getConnectionID(),
                        connection.getLastActiveTime()),
                System.currentTimeMillis() + persistIntervalMillis + jitterMs);
    }

    public void remove(String connectionId) {
        buffer.remove(connectionId);
    }

    @Scheduled(fixedDelayString = "${cheeseim.postoffice.route-heartbeat.flush-interval-ms:1000}")
    public void flushDue() {
        buffer.flushDueAt(System.currentTimeMillis());
    }

    @PreDestroy
    public void shutdown() {
        buffer.shutdown();
    }
}
