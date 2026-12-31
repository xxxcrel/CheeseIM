package com.cheeseocean.im.postbook.service.user;

import com.cheeseocean.im.common.api.business.domain.User;
import com.cheeseocean.im.common.api.dto.user.RegisterUserRequest;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.enums.ReceiveOption;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.core.business.repository.UserRepository;
import com.cheeseocean.im.common.core.cache.CacheRegion;
import com.cheeseocean.im.common.core.cache.CacheStore;
import com.cheeseocean.im.common.core.cache.PostCommitCacheInvalidator;
import com.fasterxml.jackson.databind.JavaType;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * @author xxxcrel
 */
class UserInfoServiceImplTest {

    @Test
    void updateReceiveOptionsShouldPersistAndEvictUserAndReceiveOptionCaches() {
        UserRepository repo = mock(UserRepository.class);
        InMemoryCacheStore cacheStore = new InMemoryCacheStore();
        UserInfoServiceImpl service = new UserInfoServiceImpl(repo, cacheStore, PostCommitCacheInvalidator.manual());

        User existing = new User();
        existing.setUserId("u100");
        existing.setNickname("Alice");
        existing.setReceiveOpt(ReceiveOption.RECEIVE.getCode());

        when(repo.findById("u100")).thenReturn(Optional.of(existing));
        when(repo.exists("u100")).thenReturn(true);
        when(repo.getGlobalReceiveOption("u100"))
                .thenReturn(ReceiveOption.RECEIVE.getCode())
                .thenReturn(ReceiveOption.DO_NOT_DISTURB.getCode());

        // 预热 userInfo 与 userReceiveOpt 两份缓存
        assertEquals(0, service.getReceiveOptions("u100"));
        assertEquals("Alice", service.getUserInfo("u100").getNickname());

        service.updateReceiveOptions("u100", ReceiveOption.DO_NOT_DISTURB.getCode());

        verify(repo).updateFields("u100", Map.of("receiveOpt", ReceiveOption.DO_NOT_DISTURB.getCode()));
        assertEquals(ReceiveOption.DO_NOT_DISTURB.getCode(), service.getReceiveOptions("u100"));
        // 缓存已失效，二次读取会回源仓储
        verify(repo, Mockito.times(2)).getGlobalReceiveOption("u100");
    }

    @Test
    void updateReceiveOptionsShouldRejectInvalidCodeBeforeTouchingRepository() {
        UserRepository repo = mock(UserRepository.class);
        UserInfoServiceImpl service = new UserInfoServiceImpl(repo, new InMemoryCacheStore(), PostCommitCacheInvalidator.manual());

        assertThrows(IllegalArgumentException.class, () -> service.updateReceiveOptions("u100", 99));
        assertThrows(IllegalArgumentException.class, () -> service.updateReceiveOptions("u100", -1));
        assertThrows(IllegalArgumentException.class, () -> service.updateReceiveOptions(" ", 0));

        verify(repo, never()).exists(anyString());
        verify(repo, never()).updateFields(anyString(), any());
    }

    @Test
    void updateReceiveOptionsShouldRejectMissingUser() {
        UserRepository repo = mock(UserRepository.class);
        when(repo.exists("missing")).thenReturn(false);
        UserInfoServiceImpl service = new UserInfoServiceImpl(repo, new InMemoryCacheStore(), PostCommitCacheInvalidator.manual());

        assertThrows(IllegalArgumentException.class,
                () -> service.updateReceiveOptions("missing", ReceiveOption.BLOCK.getCode()));

        verify(repo, never()).updateFields(anyString(), any());
    }

    @Test
    void registerUsersAndAddNotificationAccountShouldThrowInvalidParamBusinessException() {
        UserRepository repo = mock(UserRepository.class);
        when(repo.findExistingUserIds(List.of("u100"))).thenReturn(List.of("u100"));
        when(repo.exists("u100")).thenReturn(true);
        UserInfoServiceImpl service = new UserInfoServiceImpl(repo, new InMemoryCacheStore(), PostCommitCacheInvalidator.manual());

        RegisterUserRequest req = new RegisterUserRequest();
        req.setUserId("u100");
        BusinessException duplicateRegister = assertThrows(BusinessException.class,
                () -> service.registerUsers(List.of(req)));
        assertEquals(ErrorCode.INVALID_PARAM, duplicateRegister.getErrorCode());

        BusinessException lowLevel = assertThrows(BusinessException.class,
                () -> service.addNotificationAccount("u200", "Notice", null, 1));
        assertEquals(ErrorCode.INVALID_PARAM, lowLevel.getErrorCode());

        BusinessException duplicateNotify = assertThrows(BusinessException.class,
                () -> service.addNotificationAccount("u100", "Notice", null, 2));
        assertEquals(ErrorCode.INVALID_PARAM, duplicateNotify.getErrorCode());
    }

