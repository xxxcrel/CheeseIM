package com.cheeseocean.im.postoffice.delivery;

import com.cheeseocean.im.common.core.metrics.ImMetrics;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

/**
 * 进程内原子 claim/commit/abort 在线投递去重状态机（零 Redis 访问、零全局全表扫描）。
 *
 * <p>两类状态生命周期彻底分离：</p>
 * <ul>
 *   <li>{@code inFlight}：仅存放正在写 socket 的条目，永不按容量淘汰；{@code commit}/{@code abort} 即时移除，
 *   碰撞时惰性检查 {@code expiresAtMillis <= now} 覆盖过期孤儿。</li>
 *   <li>{@code deliveredByConn}：按 {@code connectionId} 维护固定容量 O(1) 有界环形队列与哈希索引，
 *   满环时 O(1) 淘汰该连接最老已投递记录，连接关闭时经 {@link #evictConnection(String)} O(1) 即时释放。</li>
 * </ul>
 *
 * @author xxxcrel
 */
@Service
public class LocalDeliveryDedupStore implements DeliveryDedupStore {

    private static final int DEFAULT_PER_CONNECTION_MAX_ENTRIES = 256;
    private static final String WILDCARD_CONNECTION_ID = "*";
    private static final char KEY_SEPARATOR = '\0';

    private final ConcurrentHashMap<String, InFlightEntry> inFlight = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ConnectionDeliveredRing> deliveredByConn = new ConcurrentHashMap<>();
    private final long deliveredTtlMs;
    private final long claimTtlMs;
    private final int perConnectionMaxEntries;
    private final LongSupplier clockMillis;

    @Autowired
    public LocalDeliveryDedupStore(
            @Value("${cheeseim.delivery.dedup.ttl-seconds:600}") long deliveredTtlSeconds,
            @Value("${cheeseim.delivery.dedup.claim-ttl-seconds:30}") long claimTtlSeconds,
            @Value("${cheeseim.delivery.dedup.per-connection-max-entries:" + DEFAULT_PER_CONNECTION_MAX_ENTRIES + "}")
            int perConnectionMaxEntries) {
        this(deliveredTtlSeconds, claimTtlSeconds, perConnectionMaxEntries, System::currentTimeMillis);
    }

    LocalDeliveryDedupStore(
            long deliveredTtlSeconds,
            long claimTtlSeconds,
            int perConnectionMaxEntries,
            LongSupplier clockMillis) {
        this.deliveredTtlMs = Math.max(1L, deliveredTtlSeconds) * 1_000L;
        this.claimTtlMs = Math.max(1L, claimTtlSeconds) * 1_000L;
        this.perConnectionMaxEntries = Math.max(1, perConnectionMaxEntries);
        this.clockMillis = Objects.requireNonNull(clockMillis, "clockMillis");
    }

    @Override
    public Claim claim(String deliveryId, String userId, String connectionId) {
        if (deliveryId == null || userId == null) {
            ImMetrics.dedup("unavailable");
            return Claim.status(ClaimStatus.UNAVAILABLE);
        }
        long now = clockMillis.getAsLong();
        String normalizedConnId = normalizeConnectionId(connectionId);
        String key = buildKey(deliveryId, userId, normalizedConnId);

        ConnectionDeliveredRing existingRing = deliveredByConn.get(normalizedConnId);
        if (existingRing != null && existingRing.containsValid(key, now)) {
            ImMetrics.dedup("delivered");
            return Claim.status(ClaimStatus.DELIVERED);
        }

        AtomicReference<Claim> outcome = new AtomicReference<>();
        inFlight.compute(key, (k, existing) -> {
            ConnectionDeliveredRing currentRing = deliveredByConn.get(normalizedConnId);
            if (currentRing != null && currentRing.containsValid(k, now)) {
                outcome.set(Claim.status(ClaimStatus.DELIVERED));
                return existing != null && existing.expiresAtMillis() > now ? existing : null;
            }
            if (existing != null && existing.expiresAtMillis() > now) {
                outcome.set(Claim.status(ClaimStatus.IN_PROGRESS));
                return existing;
            }
            String token = UUID.randomUUID().toString();
            outcome.set(Claim.acquired(k, token));
            return new InFlightEntry(normalizedConnId, token, now + claimTtlMs, currentRing);
        });

        Claim claim = outcome.get();
        ImMetrics.dedup(claim.status().name().toLowerCase());
        return claim;
    }

    @Override
    public boolean commit(Claim claim) {
        if (claim == null || claim.status() != ClaimStatus.ACQUIRED
                || claim.key() == null || claim.token() == null) {
            return false;
        }
        long now = clockMillis.getAsLong();
        AtomicBoolean committed = new AtomicBoolean(false);
        inFlight.computeIfPresent(claim.key(), (k, existing) -> {
            if (claim.token().equals(existing.token())) {
                // 仅当连接已持有的环未被 evictConnection 摘除时写入 deliveredByConn；
                // 若 claim 时尚未创建环，仅在此时按需创建并写入，避免失败写/断连后残留空环。
                ConnectionDeliveredRing ring = existing.ring();
                if (ring != null) {
                    if (ring.putIfActive(k, now + deliveredTtlMs)) {
                        committed.set(true);
                    }
                } else {
                    ConnectionDeliveredRing activeRing = getOrCreateActiveRing(existing.connectionId());
                    if (activeRing.putIfActive(k, now + deliveredTtlMs)) {
                        committed.set(true);
                    }
                }
                return null;
            }
            return existing;
        });
        return committed.get();
    }

