package com.cheeseocean.im.postbook.service.permission;

import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.enums.ReceiveOption;
import com.cheeseocean.im.common.api.friend.FriendRelationService;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionRequest;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionResult;
import com.cheeseocean.im.common.api.user.UserInfoService;
import com.cheeseocean.im.common.core.business.repository.BlacklistRepository;
import com.cheeseocean.im.common.core.business.repository.ConversationDeliveryPreferenceRepository;
import com.cheeseocean.im.common.core.business.repository.ConversationVersionLogRepository;
import com.cheeseocean.im.common.core.business.repository.FriendRequestRepository;
import com.cheeseocean.im.common.core.business.repository.FriendshipRepository;
import com.cheeseocean.im.common.core.business.repository.GroupMemberRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationRepository;
import com.cheeseocean.im.common.core.business.repository.UserRepository;
import com.cheeseocean.im.common.core.business.transaction.PersistenceTransactionExecutor;
import com.cheeseocean.im.common.core.cache.CacheRegion;
import com.cheeseocean.im.common.core.cache.CacheStore;
import com.cheeseocean.im.common.core.cache.PostCommitCacheInvalidator;
import com.cheeseocean.im.postbook.postbox.ConversationServiceImpl;
import com.cheeseocean.im.postbook.postbox.ConversationSettingsMutationService;
import com.cheeseocean.im.postbook.postbox.ConversationViewCache;
import com.cheeseocean.im.postbook.service.friend.FriendRealtimeNotifier;
import com.cheeseocean.im.postbook.service.friend.FriendRelationServiceImpl;
import com.cheeseocean.im.postbook.service.user.UserInfoServiceImpl;
import com.fasterxml.jackson.databind.JavaType;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

/**
 * 单聊消息发送权限聚合服务单条与批量校验测试。
 *
 * @author xxxcrel
 */
class MessageSendPermissionServiceImplTest {

    @Test
    void checkShouldAggregateBlacklistAndReceiveOptions() {
        FriendRelationService friendRelationService = mock(FriendRelationService.class);
        UserInfoService userInfoService = mock(UserInfoService.class);
        ConversationService conversationService = mock(ConversationService.class);
        MessageSendPermissionServiceImpl service = new MessageSendPermissionServiceImpl(
                friendRelationService,
                userInfoService,
                conversationService);
        MessageSendPermissionRequest request = request("u1", "u2", "s:u1:u2");
        when(userInfoService.getReceiveOptions("u2")).thenReturn(ReceiveOption.DO_NOT_DISTURB.getCode());
        when(conversationService.getReceiveOption("u2", "s:u1:u2")).thenReturn(ReceiveOption.RECEIVE.getCode());
        when(friendRelationService.isBlocked("u1", "u2")).thenReturn(false);

        MessageSendPermissionResult result = service.check(request);

        assertFalse(result.isBlockedByReceiver());
        assertEquals(ReceiveOption.DO_NOT_DISTURB.getCode(), result.getGlobalReceiveOption());
        assertEquals(ReceiveOption.RECEIVE.getCode(), result.getConversationReceiveOption());
    }

    @Test
    void checkShouldMarkBlockedWhenReceiverBlockedSender() {
        FriendRelationService friendRelationService = mock(FriendRelationService.class);
        UserInfoService userInfoService = mock(UserInfoService.class);
        ConversationService conversationService = mock(ConversationService.class);
        MessageSendPermissionServiceImpl service = new MessageSendPermissionServiceImpl(
                friendRelationService,
                userInfoService,
                conversationService);
        MessageSendPermissionRequest request = request("u1", "u2", "s:u1:u2");
        when(friendRelationService.isBlocked("u1", "u2")).thenReturn(true);

        MessageSendPermissionResult result = service.check(request);

        assertTrue(result.isBlockedByReceiver());
        verifyNoInteractions(userInfoService, conversationService);
    }

    @Test
    void checkBatchShouldReturnEmptyListForNullOrEmptyInput() {
        MessageSendPermissionServiceImpl service = new MessageSendPermissionServiceImpl(
                mock(FriendRelationService.class),
                mock(UserInfoService.class),
                mock(ConversationService.class));

        assertTrue(service.checkBatch(null).isEmpty());
        assertTrue(service.checkBatch(List.of()).isEmpty());
    }

