package com.cheeseocean.im.postoffice.login;

import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.store.login.LoginLeaseRenewal;
import com.cheeseocean.im.common.core.store.login.LoginLeaseStore;
import com.cheeseocean.im.postoffice.config.ServerProperties;
import com.cheeseocean.im.postoffice.connection.ConnectionManager;
import com.cheeseocean.im.postoffice.connection.UserConnection;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 合并客户端心跳产生的全局登录 lease 续租。
 *
 * <p>按连接 ID 哈希拆分为多分片并行批刷，避免 10 万连接单机场景下全表串行扫描与 Redis 抖动引发续租滞后；
 * 续租返回 FENCED/MISSING 时立即精确关闭本地旧连接，使 Redis 逻辑 fencing 收敛到物理 channel。</p>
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
    private final int batchSize;
    private final List<ConcurrentHashMap<String, PendingRenewal>> shards;
    private final ExecutorService renewExecutor;
    private final AtomicLong nextFullRenewAt;

    public LoginLeaseHeartbeatBuffer(
            ObjectProvider<LoginLeaseStore> storeProvider,
            ConnectionManager connectionManager,
            ServerProperties properties) {
        this.store = storeProvider.getIfAvailable();
        this.connectionManager = connectionManager;
        this.enforce = properties.getLoginLease().isEnforce();
        this.renewIntervalMs = Math.max(10_000L, properties.getLoginLease().getRenewIntervalMs());
        this.batchSize = Math.max(100, properties.getLoginLease().getRenewBatchSize());
        this.shards = new ArrayList<>(SHARD_COUNT);
        for (int i = 0; i < SHARD_COUNT; i++) {
            this.shards.add(new ConcurrentHashMap<>());
        }
        AtomicInteger threadIndex = new AtomicInteger(1);
        this.renewExecutor = Executors.newFixedThreadPool(SHARD_COUNT, r -> {
            Thread t = new Thread(r, "login-lease-renew-" + threadIndex.getAndIncrement());
            t.setDaemon(true);
            return t;
        });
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
        long jitterOffset = Math.floorMod(mixHash(connection.getConnectionID().hashCode()), jitterWindow);
        long firstRenewDelay = Math.max(1_000L, renewIntervalMs - jitterOffset);
        shardFor(connection.getConnectionID()).compute(connection.getConnectionID(), (ignored, current) -> new PendingRenewal(
                renewal,
                current == null ? System.currentTimeMillis() + firstRenewDelay : current.renewAt()));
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
        int perShardLimit = Math.max(1, (batchSize + SHARD_COUNT - 1) / SHARD_COUNT);
        List<CompletableFuture<Void>> futures = new ArrayList<>(SHARD_COUNT);
        for (ConcurrentHashMap<String, PendingRenewal> shard : shards) {
            if (shard.isEmpty()) {
                continue;
            }
            futures.add(CompletableFuture.runAsync(() -> renewShard(shard, now, perShardLimit), renewExecutor));
        }
        if (!futures.isEmpty()) {
            CompletableFuture.allOf(futures.toArray(new CompletableFuture<?>[0])).join();
        }
    }

    private void renewShard(ConcurrentHashMap<String, PendingRenewal> shard, long now, int shardLimit) {
        List<PendingRenewal> due = new ArrayList<>(Math.min(shardLimit, shard.size()));
        for (PendingRenewal item : shard.values()) {
            if (item.renewAt() <= now) {
                due.add(item);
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
            List<PendingRenewal> chunk = due.subList(start, end);
            try {
                Set<String> fenced = store.renewBatch(chunk.stream().map(PendingRenewal::renewal).toList());
                for (PendingRenewal item : chunk) {
                    shard.remove(item.renewal().connectionId(), item);
                }
                for (String connectionId : fenced) {
                    UserConnection connection = connectionManager.getConnection(connectionId);
                    if (connection != null) {
                        connectionManager.kickConnectionById(
                                connectionId,
                                connection.getLoginLeaseGeneration(),
                                "登录租约已被新连接替换");
                    }
                }
            } catch (RuntimeException exception) {
                long retryAt = System.currentTimeMillis() + 5_000L;
                for (PendingRenewal item : chunk) {
                    shard.computeIfPresent(item.renewal().connectionId(),
                            (ignored, current) -> current == item
                                    ? new PendingRenewal(current.renewal(), retryAt)
                                    : current);
                }
                log.warn("批量续租登录 lease 分片失败，保留待刷项重试: chunkSize={}", chunk.size(), exception);
            }
        }
    }

    /**
     * 周期主动扫描本地已认证连接并排入续租队列，保证静默连接仍受 lease fencing 约束。
     * 按 {@code connectionId} 哈希将续租时刻分散到 {@code [now, now + renewIntervalMs/2)} 抖动窗口，
     * 平滑批刷负载并在 {@code ttlMs >= 2 * renewIntervalMs} 安全窗口内完成续租。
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
                long jitterMs = Math.floorMod(mixHash(connection.getConnectionID().hashCode()), spreadWindowMs);
                long targetRenewAt = now + jitterMs;
                shardFor(connection.getConnectionID()).compute(connection.getConnectionID(), (ignored, current) ->
                        current == null
                                ? new PendingRenewal(renewal, targetRenewAt)
                                : new PendingRenewal(renewal, Math.min(current.renewAt(), targetRenewAt)));
            }
        }
    }

    private ConcurrentHashMap<String, PendingRenewal> shardFor(String connectionId) {
        int idx = Math.floorMod(mixHash(connectionId.hashCode()), SHARD_COUNT);
        return shards.get(idx);
    }

    /** Murmur3 fmix32 哈希雪崩混合，防止顺序或同前缀 connectionId 在抖动窗口内扎堆。 */
    private static int mixHash(int hash) {
        hash ^= (hash >>> 16);
        hash *= 0x85ebca6b;
        hash ^= (hash >>> 13);
        hash *= 0xc2b2ae35;
        hash ^= (hash >>> 16);
        return hash;
    }

    int pendingCount() {
        int total = 0;
        for (ConcurrentHashMap<String, PendingRenewal> shard : shards) {
            total += shard.size();
        }
        return total;
    }

    int countDueAt(long timestampMs) {
        int count = 0;
        for (ConcurrentHashMap<String, PendingRenewal> shard : shards) {
            for (PendingRenewal item : shard.values()) {
                if (item.renewAt() <= timestampMs) {
                    count++;
                }
            }
        }
        return count;
    }

    @PreDestroy
    public void shutdown() {
        renewExecutor.shutdown();
    }

    private record PendingRenewal(LoginLeaseRenewal renewal, long renewAt) {
    }
}