    @Override
    public boolean abort(Claim claim) {
        if (claim == null || claim.status() != ClaimStatus.ACQUIRED
                || claim.key() == null || claim.token() == null) {
            return false;
        }
        AtomicBoolean aborted = new AtomicBoolean(false);
        inFlight.computeIfPresent(claim.key(), (k, existing) -> {
            if (claim.token().equals(existing.token())) {
                aborted.set(true);
                return null;
            }
            return existing;
        });
        return aborted.get();
    }

    @Override
    public void evictConnection(String connectionId) {
        if (connectionId == null || connectionId.isEmpty()) {
            return;
        }
        ConnectionDeliveredRing removed = deliveredByConn.remove(connectionId);
        if (removed != null) {
            removed.markEvicted();
        }
        inFlight.entrySet().removeIf(entry -> connectionId.equals(entry.getValue().connectionId()));
    }

    @Override
    public CompletableFuture<Claim> claimAsync(String deliveryId, String userId, String connectionId) {
        return CompletableFuture.completedFuture(claim(deliveryId, userId, connectionId));
    }

    @Override
    public CompletableFuture<Boolean> commitAsync(Claim claim) {
        return CompletableFuture.completedFuture(commit(claim));
    }

    @Override
    public CompletableFuture<Boolean> abortAsync(Claim claim) {
        return CompletableFuture.completedFuture(abort(claim));
    }

    int inFlightSize() {
        return inFlight.size();
    }

    int deliveredConnectionCount() {
        return deliveredByConn.size();
    }

    int deliveredCount(String connectionId) {
        ConnectionDeliveredRing ring = deliveredByConn.get(normalizeConnectionId(connectionId));
        return ring == null ? 0 : ring.size();
    }

    private ConnectionDeliveredRing getOrCreateActiveRing(String normalizedConnId) {
        while (true) {
            ConnectionDeliveredRing ring = deliveredByConn.computeIfAbsent(
                    normalizedConnId, ignored -> new ConnectionDeliveredRing(perConnectionMaxEntries));
            if (!ring.isEvicted()) {
                return ring;
            }
            deliveredByConn.remove(normalizedConnId, ring);
        }
    }

    private static String normalizeConnectionId(String connectionId) {
        return (connectionId == null || connectionId.isEmpty()) ? WILDCARD_CONNECTION_ID : connectionId;
    }

    private static String buildKey(String deliveryId, String userId, String normalizedConnId) {
        return deliveryId + KEY_SEPARATOR + userId + KEY_SEPARATOR + normalizedConnId;
    }

    private record InFlightEntry(
            String connectionId,
            String token,
            long expiresAtMillis,
            ConnectionDeliveredRing ring) {
    }

    private record DeliveredSlot(String dedupKey, long expiresAtMillis) {
    }

    /**
     * 单连接固定容量 O(1) 有界已投递环形缓冲区 + O(1) 哈希索引。
     *
     * <p>每个连接的操作数低，内部以对象监视器同步即可保证环形槽位与哈希索引严格一致。</p>
     */
    private static final class ConnectionDeliveredRing {

        private final DeliveredSlot[] ring;
        private final Map<String, DeliveredSlot> index;
        private int head;
        private int count;
        private volatile boolean evicted;

        private ConnectionDeliveredRing(int capacity) {
            this.ring = new DeliveredSlot[capacity];
            this.index = new HashMap<>(Math.min(capacity * 2, 512));
        }

        boolean isEvicted() {
            return evicted;
        }

        synchronized void markEvicted() {
            this.evicted = true;
            Arrays.fill(ring, null);
            index.clear();
            head = 0;
            count = 0;
        }

        synchronized boolean containsValid(String dedupKey, long nowMillis) {
            if (evicted) {
                return false;
            }
            DeliveredSlot slot = index.get(dedupKey);
            if (slot == null) {
                return false;
            }
            if (slot.expiresAtMillis() <= nowMillis) {
                index.remove(dedupKey, slot);
                return false;
            }
            return true;
        }

        synchronized boolean putIfActive(String dedupKey, long expiresAtMillis) {
            if (evicted) {
                return false;
            }
            put(dedupKey, expiresAtMillis);
            return true;
        }

        synchronized void put(String dedupKey, long expiresAtMillis) {
            DeliveredSlot fresh = new DeliveredSlot(dedupKey, expiresAtMillis);
            if (count < ring.length) {
                int writeIdx = (head + count) % ring.length;
                ring[writeIdx] = fresh;
                count++;
            } else {
                DeliveredSlot evictedSlot = ring[head];
                if (evictedSlot != null) {
                    // 仅当哈希索引仍指向该最老槽位时移除，避免误删同键较新覆写记录。
                    index.remove(evictedSlot.dedupKey(), evictedSlot);
                }
                ring[head] = fresh;
                head = (head + 1) % ring.length;
            }
            index.put(dedupKey, fresh);
        }

        synchronized int size() {
            return index.size();
        }
    }
}