    @Test
    void checkBatchShouldDelegateSingleRequestToSingleCheckPath() {
        FriendRelationService friendService = mock(
                FriendRelationService.class,
                withSettings().extraInterfaces(MessageSendPermissionServiceImpl.BatchBlacklistChecker.class));
        UserInfoService userService = mock(
                UserInfoService.class,
                withSettings().extraInterfaces(MessageSendPermissionServiceImpl.BatchUserReceiveOptionReader.class));
        ConversationService convService = mock(
                ConversationService.class,
                withSettings().extraInterfaces(
                        MessageSendPermissionServiceImpl.BatchConversationReceiveOptionReader.class));
        MessageSendPermissionServiceImpl service = new MessageSendPermissionServiceImpl(
                friendService,
                userService,
                convService);

        when(friendService.isBlocked("u1", "u2")).thenReturn(false);
        when(userService.getReceiveOptions("u2")).thenReturn(ReceiveOption.DO_NOT_DISTURB.getCode());
        when(convService.getReceiveOption("u2", "s:u1:u2")).thenReturn(ReceiveOption.RECEIVE.getCode());

        List<MessageSendPermissionResult> results = service.checkBatch(List.of(request("u1", "u2", "s:u1:u2")));

        assertEquals(1, results.size());
        assertFalse(results.get(0).isBlockedByReceiver());
        assertEquals(ReceiveOption.DO_NOT_DISTURB.getCode(), results.get(0).getGlobalReceiveOption());
        verify((MessageSendPermissionServiceImpl.BatchBlacklistChecker) friendService, never())
                .isBlockedBatch(anyCollection());
        verify((MessageSendPermissionServiceImpl.BatchUserReceiveOptionReader) userService, never())
                .getReceiveOptionsBatch(anyCollection());
        verify((MessageSendPermissionServiceImpl.BatchConversationReceiveOptionReader) convService, never())
                .getReceiveOptionsBatch(anyCollection());
    }

