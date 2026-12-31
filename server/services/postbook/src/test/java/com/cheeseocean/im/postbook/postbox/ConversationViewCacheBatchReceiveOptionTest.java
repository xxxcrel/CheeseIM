package com.cheeseocean.im.postbook.postbox;

import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.business.domain.UserConversationSyncPoint;
import com.cheeseocean.im.common.api.enums.ReceiveOption;
import com.cheeseocean.im.common.core.business.repository.ConversationDeliveryPreferenceRepository;
import com.cheeseocean.im.common.core.business.repository.ConversationVersionLogRepository;
import com.cheeseocean.im.common.core.business.repository.GroupMemberRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.common.core.cache.CacheRegion;
import com.cheeseocean.im.common.core.cache.CacheStore;
import com.cheeseocean.im.common.core.cache.PostCommitCacheInvalidator;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.postbook.service.permission.ConversationPermissionServiceImpl;
import com.cheeseocean.im.postbook.service.permission.ConversationPermissionServiceTestFactory;
import com.fasterxml.jackson.databind.JavaType;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 验证 {@link ConversationViewCache#getReceiveOptionsBatch(Collection)} 的批量权限过滤、
 * 逻辑删除隐藏（{@code deletedSeq >= 0}）、共享详情缓存复用与单次批量 {@code findByKeys} 查询。
 *
 * @author xxxcrel
 */
class ConversationViewCacheBatchReceiveOptionTest {

    @Test
    void shouldResolveCachedAndMissedKeysInSingleBatchSqlAndDefaultUnauthorizedAndMissing() {
        UserConversationRepository stateRepo = mock(UserConversationRepository.class);
        UserConversationSyncPointRepository syncPointRepo = mock(UserConversationSyncPointRepository.class);
        InMemoryCacheStore cacheStore = new InMemoryCacheStore();
        ConversationPermissionServiceImpl accessPermissionService =
                ConversationPermissionServiceTestFactory.create(mock(GroupMemberRepository.class));

        ConversationViewCache viewCache = new ConversationViewCache(
                stateRepo,
                mock(ConversationDeliveryPreferenceRepository.class),
                cacheStore,
                accessPermissionService,
                PostCommitCacheInvalidator.manual(),
                syncPointRepo,
                null,
                null);
        ConversationServiceImpl service = new ConversationServiceImpl(
                viewCache,
                mock(ConversationSettingsMutationService.class),
                stateRepo,
                mock(ConversationVersionLogRepository.class),
                accessPermissionService);

        // 预热 u2 的会话详情缓存（im:conv:detail:）
        CacheRegion<UserConversation> detailRegion =
                cacheStore.region("im:conv:detail:", UserConversation.class, Duration.ofHours(12));
        detailRegion.put("u2:s:u1:u2", conversation("u2", "s:u1:u2", ReceiveOption.DO_NOT_DISTURB));

        UserConversationRepository.ConversationKey unauthorizedKey =
                new UserConversationRepository.ConversationKey("u3", "s:u1:u2");
        UserConversationRepository.ConversationKey cachedKey =
                new UserConversationRepository.ConversationKey("u2", "s:u1:u2");
        UserConversationRepository.ConversationKey dbHitKey =
                new UserConversationRepository.ConversationKey("u3", "s:u1:u3");
        UserConversationRepository.ConversationKey dbMissKey =
                new UserConversationRepository.ConversationKey("u4", "s:u1:u4");

        when(syncPointRepo.findByKeys(List.of(cachedKey, dbHitKey, dbMissKey))).thenReturn(List.of());
        when(stateRepo.findByKeys(List.of(dbHitKey, dbMissKey)))
                .thenReturn(List.of(conversation("u3", "s:u1:u3", ReceiveOption.BLOCK)));

        Map<UserConversationRepository.ConversationKey, Integer> first = service.getReceiveOptionsBatch(
                List.of(unauthorizedKey, cachedKey, dbHitKey, dbMissKey, dbHitKey));

        assertEquals(4, first.size());
        assertEquals(ReceiveOption.RECEIVE.getCode(), first.get(unauthorizedKey));
        assertEquals(ReceiveOption.DO_NOT_DISTURB.getCode(), first.get(cachedKey));
        assertEquals(ReceiveOption.BLOCK.getCode(), first.get(dbHitKey));
        assertEquals(ReceiveOption.RECEIVE.getCode(), first.get(dbMissKey));

        verify(syncPointRepo, times(1)).findByKeys(List.of(cachedKey, dbHitKey, dbMissKey));
        verify(syncPointRepo, never()).findByIds(anyString(), any());
        verify(stateRepo, times(1)).findByKeys(List.of(dbHitKey, dbMissKey));
        verify(stateRepo, never()).findOne(anyString(), anyString());

        // DB 命中已回填详情缓存，缺失记录不写空占位
        assertEquals(ReceiveOption.BLOCK.getCode(), detailRegion.get("u3:s:u1:u3").getReceiveOpt());
        assertNull(detailRegion.get("u4:s:u1:u4"));

        // 二次批查 dbHitKey 命中详情缓存，不再回源 stateRepository
        when(syncPointRepo.findByKeys(List.of(cachedKey, dbHitKey))).thenReturn(List.of());
        Map<UserConversationRepository.ConversationKey, Integer> second =
                service.getReceiveOptionsBatch(List.of(cachedKey, dbHitKey));
        assertEquals(ReceiveOption.DO_NOT_DISTURB.getCode(), second.get(cachedKey));
        assertEquals(ReceiveOption.BLOCK.getCode(), second.get(dbHitKey));
        verify(stateRepo, times(1)).findByKeys(anyCollection());
    }

    @Test
    void shouldHideLogicallyDeletedConversationsAndOnlyResolveVisibilityForDeletedKeys() {
        UserConversationRepository stateRepo = mock(UserConversationRepository.class);
        UserConversationSyncPointRepository syncPointRepo = mock(UserConversationSyncPointRepository.class);
        ConversationStateStore conversationStateStore = mock(ConversationStateStore.class);
        InMemoryCacheStore cacheStore = new InMemoryCacheStore();
        ConversationPermissionServiceImpl accessPermissionService =
                ConversationPermissionServiceTestFactory.create(mock(GroupMemberRepository.class));
        ConversationVisibilityResolver visibilityResolver =
                ConversationVisibilityResolver.basic(conversationStateStore, syncPointRepo);

        ConversationViewCache viewCache = new ConversationViewCache(
                stateRepo,
                mock(ConversationDeliveryPreferenceRepository.class),
                cacheStore,
                accessPermissionService,
                PostCommitCacheInvalidator.manual(),
                syncPointRepo,
                visibilityResolver,
                null);

        UserConversationRepository.ConversationKey hiddenKey =
                new UserConversationRepository.ConversationKey("u2", "s:u1:u2");
        UserConversationRepository.ConversationKey revivedKey =
                new UserConversationRepository.ConversationKey("u3", "s:u1:u3");
        UserConversationRepository.ConversationKey activeKey =
                new UserConversationRepository.ConversationKey("u4", "s:u1:u4");

        // hiddenKey: deletedSeq=10, publishedMax=10 -> 逻辑隐藏（返回 RECEIVE 且跳过详情查询）
        // revivedKey: deletedSeq=10, publishedMax=15 -> 已有新消息超过删除水位（恢复可见）
        // activeKey: deletedSeq=-1 -> 未删除，不触发 visibilityResolver
        when(syncPointRepo.findByKeys(List.of(hiddenKey, revivedKey, activeKey))).thenReturn(List.of(
                syncPoint("u2", "s:u1:u2", 10L, 10L),
                syncPoint("u3", "s:u1:u3", 10L, 15L),
                syncPoint("u4", "s:u1:u4", -1L, 5L)));
        when(conversationStateStore.getConversationPublished("s:u1:u2"))
                .thenReturn(new ConversationStateStore.PublishedProgress(10L, 0L));
        when(conversationStateStore.getConversationPublished("s:u1:u3"))
                .thenReturn(new ConversationStateStore.PublishedProgress(15L, 0L));
        when(stateRepo.findByKeys(List.of(revivedKey, activeKey))).thenReturn(List.of(
                conversation("u3", "s:u1:u3", ReceiveOption.DO_NOT_DISTURB),
                conversation("u4", "s:u1:u4", ReceiveOption.BLOCK)));

        Map<UserConversationRepository.ConversationKey, Integer> result =
                viewCache.getReceiveOptionsBatch(List.of(hiddenKey, revivedKey, activeKey));

        assertEquals(3, result.size());
        assertEquals(ReceiveOption.RECEIVE.getCode(), result.get(hiddenKey));
        assertEquals(ReceiveOption.DO_NOT_DISTURB.getCode(), result.get(revivedKey));
        assertEquals(ReceiveOption.BLOCK.getCode(), result.get(activeKey));

        verify(syncPointRepo, times(1)).findByKeys(List.of(hiddenKey, revivedKey, activeKey));
        verify(conversationStateStore, never()).getConversationPublished("s:u1:u4");
        verify(stateRepo, times(1)).findByKeys(List.of(revivedKey, activeKey));
    }

    @Test
    void shouldUsePersistedMaxSeqForDeletedKeysWhenVisibilityResolverIsNull() {
        UserConversationRepository stateRepo = mock(UserConversationRepository.class);
        UserConversationSyncPointRepository syncPointRepo = mock(UserConversationSyncPointRepository.class);
        InMemoryCacheStore cacheStore = new InMemoryCacheStore();
        ConversationPermissionServiceImpl accessPermissionService =
                ConversationPermissionServiceTestFactory.create(mock(GroupMemberRepository.class));

        ConversationViewCache viewCache = new ConversationViewCache(
                stateRepo,
                mock(ConversationDeliveryPreferenceRepository.class),
                cacheStore,
                accessPermissionService,
                PostCommitCacheInvalidator.manual(),
                syncPointRepo,
                null,
                null);

        UserConversationRepository.ConversationKey hiddenKey =
                new UserConversationRepository.ConversationKey("u2", "s:u1:u2");
        UserConversationRepository.ConversationKey revivedKey =
                new UserConversationRepository.ConversationKey("u3", "s:u1:u3");

        when(syncPointRepo.findByKeys(List.of(hiddenKey, revivedKey))).thenReturn(List.of(
                syncPoint("u2", "s:u1:u2", 10L, 10L),
                syncPoint("u3", "s:u1:u3", 10L, 12L)));
        when(stateRepo.findByKeys(List.of(revivedKey)))
                .thenReturn(List.of(conversation("u3", "s:u1:u3", ReceiveOption.DO_NOT_DISTURB)));

        Map<UserConversationRepository.ConversationKey, Integer> result =
                viewCache.getReceiveOptionsBatch(List.of(hiddenKey, revivedKey));

        assertEquals(ReceiveOption.RECEIVE.getCode(), result.get(hiddenKey));
        assertEquals(ReceiveOption.DO_NOT_DISTURB.getCode(), result.get(revivedKey));
        verify(stateRepo, times(1)).findByKeys(List.of(revivedKey));
    }

    private UserConversation conversation(String ownerUserId, String conversationId, ReceiveOption receiveOption) {
        UserConversation conv = new UserConversation();
        conv.setOwnerUserId(ownerUserId);
        conv.setConversationId(conversationId);
        conv.setReceiveOpt(receiveOption.getCode());
        return conv;
    }

    private UserConversationSyncPoint syncPoint(
            String userId,
            String conversationId,
            long deletedSeq,
            long maxSeq) {
        UserConversationSyncPoint sp = new UserConversationSyncPoint();
        sp.setUserId(userId);
        sp.setConversationId(conversationId);
        sp.setDeletedSeq(deletedSeq);
        sp.setMaxSeq(maxSeq);
        return sp;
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
            if (value != null) {
                entries.put(key, value);
            }
        }

        @Override
        public void put(String key, T value, Duration ttl) {
            put(key, value);
        }

        @Override
        public void putAll(Map<String, T> values) {
            values.forEach(this::put);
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
