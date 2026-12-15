package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.core.store.lock.DistributedLeaseLock;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * @author xxxcrel
 */
class JdbcStorageRetentionSchedulerTest {

    @Test
    void shouldSkipCleanupWhenDistributedLeaseLockIsContended() {
        AtomicInteger cleanupCalls = new AtomicInteger();
        JdbcStorageRetentionCleaner cleaner = new JdbcStorageRetentionCleaner(null, null, null) {
            @Override
            public CleanupSummary cleanWithinBudget(
                    long nowMillis, long versionLogRetentionMillis, int batchSize, long maxDurationMillis) {
                cleanupCalls.incrementAndGet();
                return new CleanupSummary(1, 1, 1);
            }
        };
        DistributedLeaseLock busyLock = new DistributedLeaseLock() {
            @Override
            public Optional<String> tryAcquire(String lockKey, long leaseMillis) {
                return Optional.empty();
            }

            @Override
            public void release(String lockKey, String ownerToken) {
                throw new AssertionError("release should not be called when lock is not acquired");
            }
        };
        JdbcStorageRetentionScheduler scheduler = new JdbcStorageRetentionScheduler(
                cleaner, null, busyLock, true, 60_000L, 500, 5_000L, 30L * 86_400_000L);

        JdbcStorageRetentionCleaner.CleanupSummary summary = scheduler.runCycleSafely();

        assertEquals(0, summary.totalDeleted());
        assertEquals(0, cleanupCalls.get());
    }

    @Test
    void shouldAcquireAndReleaseDistributedLeaseLockAroundCleanup() {
        AtomicReference<String> releasedToken = new AtomicReference<>();
        JdbcStorageRetentionCleaner cleaner = new JdbcStorageRetentionCleaner(null, null, null) {
            @Override
            public CleanupSummary cleanWithinBudget(
                    long nowMillis, long versionLogRetentionMillis, int batchSize, long maxDurationMillis) {
                return new CleanupSummary(2, 3, 4);
            }
        };
        DistributedLeaseLock leaseLock = new DistributedLeaseLock() {
            @Override
            public Optional<String> tryAcquire(String lockKey, long leaseMillis) {
                return Optional.of("owner-token-1");
            }

            @Override
            public void release(String lockKey, String ownerToken) {
                releasedToken.set(ownerToken);
            }
        };
        JdbcStorageRetentionScheduler scheduler = new JdbcStorageRetentionScheduler(
                cleaner, null, leaseLock, true, 60_000L, 500, 5_000L, 30L * 86_400_000L);

        JdbcStorageRetentionCleaner.CleanupSummary summary = scheduler.runCycleSafely();

        assertEquals(9, summary.totalDeleted());
        assertEquals("owner-token-1", releasedToken.get());
    }

    @Test
    void shouldCleanHistoryMappingsIndependentlyWhenBusinessLockIsContended() {
        AtomicReference<String> releasedHistoryLock = new AtomicReference<>();
        JdbcStorageRetentionCleaner cleaner = new JdbcStorageRetentionCleaner(null, null, null) {
            @Override
            public boolean hasHistoryRepository() {
                return true;
            }

            @Override
            public int cleanHistoryMappingsWithinBudget(long nowMillis, int batchSize, long maxDurationMillis) {
                return 42;
            }
        };
        DistributedLeaseLock lock = new DistributedLeaseLock() {
            @Override
            public Optional<String> tryAcquire(String lockKey, long leaseMillis) {
                if ("cheese_im:lock:jdbc_history_retention".equals(lockKey)) {
                    return Optional.of("hist-owner");
                }
                return Optional.empty();
            }

            @Override
            public void release(String lockKey, String ownerToken) {
                releasedHistoryLock.set(lockKey + ":" + ownerToken);
            }
        };
        JdbcStorageRetentionScheduler scheduler = new JdbcStorageRetentionScheduler(
                cleaner, null, lock, true, 60_000L, 500, 5_000L, 30L * 86_400_000L);

        JdbcStorageRetentionCleaner.CleanupSummary summary = scheduler.runCycleSafely();

        assertEquals(42, summary.deletedMappings());
        assertEquals(42, summary.totalDeleted());
        assertEquals("cheese_im:lock:jdbc_history_retention:hist-owner", releasedHistoryLock.get());
    }
}
