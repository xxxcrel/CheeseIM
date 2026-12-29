package com.cheeseocean.im.postoffice.delivery;

import com.cheeseocean.im.common.core.metrics.ImMetrics;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.Iterator;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

/**
 * 进程内有界原子 claim/commit/abort 在线投递去重状态机（零 Redis 访问）。
 *
 * <p>{@code connectionId} 为单连接 UUID，仅存活于本网关 JVM 进程生命周期内。
 * 采用进程内有界并发状态表维护 {@code IN_PROGRESS -> DELIVERED} 原子转换，通过惰性过期与
 * 单飞超限分批淘汰避免无界增长。</p>
 *
 * @author xxxcrel
 */
@Service
public class LocalDeliveryDedupStore implements DeliveryDedupStore {

    private static final int DEFAULT_MAX_ENTRIES = 200_000;
    private static final int EVICTION_FRACTION_DIVISOR = 5;
    private static final long PERIODIC_SWEEP_INTERVAL_OPS = 4_096L;

    private final ConcurrentHashMap<String, Entry> store = new ConcurrentHashMap<>();
    private final AtomicBoolean evicting = new AtomicBoolean(false);
    private final AtomicLong opCounter = new AtomicLong(0L);
    private final long deliveredTtlMs;
    private final long claimTtlMs;
    private final int maxEntries;
    private final LongSupplier clockMillis;

    @Autowired
    public LocalDeliveryDedupStore(
            @Value("${cheeseim.delivery.dedup.ttl-seconds:600}") long deliveredTtlSeconds,
            @Value("${cheeseim.delivery.dedup.claim-ttl-seconds:30}") long claimTtlSeconds,
            @Value("${cheeseim.delivery.dedup.max-entries:" + DEFAULT_MAX_ENTRIES + "}") int maxEntries) {
        this(deliveredTtlSeconds, claimTtlSeconds, maxEntries, System::currentTimeMillis);
    }

    LocalDeliveryDedupStore(
            long deliveredTtlSeconds,
            long claimTtlSeconds,
            int maxEntries,
            LongSupplier clockMillis) {
        this.deliveredTtlMs = Math.max(1L, deliveredTtlSeconds) * 1_000L;
        this.claimTtlMs = Math.max(1L, claimTtlSeconds) * 1_000L;
        this.maxEntries = Math.max(1, maxEntries);
        this.clockMillis = Objects.requireNonNull(clockMillis, "clockMillis");
    }

    @Override
    public Claim claim(String deliveryId, String userId, String connectionId) {
        if (deliveryId == null || userId == null) {
            ImMetrics.dedup("unavailable");
            return Claim.status(ClaimStatus.UNAVAILABLE);
        }
        long now = clockMillis.getAsLong();
        evictIfNeeded(now);

        String key = buildKey(deliveryId, userId, connectionId);
        AtomicReference<Claim> outcome = new AtomicReference<>();
        store.compute(key, (k, existing) -> {
            if (existing == null || existing.expiresAtMillis() <= now) {
                String token = UUID.randomUUID().toString();
                outcome.set(Claim.acquired(k, token));
                return new Entry(ClaimStatus.IN_PROGRESS, token, now + claimTtlMs);
            }
            if (existing.status() == ClaimStatus.DELIVERED) {
                outcome.set(Claim.status(ClaimStatus.DELIVERED));
                return existing;
            }
            outcome.set(Claim.status(ClaimStatus.IN_PROGRESS));
            return existing;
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
        store.computeIfPresent(claim.key(), (k, existing) -> {
            if (existing.status() == ClaimStatus.IN_PROGRESS
                    && claim.token().equals(existing.token())) {
                committed.set(true);
                return new Entry(ClaimStatus.DELIVERED, null, now + deliveredTtlMs);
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
        store.computeIfPresent(claim.key(), (k, existing) -> {
            if (existing.status() == ClaimStatus.IN_PROGRESS
                    && claim.token().equals(existing.token())) {
                aborted.set(true);
                return null;
            }
            return existing;
        });
        return aborted.get();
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

    int size() {
        return store.size();
    }

    private static String buildKey(String deliveryId, String userId, String connectionId) {
        return deliveryId + "\0" + userId + "\0" + (connectionId == null ? "*" : connectionId);
    }

    private void evictIfNeeded(long nowMillis) {
        long ops = opCounter.incrementAndGet();
        boolean nearCapacity = store.size() >= maxEntries;
        boolean periodicSweepDue = (ops & (PERIODIC_SWEEP_INTERVAL_OPS - 1L)) == 0L && !store.isEmpty();
        if ((!nearCapacity && !periodicSweepDue) || !evicting.compareAndSet(false, true)) {
            return;
        }
        try {
            store.entrySet().removeIf(entry -> entry.getValue().expiresAtMillis() <= nowMillis);
            if (store.size() >= maxEntries) {
                int targetRemove = Math.max(1, maxEntries / EVICTION_FRACTION_DIVISOR);
                int removed = removeUpTo(ClaimStatus.DELIVERED, targetRemove);
                if (removed < targetRemove && store.size() >= maxEntries) {
                    removeUpTo(null, targetRemove - removed);
                }
            }
        } finally {
            evicting.set(false);
        }
    }

    private int removeUpTo(ClaimStatus preferredStatus, int limit) {
        int removed = 0;
        Iterator<Map.Entry<String, Entry>> iterator = store.entrySet().iterator();
        while (iterator.hasNext() && removed < limit) {
            Map.Entry<String, Entry> entry = iterator.next();
            if (preferredStatus == null || entry.getValue().status() == preferredStatus) {
                if (store.remove(entry.getKey(), entry.getValue())) {
                    removed++;
                }
            }
        }
        return removed;
    }

    private record Entry(ClaimStatus status, String token, long expiresAtMillis) {
    }
}
