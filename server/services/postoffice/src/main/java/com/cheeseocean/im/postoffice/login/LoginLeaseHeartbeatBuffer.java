package com.cheeseocean.im.postoffice.login;

import com.cheeseocean.im.common.core.concurrent.HashMix;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.store.login.LoginLeaseRenewal;
import com.cheeseocean.im.common.core.store.login.LoginLeaseStore;
import com.cheeseocean.im.postoffice.concurrent.ShardedPeriodicBatchBuffer;
import com.cheeseocean.im.postoffice.config.ServerProperties;
import com.cheeseocean.im.postoffice.connection.ConnectionManager;
import com.cheeseocean.im.postoffice.connection.UserConnection;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 合并客户端心跳产生的全局登录 lease 续租，委托 {@link ShardedPeriodicBatchBuffer} 执行 4 分片并行批刷。
 *
 * <p>续租返回 FENCED/MISSING 时立即精确关闭本地旧连接，使 Redis 逻辑 fencing 收敛到物理 channel。</p>
 *
 * @author xxxcrel
 */
@Component
public class LoginLeaseHeartbeatBuffer {

    private static final Logger log = CommonLoggers.POSTOFFICE;
    private static final int MAX_REDIS_CHUNK_SIZE = 500;
    private static final int SHARD_COUNT = 4;

    private final LoginLeaseStore store;
    private final ConnectionManager connectionManager;
    private final boolean enforce;
    private final long renewIntervalMs;
    private final ShardedPeriodicBatchBuffer<LoginLeaseRenewal> buffer;
    private final AtomicLong nextFullRenewAt;

    public LoginLeaseHeartbeatBuffer(
            ObjectProvider<LoginLeaseStore> storeProvider,
            ConnectionManager connectionManager,
            ServerProperties properties) {
        this.store = storeProvider.getIfAvailable();
        this.connectionManager = connectionManager;
        this.enforce = properties.getLoginLease().isEnforce();
        this.renewIntervalMs = Math.max(10_000L, properties.getLoginLease().getRenewIntervalMs());
        int batchSize = Math.max(100, properties.getLoginLease().getRenewBatchSize());
        this.buffer = new ShardedPeriodicBatchBuffer<>(
                "login-lease-renew-",
                SHARD_COUNT,
                MAX_REDIS_CHUNK_SIZE,
                batchSize,
                LoginLeaseRenewal::connectionId,
                null,
                this::renewChunk,
                log,
                "登录 lease 续租");
        this.nextFullRenewAt = new AtomicLong(System.currentTimeMillis() + renewIntervalMs);
        if (enforce && store == null) {
            throw new IllegalStateException("login lease enforce requires Redis LoginLeaseStore");
        }
        if (enforce && properties.getLoginLease().getTtlMs() < renewIntervalMs * 2) {
            throw new IllegalStateException("login lease ttl must be at least twice renew interval");
        }
    }

    public void record(UserConnection connection) {
        if (!enforce || connection == null || connection.getLoginLeaseGeneration() == null
                || connection.getConnectionID() == null || connection.getUserID() == null) {
            return;
        }
        LoginLeaseRenewal renewal = new LoginLeaseRenewal(
                Objects.toString(connection.getTenantId(), "default"),
                connection.getUserID(),
                connection.getConnectionID(),
                connection.getLoginLeaseGeneration());
        long jitterWindow = Math.max(1_000L, renewIntervalMs * 15L / 100L);
        long jitterOffset = Math.floorMod(HashMix.fmix32(connection.getConnectionID().hashCode()), jitterWindow);
        long firstRenewDelay = Math.max(1_000L, renewIntervalMs - jitterOffset);
        buffer.upsertKeepExistingDueAt(
                connection.getConnectionID(),
                renewal,
                System.currentTimeMillis() + firstRenewDelay);
    }

    @Scheduled(fixedDelayString = "${cheeseim.postoffice.login-lease.flush-interval-ms:1000}")
    public void renewDue() {
        renewDueAt(System.currentTimeMillis());
    }

    void renewDueAt(long now) {
        if (!enforce) {
            return;
        }
        stageFullRenewalIfDue(now);
        buffer.flushDueAt(now);
    }

    private void renewChunk(List<LoginLeaseRenewal> chunk) {
        Set<String> fenced = store.renewBatch(chunk);
        for (String connectionId : fenced) {
            UserConnection connection = connectionManager.getConnection(connectionId);
            if (connection != null) {
                connectionManager.kickConnectionById(
                        connectionId,
                        connection.getLoginLeaseGeneration(),
                        "登录租约已被新连接替换");
            }
        }
    }

    /**
     * 周期主动扫描本地已认证连接并排入续租队列，保证静默连接仍受 lease fencing 约束。
     */
    void stageFullRenewalIfDue(long now) {
        long expected = nextFullRenewAt.get();
        if (now < expected || !nextFullRenewAt.compareAndSet(expected, now + renewIntervalMs)) {
            return;
        }
        long spreadWindowMs = Math.max(1_000L, renewIntervalMs / 2L);
        for (UserConnection connection : connectionManager.snapshotConnections()) {
            if (connection.isAuthenticated() && connection.getLoginLeaseGeneration() != null
                    && connection.getConnectionID() != null && connection.getUserID() != null) {
                LoginLeaseRenewal renewal = new LoginLeaseRenewal(
                        Objects.toString(connection.getTenantId(), "default"),
                        connection.getUserID(),
                        connection.getConnectionID(),
                        connection.getLoginLeaseGeneration());
                long jitterMs = Math.floorMod(HashMix.fmix32(connection.getConnectionID().hashCode()), spreadWindowMs);
                buffer.upsertEarlierDueAt(connection.getConnectionID(), renewal, now + jitterMs);
            }
        }
    }

    int pendingCount() {
        return buffer.pendingCount();
    }

    int countDueAt(long timestampMs) {
        return buffer.countDueAt(timestampMs);
    }

    @PreDestroy
    public void shutdown() {
        buffer.shutdown();
    }
}
