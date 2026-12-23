package com.cheeseocean.im.postbook.service.friend;

import com.cheeseocean.im.common.api.business.domain.Friendship;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.core.business.repository.BlacklistRepository;
import com.cheeseocean.im.common.core.business.repository.FriendRequestRepository;
import com.cheeseocean.im.common.core.business.repository.FriendshipRepository;
import com.cheeseocean.im.common.core.cache.CacheRegion;
import com.cheeseocean.im.common.core.cache.CacheStore;
import com.cheeseocean.im.common.core.cache.PostCommitCacheInvalidator;
import com.fasterxml.jackson.databind.JavaType;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 好友关系服务业务拒绝枚举契约测试。
 *
 * @author xxxcrel
 */
class FriendRelationServiceImplTest {

    @Test
    void businessRejectionsShouldThrowTypedBusinessExceptionWithoutRelyingOnText() {
        FriendshipRepository friendshipRepo = mock(FriendshipRepository.class);
        FriendRequestRepository requestRepo = mock(FriendRequestRepository.class);
        BlacklistRepository blacklistRepo = mock(BlacklistRepository.class);
        FriendRealtimeNotifier notifier = mock(FriendRealtimeNotifier.class);

        FriendRelationServiceImpl service = new FriendRelationServiceImpl(
                friendshipRepo, requestRepo, blacklistRepo, notifier, Runnable::run,
                new NoopCacheStore(), PostCommitCacheInvalidator.manual(), 0L, 100);

        BusinessException selfAdd = assertThrows(BusinessException.class,
                () -> service.sendFriendRequest("u1", "u1", "hi"));
        assertEquals(ErrorCode.INVALID_PARAM, selfAdd.getErrorCode());

        when(friendshipRepo.find("u1", "u2")).thenReturn(new Friendship());
        BusinessException alreadyFriends = assertThrows(BusinessException.class,
                () -> service.sendFriendRequest("u1", "u2", "hi"));
        assertEquals(ErrorCode.INVALID_PARAM, alreadyFriends.getErrorCode());

        when(requestRepo.find("u2", "u1")).thenReturn(null);
        BusinessException missingAccept = assertThrows(BusinessException.class,
                () -> service.acceptFriendRequest("u1", "u2"));
        assertEquals(ErrorCode.INVALID_PARAM, missingAccept.getErrorCode());

        BusinessException selfBlock = assertThrows(BusinessException.class,
                () -> service.blockUser("u1", "u1"));
        assertEquals(ErrorCode.INVALID_PARAM, selfBlock.getErrorCode());
    }

    private static final class NoopCacheStore implements CacheStore {
        private final Map<String, Map<String, Object>> store = new ConcurrentHashMap<>();

        @Override
        public <T> CacheRegion<T> region(String keyPrefix, JavaType valueType, Duration ttl) {
            return region(keyPrefix);
        }

        @Override
        public <T> CacheRegion<T> region(String keyPrefix, Class<T> valueType, Duration ttl) {
            return region(keyPrefix);
        }

        @Override
        public <E> CacheRegion<List<E>> listRegion(String keyPrefix, Class<E> elementType, Duration ttl) {
            return region(keyPrefix);
        }

        private <T> CacheRegion<T> region(String prefix) {
            Map<String, Object> backing = store.computeIfAbsent(prefix, ignored -> new ConcurrentHashMap<>());
            return new CacheRegion<>() {
                @Override
                public String name() {
                    return prefix;
                }

                @Override
                @SuppressWarnings("unchecked")
                public T get(String key) {
                    return (T) backing.get(key);
                }

                @Override
                @SuppressWarnings("unchecked")
                public T getOrLoad(String key, Supplier<T> loader) {
                    return loader.get();
                }

                @Override
                public Map<String, T> getAll(Collection<String> keys) {
                    return Map.of();
                }

                @Override
                public void put(String key, T value) {
                }

                @Override
                public void put(String key, T value, Duration ttl) {
                }

                @Override
                public void putAll(Map<String, T> values) {
                }

                @Override
                public void evict(String key) {
                }

                @Override
                public void evictAll(Collection<String> keys) {
                }
            };
        }
    }
}