    @Test
    void checkBatchShouldPreservePositionalOrderAndSkipSteps2And3ForBlockedOrInvalidRequests() {
        FriendRelationService friendService = mock(
                FriendRelationService.class,
                withSettings().extraInterfaces(MessageSendPermissionServiceImpl.BatchBlacklistChecker.class));
        UserInfoService userService = mock(
                UserInfoService.class,
                withSettings().extraInterfaces(MessageSendPermissionServiceImpl.BatchUserReceiveOptionReader.class));
        ConversationService convService = mock(
                ConversationService.class,
                withSettings().extraInterfaces(
                        MessageSendPermissionServiceImpl.BatchConversationReceiveOptionReader.class));
        MessageSendPermissionServiceImpl service = new MessageSendPermissionServiceImpl(
                friendService,
                userService,
                convService);

        MessageSendPermissionRequest blockedReq = request("u1", "uBlocked", "s:u1:uBlocked");
        MessageSendPermissionRequest dndReq = request("u1", "uDnd", "s:u1:uDnd");
        MessageSendPermissionRequest dupDndReq = request("u1", "uDnd", "s:u1:uDnd");
        MessageSendPermissionRequest blankReq = request("u1", " ", "s:u1:u3");
        MessageSendPermissionRequest convBlockReq = request("u2", "uConvBlock", "s:u2:uConvBlock");

        List<MessageSendPermissionRequest> batch = new ArrayList<>();
        batch.add(null);
        batch.add(blockedReq);
        batch.add(dndReq);
        batch.add(dupDndReq);
        batch.add(blankReq);
        batch.add(convBlockReq);

        BlacklistRepository.BlockPair blockedPair = new BlacklistRepository.BlockPair("u1", "uBlocked");
        BlacklistRepository.BlockPair dndPair = new BlacklistRepository.BlockPair("u1", "uDnd");
        BlacklistRepository.BlockPair convBlockPair = new BlacklistRepository.BlockPair("u2", "uConvBlock");
        when(((MessageSendPermissionServiceImpl.BatchBlacklistChecker) friendService).isBlockedBatch(anyCollection()))
                .thenReturn(Map.of(
                        blockedPair, true,
                        dndPair, false,
                        convBlockPair, false));

        when(((MessageSendPermissionServiceImpl.BatchUserReceiveOptionReader) userService)
                .getReceiveOptionsBatch(anyCollection()))
                .thenReturn(Map.of(
                        "uDnd", ReceiveOption.DO_NOT_DISTURB.getCode(),
                        "uConvBlock", ReceiveOption.RECEIVE.getCode()));

        UserConversationRepository.ConversationKey dndKey =
                new UserConversationRepository.ConversationKey("uDnd", "s:u1:uDnd");
        UserConversationRepository.ConversationKey convBlockKey =
                new UserConversationRepository.ConversationKey("uConvBlock", "s:u2:uConvBlock");
        when(((MessageSendPermissionServiceImpl.BatchConversationReceiveOptionReader) convService)
                .getReceiveOptionsBatch(anyCollection()))
                .thenReturn(Map.of(
                        dndKey, ReceiveOption.RECEIVE.getCode(),
                        convBlockKey, ReceiveOption.BLOCK.getCode()));

        List<MessageSendPermissionResult> results = service.checkBatch(batch);

        assertEquals(6, results.size());
        // index 0: null request -> blocked
        assertTrue(results.get(0).isBlockedByReceiver());
        assertEquals(ReceiveOption.BLOCK.getCode(), results.get(0).getGlobalReceiveOption());
        assertEquals(ReceiveOption.BLOCK.getCode(), results.get(0).getConversationReceiveOption());
        // index 1: blacklisted -> blocked
        assertTrue(results.get(1).isBlockedByReceiver());
        assertEquals(ReceiveOption.BLOCK.getCode(), results.get(1).getGlobalReceiveOption());
        // index 2 & 3: duplicate DND requests -> allowed with DND
        assertFalse(results.get(2).isBlockedByReceiver());
        assertEquals(ReceiveOption.DO_NOT_DISTURB.getCode(), results.get(2).getGlobalReceiveOption());
        assertEquals(ReceiveOption.RECEIVE.getCode(), results.get(2).getConversationReceiveOption());
        assertFalse(results.get(3).isBlockedByReceiver());
        assertEquals(ReceiveOption.DO_NOT_DISTURB.getCode(), results.get(3).getGlobalReceiveOption());
        assertEquals(ReceiveOption.RECEIVE.getCode(), results.get(3).getConversationReceiveOption());
        // index 4: blank receiverId -> blocked
        assertTrue(results.get(4).isBlockedByReceiver());
        // index 5: allowed by blacklist, conversation option BLOCK
        assertFalse(results.get(5).isBlockedByReceiver());
        assertEquals(ReceiveOption.RECEIVE.getCode(), results.get(5).getGlobalReceiveOption());
        assertEquals(ReceiveOption.BLOCK.getCode(), results.get(5).getConversationReceiveOption());

        // Step 2 & 3 must exclude uBlocked and deduplicate uDnd
        verify((MessageSendPermissionServiceImpl.BatchUserReceiveOptionReader) userService, times(1))
                .getReceiveOptionsBatch(Set.of("uDnd", "uConvBlock"));
        verify((MessageSendPermissionServiceImpl.BatchConversationReceiveOptionReader) convService, times(1))
                .getReceiveOptionsBatch(Set.of(dndKey, convBlockKey));
    }

    @Test
    void checkBatchShouldSkipSteps2And3WhenAllValidRequestsBlocked() {
        FriendRelationService friendService = mock(
                FriendRelationService.class,
                withSettings().extraInterfaces(MessageSendPermissionServiceImpl.BatchBlacklistChecker.class));
        UserInfoService userService = mock(UserInfoService.class);
        ConversationService convService = mock(ConversationService.class);
        MessageSendPermissionServiceImpl service = new MessageSendPermissionServiceImpl(
                friendService,
                userService,
                convService);

        when(((MessageSendPermissionServiceImpl.BatchBlacklistChecker) friendService).isBlockedBatch(anyCollection()))
                .thenReturn(Map.of(
                        new BlacklistRepository.BlockPair("u1", "u2"), true,
                        new BlacklistRepository.BlockPair("u3", "u4"), true));

        List<MessageSendPermissionResult> results = service.checkBatch(List.of(
                request("u1", "u2", "s:u1:u2"),
                request("u3", "u4", "s:u3:u4")));

        assertEquals(2, results.size());
        assertTrue(results.get(0).isBlockedByReceiver());
        assertTrue(results.get(1).isBlockedByReceiver());
        verifyNoInteractions(userService, convService);
    }

