package com.cheeseocean.im.postbook.service.group;

import com.cheeseocean.im.common.core.cache.BoundedLocalCache;
import com.cheeseocean.im.common.core.cache.CacheRegion;
import com.cheeseocean.im.common.core.cache.CacheStore;
import com.cheeseocean.im.common.core.cache.PostCommitCacheInvalidator;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Iterator;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * 群权限元数据缓存边界。
 *
 * <p>采用短 TTL 进程内 L1 + Redis L2（30s）+ 进程内 single-flight 合并回源：
 * 成员 mutation 精确失效 L1 与 L2；发送者权限缓存 key 包含成员版本，
 * 因而无需扫描删除上一版本的所有发送者 key。</p>
 *
 * @author xxxcrel
 */
@Component
public class GroupPermissionMetadataCache {

    private static final Duration L2_TTL = Duration.ofSeconds(30);
    private static final long L1_TTL_MS = 3_000L;
    private static final int L1_MAX_ENTRIES = 50_000;

    private final CacheRegion<GroupPermissionMetadataSnapshot> region;
    private final PostCommitCacheInvalidator cacheInvalidator;
    private final BoundedLocalCache<String, GroupPermissionMetadataSnapshot> localCache =
            new BoundedLocalCache<>(L1_MAX_ENTRIES);
    private final ConcurrentHashMap<String, CompletableFuture<GroupPermissionMetadataSnapshot>> inFlight =
            new ConcurrentHashMap<>();

    @Autowired
    public GroupPermissionMetadataCache(CacheStore cacheStore, PostCommitCacheInvalidator cacheInvalidator) {
        this.region = cacheStore.region(
                "group:send-metadata:v1:",
                GroupPermissionMetadataSnapshot.class,
                L2_TTL);
        this.cacheInvalidator = Objects.requireNonNull(cacheInvalidator, "cacheInvalidator");
    }

    public GroupPermissionMetadataCache(CacheStore cacheStore) {
        this(cacheStore, PostCommitCacheInvalidator.manual());
    }

    public GroupPermissionMetadataSnapshot getOrLoad(
            String groupId,
            Supplier<GroupPermissionMetadataSnapshot> loader) {
        if (groupId == null || groupId.isBlank()) {
            return region.getOrLoad(groupId, loader);
        }
        long now = System.currentTimeMillis();
        GroupPermissionMetadataSnapshot cached = localCache.getIfPresent(groupId, now);
        if (cached != null) {
            return cached;
        }
        CompletableFuture<GroupPermissionMetadataSnapshot> created = new CompletableFuture<>();
        CompletableFuture<GroupPermissionMetadataSnapshot> existing = inFlight.putIfAbsent(groupId, created);
        if (existing != null) {
            try {
                return existing.join();
            } catch (CompletionException exception) {
                if (exception.getCause() instanceof RuntimeException runtime) {
                    throw runtime;
                }
                throw exception;
            }
        }
        try {
            GroupPermissionMetadataSnapshot snapshot = region.getOrLoad(groupId, loader);
            if (snapshot != null) {
                putLocal(groupId, snapshot, System.currentTimeMillis());
            }
            created.complete(snapshot);
            return snapshot;
        } catch (Throwable throwable) {
            created.completeExceptionally(throwable);
            throw throwable;
        } finally {
            inFlight.remove(groupId, created);
        }
    }

    public void evict(String groupId) {
        localCache.invalidate(groupId);
        cacheInvalidator.evict(region, groupId);
    }

    private void putLocal(String groupId, GroupPermissionMetadataSnapshot snapshot, long now) {
        long jitterMs = ThreadLocalRandom.current().nextLong(L1_TTL_MS / 5L + 1L);
        localCache.put(groupId, snapshot, L1_TTL_MS + jitterMs, now);
    }
}
