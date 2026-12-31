package com.cheeseocean.im.postbook.service.friend;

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
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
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

    @Test
    void isBlockedBatchShouldReuseLocalAndRedisCachesPreserveDirectionAndBatchPgMisses() {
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

        // Pair 1: 预热 L1 本地缓存 (receiver1 未拉黑 sender1)
        when(blacklistRepository.isBlocked("sender1", "receiver1")).thenReturn(false);
        assertFalse(service.isBlocked("sender1", "receiver1"));

        // Pair 2: 仅存在于远端 Redis 缓存（key 方向必须为 "拉黑方:被拉黑方" = "receiver2:sender2"）
        CacheRegion<Boolean> blacklistRegion = cacheStore.region("business:friend:blocked:", Boolean.class, Duration.ofMinutes(10));
        blacklistRegion.put("receiver2:sender2", Boolean.TRUE);

        // Pair 3 & Pair 4 & reverse Pair 3: 冷缺失，合并单次 findBlockedPairs
        BlacklistRepository.BlockPair pair1 = new BlacklistRepository.BlockPair("sender1", "receiver1");
        BlacklistRepository.BlockPair pair2 = new BlacklistRepository.BlockPair("sender2", "receiver2");
        BlacklistRepository.BlockPair pair3 = new BlacklistRepository.BlockPair("sender3", "receiver3");
        BlacklistRepository.BlockPair reversePair3 = new BlacklistRepository.BlockPair("receiver3", "sender3");
        BlacklistRepository.BlockPair pair4 = new BlacklistRepository.BlockPair("sender4", "receiver4");
        when(blacklistRepository.findBlockedPairs(anyCollection())).thenReturn(Set.of(pair3));

        Map<BlacklistRepository.BlockPair, Boolean> result = service.isBlockedBatch(
                List.of(pair1, pair2, pair3, reversePair3, pair4, pair3));

        assertEquals(5, result.size());
        assertFalse(result.get(pair1));
        assertTrue(result.get(pair2));
        assertTrue(result.get(pair3));
        assertFalse(result.get(reversePair3), "单向拉黑不得反向生效");
        assertFalse(result.get(pair4));

        // 仅对 Redis 未命中的 pair3/reversePair3/pair4 发起 1 次批量 SQL
        verify(blacklistRepository, times(1)).findBlockedPairs(List.of(pair3, reversePair3, pair4));
        // Redis 写回键方向与单查/失效保持一致（blocker:blocked）
        assertEquals(Boolean.TRUE, blacklistRegion.get("receiver3:sender3"));
        assertEquals(Boolean.FALSE, blacklistRegion.get("sender3:receiver3"));
        assertEquals(Boolean.FALSE, blacklistRegion.get("receiver4:sender4"));

        // 二次批查全部命中 L1，零 Redis/PG 回源
        Map<BlacklistRepository.BlockPair, Boolean> second = service.isBlockedBatch(
                List.of(pair1, pair2, pair3, reversePair3, pair4));
        assertEquals(result, second);
        verify(blacklistRepository, times(1)).findBlockedPairs(anyCollection());

        // pair2 命中 Redis 后也已回填 L1，单查直接命中本地缓存
        assertTrue(service.isBlocked("sender2", "receiver2"));
        verify(blacklistRepository, never()).isBlocked("sender2", "receiver2");

        // receiver4 拉黑 sender4 后，批查回填的 L1 与 Redis 负缓存同时失效
        service.blockUser("receiver4", "sender4");
        when(blacklistRepository.findBlockedPairs(List.of(pair4))).thenReturn(Set.of(pair4));
        Map<BlacklistRepository.BlockPair, Boolean> afterBlock = service.isBlockedBatch(List.of(pair4));
        assertTrue(afterBlock.get(pair4));
        verify(blacklistRepository, times(1)).findBlockedPairs(List.of(pair4));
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