    @Test
    void checkBatchShouldFailClosedWhenBatchMapsMissEntriesOrReturnNull() {
        FriendRelationService friendService = mock(
                FriendRelationService.class,
                withSettings().extraInterfaces(MessageSendPermissionServiceImpl.BatchBlacklistChecker.class));
        UserInfoService userService = mock(
                UserInfoService.class,
                withSettings().extraInterfaces(MessageSendPermissionServiceImpl.BatchUserReceiveOptionReader.class));
        ConversationService convService = mock(
                ConversationService.class,
                withSettings().extraInterfaces(
                        MessageSendPermissionServiceImpl.BatchConversationReceiveOptionReader.class));
        MessageSendPermissionServiceImpl service = new MessageSendPermissionServiceImpl(
                friendService,
                userService,
                convService);

        // u2 missing from blacklist map -> fail closed; u3 present -> allowed; u4 missing from conv map -> fail closed
        when(((MessageSendPermissionServiceImpl.BatchBlacklistChecker) friendService).isBlockedBatch(anyCollection()))
                .thenReturn(Map.of(
                        new BlacklistRepository.BlockPair("u1", "u3"), false,
                        new BlacklistRepository.BlockPair("u1", "u4"), false));
        when(((MessageSendPermissionServiceImpl.BatchUserReceiveOptionReader) userService)
                .getReceiveOptionsBatch(anyCollection()))
                .thenReturn(Map.of(
                        "u3", ReceiveOption.RECEIVE.getCode(),
                        "u4", ReceiveOption.RECEIVE.getCode()));
        when(((MessageSendPermissionServiceImpl.BatchConversationReceiveOptionReader) convService)
                .getReceiveOptionsBatch(anyCollection()))
                .thenReturn(Map.of(
                        new UserConversationRepository.ConversationKey("u3", "s:u1:u3"),
                        ReceiveOption.RECEIVE.getCode()));

        List<MessageSendPermissionResult> results = service.checkBatch(List.of(
                request("u1", "u2", "s:u1:u2"),
                request("u1", "u3", "s:u1:u3"),
                request("u1", "u4", "s:u1:u4")));

        assertEquals(3, results.size());
        assertTrue(results.get(0).isBlockedByReceiver());
        assertFalse(results.get(1).isBlockedByReceiver());
        assertTrue(results.get(2).isBlockedByReceiver());
    }

    @Test
    void checkBatchShouldPropagateInfrastructureExceptionWithoutDefaultAllow() {
        FriendRelationService friendService = mock(
                FriendRelationService.class,
                withSettings().extraInterfaces(MessageSendPermissionServiceImpl.BatchBlacklistChecker.class));
        UserInfoService userService = mock(UserInfoService.class);
        ConversationService convService = mock(ConversationService.class);
        MessageSendPermissionServiceImpl service = new MessageSendPermissionServiceImpl(
                friendService,
                userService,
                convService);

        when(((MessageSendPermissionServiceImpl.BatchBlacklistChecker) friendService).isBlockedBatch(anyCollection()))
                .thenThrow(new IllegalStateException("redis unavailable"));

        assertThrows(IllegalStateException.class, () -> service.checkBatch(List.of(
                request("u1", "u2", "s:u1:u2"),
                request("u1", "u3", "s:u1:u3"))));
        verifyNoInteractions(userService, convService);
    }

    @Test
    void checkBatchShouldFallbackToSingleCallsWhenCollaboratorsArePlainInterfaces() {
        FriendRelationService friendService = mock(FriendRelationService.class);
        UserInfoService userService = mock(UserInfoService.class);
        ConversationService convService = mock(ConversationService.class);
        MessageSendPermissionServiceImpl service = new MessageSendPermissionServiceImpl(
                friendService,
                userService,
                convService);

        when(friendService.isBlocked("u1", "u2")).thenReturn(false);
        when(friendService.isBlocked("u1", "u3")).thenReturn(true);
        when(userService.getReceiveOptions("u2")).thenReturn(ReceiveOption.DO_NOT_DISTURB.getCode());
        when(convService.getReceiveOption("u2", "s:u1:u2")).thenReturn(ReceiveOption.RECEIVE.getCode());

        List<MessageSendPermissionResult> results = service.checkBatch(List.of(
                request("u1", "u2", "s:u1:u2"),
                request("u1", "u3", "s:u1:u3")));

        assertEquals(2, results.size());
        assertFalse(results.get(0).isBlockedByReceiver());
        assertEquals(ReceiveOption.DO_NOT_DISTURB.getCode(), results.get(0).getGlobalReceiveOption());
        assertTrue(results.get(1).isBlockedByReceiver());
        verify(userService, never()).getReceiveOptions("u3");
        verify(convService, never()).getReceiveOption(anyString(), eq("s:u1:u3"));
    }