    @Test
    void getReceiveOptionsBatchShouldReuseCacheDefaultMissingUsersAndHonorInvalidation() {
        UserRepository repo = mock(UserRepository.class);
        InMemoryCacheStore cacheStore = new InMemoryCacheStore();
        UserInfoServiceImpl service = new UserInfoServiceImpl(repo, cacheStore, PostCommitCacheInvalidator.manual());

        // 预热 u1 缓存
        when(repo.getGlobalReceiveOption("u1")).thenReturn(ReceiveOption.DO_NOT_DISTURB.getCode());
        assertEquals(ReceiveOption.DO_NOT_DISTURB.getCode(), service.getReceiveOptions("u1"));

        // 批查 u1(命中缓存)、u2(数据库返回 BLOCK)、u3(数据库缺失默认 RECEIVE)、重复与空白项
        when(repo.getGlobalReceiveOptionsBatch(List.of("u2", "u3")))
                .thenReturn(Map.of("u2", ReceiveOption.BLOCK.getCode()));

        Map<String, Integer> first = service.getReceiveOptionsBatch(List.of("u1", "u2", "u3", "u2", " ", ""));

        assertEquals(3, first.size());
        assertEquals(ReceiveOption.DO_NOT_DISTURB.getCode(), first.get("u1"));
        assertEquals(ReceiveOption.BLOCK.getCode(), first.get("u2"));
        assertEquals(ReceiveOption.RECEIVE.getCode(), first.get("u3"));
        verify(repo, times(1)).getGlobalReceiveOptionsBatch(List.of("u2", "u3"));

        // 再次批查全部命中 Redis 缓存（包括缺失用户的默认 0），不再回源数据库
        Map<String, Integer> second = service.getReceiveOptionsBatch(List.of("u1", "u2", "u3"));
        assertEquals(first, second);
        verify(repo, times(1)).getGlobalReceiveOptionsBatch(anyCollection());

        // 更新 u2 接收选项后自动失效共享的 userReceiveOptCache
        when(repo.exists("u2")).thenReturn(true);
        service.updateReceiveOptions("u2", ReceiveOption.RECEIVE.getCode());
        when(repo.getGlobalReceiveOptionsBatch(List.of("u2")))
                .thenReturn(Map.of("u2", ReceiveOption.RECEIVE.getCode()));

        Map<String, Integer> afterUpdate = service.getReceiveOptionsBatch(List.of("u1", "u2"));
        assertEquals(ReceiveOption.DO_NOT_DISTURB.getCode(), afterUpdate.get("u1"));
        assertEquals(ReceiveOption.RECEIVE.getCode(), afterUpdate.get("u2"));
        verify(repo, times(1)).getGlobalReceiveOptionsBatch(List.of("u2"));
    }

    private static final class InMemoryCacheStore implements CacheStore {
        private final Map<String, Map<String, Object>> regions = new ConcurrentHashMap<>();

        @Override
        public <T> CacheRegion<T> region(String keyPrefix, JavaType valueType, Duration ttl) {
            return createRegion(keyPrefix);
        }

        @Override
        public <T> CacheRegion<T> region(String keyPrefix, Class<T> valueType, Duration ttl) {
            return createRegion(keyPrefix);
        }

        @Override
        public <E> CacheRegion<List<E>> listRegion(String keyPrefix, Class<E> elementType, Duration ttl) {
            return createRegion(keyPrefix);
        }

        private <T> CacheRegion<T> createRegion(String prefix) {
            Map<String, Object> backing = regions.computeIfAbsent(prefix, ignored -> new ConcurrentHashMap<>());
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
                public Map<String, T> getAll(Collection<String> keys) {
                    Map<String, T> result = new ConcurrentHashMap<>();
                    for (String key : keys) {
                        T val = get(key);
                        if (val != null) {
                            result.put(key, val);
                        }
                    }
                    return result;
                }

                @Override
                @SuppressWarnings("unchecked")
                public T getOrLoad(String key, Supplier<T> loader) {
                    if (backing.containsKey(key)) {
                        return (T) backing.get(key);
                    }
                    T loaded = loader.get();
                    if (loaded != null) {
                        backing.put(key, loaded);
                    }
                    return loaded;
                }

                @Override
                public void put(String key, T value) {
                    if (value != null) {
                        backing.put(key, value);
                    }
                }

                @Override
                public void put(String key, T value, Duration ttl) {
                    put(key, value);
                }

                @Override
                public void putAll(Map<String, T> entries) {
                    entries.forEach(this::put);
                }

                @Override
                public void evict(String key) {
                    backing.remove(key);
                }

                @Override
                public void evictAll(Collection<String> keys) {
                    keys.forEach(backing::remove);
                }
            };
        }
    }
}
