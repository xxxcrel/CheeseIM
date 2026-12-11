package com.cheeseocean.im.business.service.friend;

import com.cheeseocean.im.common.core.business.repository.BlacklistRepository;
import com.cheeseocean.im.common.core.business.repository.FriendRequestRepository;
import com.cheeseocean.im.common.core.business.repository.FriendshipRepository;
import com.cheeseocean.im.common.core.business.transaction.PersistenceTransactionExecutor;
import com.cheeseocean.im.common.core.cache.CacheRegion;
import com.cheeseocean.im.common.core.cache.CacheStore;
import com.cheeseocean.im.common.core.cache.PostCommitCacheInvalidator;
import com.fasterxml.jackson.databind.JavaType;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 验证黑名单热路径的 L1 + 远端负缓存命中及拉黑/解除拉黑双向键精确失效。
 *
 * @author xxxcrel
 */
class FriendBlacklistCacheTest {

    @Test
    void shouldNegativeCacheNotBlockedAndInvalidateOnBlockAndUnblock() {
        BlacklistRepository blacklistRepository = mock(BlacklistRepository.class);
        FriendRealtimeNotifier notifier = mock(FriendRealtimeNotifier.class);
        InMemoryCacheStore cacheStore = new InMemoryCacheStore();
        FriendRelationServiceImpl service = new FriendRelationServiceImpl(
                mock(FriendshipRepository.class),
                mock(FriendRequestRepository.class),
                blacklistRepository,
                notifier,
                mock(PersistenceTransactionExecutor.class),
                cacheStore,
                PostCommitCacheInvalidator.manual(),
                5_000L,
                10_000);

        when(blacklistRepository.isBlocked("senderA", "receiverB")).thenReturn(false);

        assertFalse(service.isBlocked("senderA", "receiverB"));
        assertFalse(service.isBlocked("senderA", "receiverB"));
        verify(blacklistRepository, times(1)).isBlocked("senderA", "receiverB");

        // receiverB 拉黑 senderA 后，立刻失效本地与远端缓存，下次查询命中新状态。
        when(blacklistRepository.isBlocked("senderA", "receiverB")).thenReturn(true);
        service.blockUser("receiverB", "senderA");

        assertTrue(service.isBlocked("senderA", "receiverB"));
        assertTrue(service.isBlocked("senderA", "receiverB"));
        verify(blacklistRepository, times(2)).isBlocked("senderA", "receiverB");

        // receiverB 解除拉黑 senderA 后再次失效缓存。
        when(blacklistRepository.isBlocked("senderA", "receiverB")).thenReturn(false);
        service.unblockUser("receiverB", "senderA");

        assertFalse(service.isBlocked("senderA", "receiverB"));
        verify(blacklistRepository, times(3)).isBlocked("senderA", "receiverB");
    }

    private static final class InMemoryCacheStore implements CacheStore {
        private final Map<String, InMemoryRegion<?>> regions = new ConcurrentHashMap<>();

        @Override
        @SuppressWarnings("unchecked")
        public <T> CacheRegion<T> region(String keyPrefix, JavaType valueType, Duration ttl) {
            return (CacheRegion<T>) regions.computeIfAbsent(keyPrefix, InMemoryRegion::new);
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> CacheRegion<T> region(String keyPrefix, Class<T> valueType, Duration ttl) {
            return (CacheRegion<T>) regions.computeIfAbsent(keyPrefix, InMemoryRegion::new);
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> CacheRegion<List<T>> listRegion(String keyPrefix, Class<T> elementType, Duration ttl) {
            return (CacheRegion<List<T>>) regions.computeIfAbsent(keyPrefix, InMemoryRegion::new);
        }
    }

    private static final class InMemoryRegion<T> implements CacheRegion<T> {
        private final String name;
        private final Map<String, T> entries = new ConcurrentHashMap<>();

        InMemoryRegion(String name) {
            this.name = name;
        }

        @Override
        public T get(String key) {
            return entries.get(key);
        }

        @Override
        public Map<String, T> getAll(Collection<String> keys) {
            Map<String, T> result = new LinkedHashMap<>();
            for (String key : keys) {
                if (entries.containsKey(key)) {
                    result.put(key, entries.get(key));
                }
            }
            return result;
        }

        @Override
        public T getOrLoad(String key, Supplier<T> loader) {
            T cached = entries.get(key);
            if (cached != null) {
                return cached;
            }
            T loaded = loader.get();
            if (loaded != null) {
                entries.put(key, loaded);
            }
            return loaded;
        }

        @Override
        public void put(String key, T value) {
            entries.put(key, value);
        }

        @Override
        public void put(String key, T value, Duration ttl) {
            entries.put(key, value);
        }

        @Override
        public void putAll(Map<String, T> values) {
            entries.putAll(values);
        }

        @Override
        public void evict(String key) {
            entries.remove(key);
        }

        @Override
        public void evictAll(Collection<String> keys) {
            keys.forEach(entries::remove);
        }

        @Override
        public String name() {
            return name;
        }
    }
}