    @Test
    void checkBatchWithRealDomainServicesShouldUseSingleBatchRepoQueriesZeroNPlusOne() {
        BlacklistRepository blacklistRepo = mock(BlacklistRepository.class);
        UserRepository userRepo = mock(UserRepository.class);
        UserConversationRepository convRepo = mock(UserConversationRepository.class);
        InMemoryCacheStore cacheStore = new InMemoryCacheStore();

        FriendRelationServiceImpl friendService = new FriendRelationServiceImpl(
                mock(FriendshipRepository.class),
                mock(FriendRequestRepository.class),
                blacklistRepo,
                mock(FriendRealtimeNotifier.class),
                mock(PersistenceTransactionExecutor.class),
                cacheStore,
                PostCommitCacheInvalidator.manual(),
                5_000L,
                10_000);
        UserInfoServiceImpl userService = new UserInfoServiceImpl(
                userRepo,
                cacheStore,
                PostCommitCacheInvalidator.manual());
        ConversationPermissionServiceImpl accessPermissionService =
                ConversationPermissionServiceTestFactory.create(mock(GroupMemberRepository.class));
        ConversationViewCache viewCache = new ConversationViewCache(
                convRepo,
                mock(ConversationDeliveryPreferenceRepository.class),
                cacheStore,
                accessPermissionService,
                PostCommitCacheInvalidator.manual());
        ConversationServiceImpl convService = new ConversationServiceImpl(
                viewCache,
                mock(ConversationSettingsMutationService.class),
                convRepo,
                mock(ConversationVersionLogRepository.class),
                accessPermissionService);

        BlacklistRepository.BlockPair blockedPair = new BlacklistRepository.BlockPair("u1", "uBlocked");
        when(blacklistRepo.findBlockedPairs(anyCollection())).thenReturn(Set.of(blockedPair));
        when(userRepo.getGlobalReceiveOptionsBatch(anyCollection())).thenReturn(Map.of(
                "u2", ReceiveOption.DO_NOT_DISTURB.getCode(),
                "u3", ReceiveOption.RECEIVE.getCode()));
        UserConversation conv3 = new UserConversation();
        conv3.setOwnerUserId("u3");
        conv3.setConversationId("s:u1:u3");
        conv3.setReceiveOpt(ReceiveOption.BLOCK.getCode());
        when(convRepo.findByKeys(anyCollection())).thenReturn(List.of(conv3));

        MessageSendPermissionServiceImpl service = new MessageSendPermissionServiceImpl(
                friendService,
                userService,
                convService);
        List<MessageSendPermissionResult> results = service.checkBatch(List.of(
                request("u1", "uBlocked", "s:u1:uBlocked"),
                request("u1", "u2", "s:u1:u2"),
                request("u1", "u3", "s:u1:u3")));

        assertEquals(3, results.size());
        assertTrue(results.get(0).isBlockedByReceiver());
        assertFalse(results.get(1).isBlockedByReceiver());
        assertEquals(ReceiveOption.DO_NOT_DISTURB.getCode(), results.get(1).getGlobalReceiveOption());
        assertEquals(ReceiveOption.RECEIVE.getCode(), results.get(1).getConversationReceiveOption());
        assertFalse(results.get(2).isBlockedByReceiver());
        assertEquals(ReceiveOption.RECEIVE.getCode(), results.get(2).getGlobalReceiveOption());
        assertEquals(ReceiveOption.BLOCK.getCode(), results.get(2).getConversationReceiveOption());

        verify(blacklistRepo, times(1)).findBlockedPairs(anyCollection());
        verify(blacklistRepo, never()).isBlocked(anyString(), anyString());
        verify(userRepo, times(1)).getGlobalReceiveOptionsBatch(anyCollection());
        verify(userRepo, never()).getGlobalReceiveOption(anyString());
        verify(convRepo, times(1)).findByKeys(anyCollection());
        verify(convRepo, never()).findOne(anyString(), anyString());
    }

    private MessageSendPermissionRequest request(String senderId, String receiverId, String conversationId) {
        MessageSendPermissionRequest request = new MessageSendPermissionRequest();
        request.setSenderId(senderId);
        request.setReceiverId(receiverId);
        request.setConversationId(conversationId);
        return request;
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
