package com.cheeseocean.im.postbook.service.friend;

import com.cheeseocean.im.common.api.business.domain.FriendRequest;
import com.cheeseocean.im.common.api.business.domain.Friendship;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.enums.HandleResultEnum;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.api.friend.FriendRelationService;
import com.cheeseocean.im.common.core.business.repository.BlacklistRepository;
import com.cheeseocean.im.common.core.business.repository.FriendRequestRepository;
import com.cheeseocean.im.common.core.business.repository.FriendshipRepository;
import com.cheeseocean.im.common.core.business.transaction.PersistenceTransactionExecutor;
import com.cheeseocean.im.common.core.cache.BoundedLocalCache;
import com.cheeseocean.im.common.core.cache.CacheRegion;
import com.cheeseocean.im.common.core.cache.CacheStore;
import com.cheeseocean.im.common.core.cache.PostCommitCacheInvalidator;
import com.cheeseocean.im.postbook.service.permission.MessageSendPermissionServiceImpl;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Collectors;

/**
 * 好友关系服务实现。
 *
 * <p>通过好友关系、好友申请、黑名单三个仓储完成好友域业务逻辑，
 * 并通过 {@link FriendRealtimeNotifier} 向对端推送实时通知。
 * 好友列表、好友申请列表和黑名单判定均采用缓存穿透优化（黑名单支持 L1 短 TTL + Redis 负缓存），
 * 写路径统一在仓储提交后经 {@link PostCommitCacheInvalidator} 隔离失效关联缓存。</p>
 *
 * @author xxxcrel
 */
@Service
@DubboService(interfaceClass = FriendRelationService.class)
public class FriendRelationServiceImpl
        implements FriendRelationService, MessageSendPermissionServiceImpl.BatchBlacklistChecker {

    private static final Duration FRIEND_CACHE_TTL = Duration.ofMinutes(10);
    private static final Duration BLACKLIST_CACHE_TTL = Duration.ofMinutes(10);

    private final FriendshipRepository friendshipRepository;
    private final FriendRequestRepository friendRequestRepository;
    private final BlacklistRepository blacklistRepository;
    private final FriendRealtimeNotifier friendRealtimeNotifier;
    private final PersistenceTransactionExecutor persistenceTransactionExecutor;
    private final PostCommitCacheInvalidator cacheInvalidator;
    private final CacheRegion<Friendship> friendshipCache;
    private final CacheRegion<List<Friendship>> friendListCache;
    private final CacheRegion<List<FriendRequest>> incomingRequestCache;
    private final CacheRegion<List<FriendRequest>> outgoingRequestCache;
    private final CacheRegion<Boolean> blacklistCache;
    private final long blacklistLocalCacheTtlMs;
    private final BoundedLocalCache<String, Boolean> blacklistLocalCache;

    public FriendRelationServiceImpl(
            FriendshipRepository friendshipRepository,
            FriendRequestRepository friendRequestRepository,
            BlacklistRepository blacklistRepository,
            FriendRealtimeNotifier friendRealtimeNotifier,
            PersistenceTransactionExecutor persistenceTransactionExecutor,
            CacheStore cacheStore,
            PostCommitCacheInvalidator cacheInvalidator,
            @Value("${cheeseim.business.blacklist.local-cache-ttl-ms:5000}") long blacklistLocalCacheTtlMs,
            @Value("${cheeseim.business.blacklist.local-cache-max-size:100000}") int blacklistLocalCacheMaxSize) {
        this.friendshipRepository = friendshipRepository;
        this.friendRequestRepository = friendRequestRepository;
        this.blacklistRepository = blacklistRepository;
        this.friendRealtimeNotifier = friendRealtimeNotifier;
        this.persistenceTransactionExecutor = persistenceTransactionExecutor;
        this.cacheInvalidator = Objects.requireNonNull(cacheInvalidator, "cacheInvalidator");
        this.friendshipCache = cacheStore.region("business:friend:detail:", Friendship.class, FRIEND_CACHE_TTL);
        this.friendListCache = cacheStore.listRegion("business:friend:list:", Friendship.class, FRIEND_CACHE_TTL);
        this.incomingRequestCache = cacheStore.listRegion("business:friend:incoming:", FriendRequest.class, FRIEND_CACHE_TTL);
        this.outgoingRequestCache = cacheStore.listRegion("business:friend:outgoing:", FriendRequest.class, FRIEND_CACHE_TTL);
        this.blacklistCache = cacheStore.region("business:friend:blocked:", Boolean.class, BLACKLIST_CACHE_TTL);
        this.blacklistLocalCacheTtlMs = Math.max(0L, blacklistLocalCacheTtlMs);
        this.blacklistLocalCache = new BoundedLocalCache<>(Math.max(1_000, blacklistLocalCacheMaxSize), 5);
    }

    private static String friendshipKey(String userId, String friendUserId) {
        return userId + ":" + friendUserId;
    }

    /** 统一以“拉黑方:被拉黑方”作为缓存键，与 {@link BlacklistRepository} 存储方向一致。 */
    private static String blockedKey(String blockerUserId, String blockedUserId) {
        return blockerUserId + ":" + blockedUserId;
    }

    @Override
    public List<Friendship> listFriends(String userId) {
        if (!StringUtils.hasText(userId)) {
            return new ArrayList<>();
        }
        List<Friendship> friendships = friendListCache.getOrLoad(userId, () ->
                friendshipRepository.findOwnerFriends(userId, 0, 0)
        );
        return copyFriendships(friendships);
    }

    @Override
    public List<FriendRequest> listIncomingRequests(String userId) {
        if (!StringUtils.hasText(userId)) {
            return new ArrayList<>();
        }
        List<Integer> pendingResults = new ArrayList<>();
        pendingResults.add(HandleResultEnum.PENDING.getCode());
        List<FriendRequest> requests = incomingRequestCache.getOrLoad(userId, () ->
                friendRequestRepository.findIncoming(userId, pendingResults, 0, 0)
        );
        return copyRequests(requests);
    }

    @Override
    public List<FriendRequest> listOutgoingRequests(String userId) {
        if (!StringUtils.hasText(userId)) {
            return new ArrayList<>();
        }
        List<Integer> pendingResults = new ArrayList<>();
        pendingResults.add(HandleResultEnum.PENDING.getCode());
        List<FriendRequest> requests = outgoingRequestCache.getOrLoad(userId, () ->
                friendRequestRepository.findOutgoing(userId, pendingResults, 0, 0)
        );
        return copyRequests(requests);
    }

    @Override
    public FriendRequest sendFriendRequest(String userId, String friendUserId, String requestMessage) {
        if (userId == null || userId.isBlank() || friendUserId == null || friendUserId.isBlank()) {
            throw new BusinessException(ErrorCode.INVALID_PARAM);
        }
        if (userId.equals(friendUserId)) {
            throw new BusinessException(ErrorCode.INVALID_PARAM);
        }
        if (friendshipRepository.find(userId, friendUserId) != null) {
            throw new BusinessException(ErrorCode.INVALID_PARAM);
        }
        FriendRequest incoming = friendRequestRepository.find(friendUserId, userId);
        if (incoming != null && incoming.isPending()) {
            throw new BusinessException(ErrorCode.INVALID_PARAM);
        }
        FriendRequest existing = friendRequestRepository.find(userId, friendUserId);
        FriendRequest result;
        if (existing == null || !existing.isPending()) {
            FriendRequest request = new FriendRequest();
            request.setFromUserId(userId);
            request.setToUserId(friendUserId);
            request.setReqMsg(requestMessage);
            request.setHandleResult(HandleResultEnum.PENDING);
            long now = System.currentTimeMillis();
            request.setCreateTime(now);
            request.setUpdatedAt(now);
            friendRequestRepository.update(request);
            // 先失效缓存再下发实时通知，防止客户端收到推送后立刻回查命中旧缓存。
            evictRequestCaches(userId, friendUserId);
            friendRealtimeNotifier.friendRequestCreated(userId, friendUserId, requestMessage);
            result = request;
        } else {
            evictRequestCaches(userId, friendUserId);
            result = existing;
        }
        return copyRequest(result);
    }

    @Override
    public Friendship acceptFriendRequest(String userId, String friendUserId) {
        long       now  = System.currentTimeMillis();
        Friendship left = new Friendship();
        left.setUserId(userId);
        left.setFriendId(friendUserId);
        left.setCreatedAt(now);
        Friendship right = new Friendship();
        right.setUserId(friendUserId);
        right.setFriendId(userId);
        right.setCreatedAt(now);
        List<Friendship> friendships = new ArrayList<>();
        friendships.add(left);
        friendships.add(right);
        persistenceTransactionExecutor.execute(() -> {
            FriendRequest incoming = friendRequestRepository.find(friendUserId, userId);
            if (incoming == null || !incoming.isPending()) {
                throw new BusinessException(ErrorCode.INVALID_PARAM);
            }
            incoming.setHandleResult(HandleResultEnum.ACCEPTED);
            incoming.setUpdatedAt(now);
            friendRequestRepository.update(incoming);
            friendshipRepository.saveAll(friendships);
        });

        // 事务提交后先失效缓存再发实时通知，避免回滚暴露未生效关系，也避免客户端响应推送时读到旧缓存。
        Set<String> userIds = new LinkedHashSet<>();
        userIds.add(userId);
        userIds.add(friendUserId);
        evictFriendshipCaches(userIds, friendships);
        evictRequestCaches(userId, friendUserId);
        friendRealtimeNotifier.friendRequestAccepted(userId, friendUserId);
        return copyFriendship(left);
    }

    @Override
    public FriendRequest rejectFriendRequest(String userId, String friendUserId) {
        FriendRequest incoming = friendRequestRepository.find(friendUserId, userId);
        if (incoming == null || !incoming.isPending()) {
            throw new BusinessException(ErrorCode.INVALID_PARAM);
        }
        long now = System.currentTimeMillis();
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("handleResult", HandleResultEnum.REJECTED.getCode());
        fields.put("updatedAt", now);
        friendRequestRepository.updateFields(friendUserId, userId, fields);
        incoming.setHandleResult(HandleResultEnum.REJECTED);
        incoming.setUpdatedAt(now);
        evictRequestCaches(userId, friendUserId);
        friendRealtimeNotifier.friendRequestRejected(userId, friendUserId);
        return copyRequest(incoming);
    }

    @Override
    public FriendRequest cancelFriendRequest(String userId, String friendUserId) {
        FriendRequest outgoing = friendRequestRepository.find(userId, friendUserId);
        if (outgoing == null || !outgoing.isPending()) {
            throw new BusinessException(ErrorCode.INVALID_PARAM);
        }
        long now = System.currentTimeMillis();
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("handleResult", HandleResultEnum.REJECTED.getCode());
        fields.put("updatedAt", now);
        friendRequestRepository.updateFields(userId, friendUserId, fields);
        outgoing.setHandleResult(HandleResultEnum.REJECTED);
        outgoing.setUpdatedAt(now);
        evictRequestCaches(userId, friendUserId);
        friendRealtimeNotifier.friendRequestCancelled(userId, friendUserId);
        return copyRequest(outgoing);
    }

    @Override
    public boolean areAcceptedFriends(String userId, String friendUserId) {
        if (userId == null || friendUserId == null) {
            return false;
        }
        return getFriendship(userId, friendUserId) != null;
    }

    @Override
    public boolean isBlocked(String userId, String targetUserId) {
        if (userId == null || targetUserId == null) {
            return false;
        }
        String key = blockedKey(targetUserId, userId);
        if (blacklistLocalCacheTtlMs > 0L) {
            Boolean local = blacklistLocalCache.getIfPresent(key, System.currentTimeMillis());
            if (local != null) {
                return local;
            }
        }
        Boolean blocked = blacklistCache.getOrLoad(
                key,
                () -> Boolean.valueOf(blacklistRepository.isBlocked(userId, targetUserId))
        );
        boolean result = Boolean.TRUE.equals(blocked);
        if (blacklistLocalCacheTtlMs > 0L) {
            putBlacklistLocalCache(key, result, System.currentTimeMillis());
        }
        return result;
    }

    /**
     * 批量判断单向黑名单关系（{@code pair.targetUserId()} 是否已拉黑 {@code pair.userId()}）。
     *
     * <p>复用与 {@link #isBlocked(String, String)} 完全一致的 L1 短 TTL 本地缓存与远端 Redis 负缓存：
     * 先命中 L1，再通过单次 {@code blacklistCache.getAll} 批量读取 Redis，最后对缺失对执行单次批量 SQL 并回填两级缓存。</p>
     */
    @Override
    public Map<BlacklistRepository.BlockPair, Boolean> isBlockedBatch(
            Collection<BlacklistRepository.BlockPair> pairs) {
        if (pairs == null || pairs.isEmpty()) {
            return new LinkedHashMap<>();
        }
        LinkedHashSet<BlacklistRepository.BlockPair> distinctPairs = new LinkedHashSet<>();
        for (BlacklistRepository.BlockPair pair : pairs) {
            if (pair != null && pair.userId() != null && pair.targetUserId() != null) {
                distinctPairs.add(pair);
            }
        }
        if (distinctPairs.isEmpty()) {
            return new LinkedHashMap<>();
        }

        Map<BlacklistRepository.BlockPair, Boolean> result = new LinkedHashMap<>(distinctPairs.size());
        List<BlacklistRepository.BlockPair> localMissPairs = new ArrayList<>();
        Map<BlacklistRepository.BlockPair, String> missPairToKey = new LinkedHashMap<>();
        long localCheckNow = blacklistLocalCacheTtlMs > 0L ? System.currentTimeMillis() : 0L;
        for (BlacklistRepository.BlockPair pair : distinctPairs) {
            String key = blockedKey(pair.targetUserId(), pair.userId());
            if (blacklistLocalCacheTtlMs > 0L) {
                Boolean local = blacklistLocalCache.getIfPresent(key, localCheckNow);
                if (local != null) {
                    result.put(pair, local);
                    continue;
                }
            }
            localMissPairs.add(pair);
            missPairToKey.put(pair, key);
        }
        if (localMissPairs.isEmpty()) {
            return result;
        }

        Set<String> missedKeys = new LinkedHashSet<>(missPairToKey.values());
        Map<String, Boolean> cached = blacklistCache.getAll(missedKeys);
        List<BlacklistRepository.BlockPair> redisMissPairs = new ArrayList<>();
        long localFillNow = blacklistLocalCacheTtlMs > 0L ? System.currentTimeMillis() : 0L;
        for (BlacklistRepository.BlockPair pair : localMissPairs) {
            String key = missPairToKey.get(pair);
            Boolean cachedVal = cached == null ? null : cached.get(key);
            if (cachedVal != null) {
                boolean blocked = Boolean.TRUE.equals(cachedVal);
                result.put(pair, blocked);
                putBlacklistLocalCache(key, blocked, localFillNow);
            } else {
                redisMissPairs.add(pair);
            }
        }
        if (redisMissPairs.isEmpty()) {
            return result;
        }

        Set<BlacklistRepository.BlockPair> blockedSet = blacklistRepository.findBlockedPairs(redisMissPairs);
        Map<String, Boolean> toCache = new LinkedHashMap<>(redisMissPairs.size());
        for (BlacklistRepository.BlockPair pair : redisMissPairs) {
            boolean blocked = blockedSet != null && blockedSet.contains(pair);
            String key = missPairToKey.get(pair);
            result.put(pair, blocked);
            toCache.put(key, blocked);
        }
        if (!toCache.isEmpty()) {
            blacklistCache.putAll(toCache);
        }
        if (blacklistLocalCacheTtlMs > 0L) {
            long afterDbNow = System.currentTimeMillis();
            for (Map.Entry<String, Boolean> entry : toCache.entrySet()) {
                putBlacklistLocalCache(entry.getKey(), entry.getValue(), afterDbNow);
            }
        }
        return result;
    }

    private void putBlacklistLocalCache(String key, boolean blocked, long now) {
        if (blacklistLocalCacheTtlMs <= 0L) {
            return;
        }
        long jitter = blacklistLocalCacheTtlMs > 10L
                ? ThreadLocalRandom.current().nextLong(blacklistLocalCacheTtlMs / 5L + 1L)
                : 0L;
        blacklistLocalCache.put(key, blocked, blacklistLocalCacheTtlMs + jitter, now);
    }

    @Override
    public void blockUser(String userId, String targetUserId) {
        if (userId == null || userId.isBlank() || targetUserId == null || targetUserId.isBlank()) {
            throw new BusinessException(ErrorCode.INVALID_PARAM);
        }
        if (userId.equals(targetUserId)) {
            throw new BusinessException(ErrorCode.INVALID_PARAM);
        }
        blacklistRepository.blockUser(userId, targetUserId);
        evictBlacklistCache(userId, targetUserId);
        friendRealtimeNotifier.blackAdded(userId, targetUserId);
    }

    @Override
    public void unblockUser(String userId, String targetUserId) {
        if (userId == null || targetUserId == null) {
            return;
        }
        blacklistRepository.unblockUser(userId, targetUserId);
        evictBlacklistCache(userId, targetUserId);
        friendRealtimeNotifier.blackDeleted(userId, targetUserId);
    }

    private void evictBlacklistCache(String blockerUserId, String blockedUserId) {
        String key = blockedKey(blockerUserId, blockedUserId);
        blacklistLocalCache.invalidate(key);
        cacheInvalidator.evict(blacklistCache, key);
    }

    @Override
    public List<String> listBlockedUserIds(String userId) {
        if (userId == null) {
            return new ArrayList<>();
        }
        return blacklistRepository.listBlockedUserIds(userId);
    }

    /**
     * 读取单条好友关系，优先命中缓存。
     */
    private Friendship getFriendship(String userId, String friendUserId) {
        String key = friendshipKey(userId, friendUserId);
        Friendship friendship = friendshipCache.getOrLoad(
                key,
                () -> friendshipRepository.find(userId, friendUserId)
        );
        return copyFriendship(friendship);
    }

    /**
     * 好友关系发生变化后，按区域隔离失效双方相关缓存。
     */
    private void evictFriendshipCaches(Set<String> userIds, List<Friendship> friendships) {
        Set<String> detailKeys = friendships.stream()
                .filter(Objects::nonNull)
                .map(friendship -> friendshipKey(friendship.getUserId(), friendship.getFriendId()))
                .collect(Collectors.toCollection(LinkedHashSet::new));
        cacheInvalidator.batch()
                .evictAll(friendListCache, userIds)
                .evictAll(friendshipCache, detailKeys)
                .execute();
    }

    /**
     * 好友申请变化后，按区域隔离失效双方的来向/去向申请列表缓存。
     */
    private void evictRequestCaches(String userId, String friendUserId) {
        cacheInvalidator.batch()
                .evict(incomingRequestCache, userId)
                .evict(outgoingRequestCache, userId)
                .evict(incomingRequestCache, friendUserId)
                .evict(outgoingRequestCache, friendUserId)
                .execute();
    }

    private List<Friendship> copyFriendships(List<Friendship> friendships) {
        if (friendships == null || friendships.isEmpty()) {
            return new ArrayList<>();
        }
        return friendships.stream()
                .map(this::copyFriendship)
                .collect(Collectors.toCollection(ArrayList::new));
    }

    private Friendship copyFriendship(Friendship friendship) {
        if (friendship == null) {
            return null;
        }
        Friendship copy = new Friendship();
        copy.setId(friendship.getId());
        copy.setUserId(friendship.getUserId());
        copy.setFriendId(friendship.getFriendId());
        copy.setRemark(friendship.getRemark());
        copy.setAddSource(friendship.getAddSource());
        copy.setOperatorId(friendship.getOperatorId());
        copy.setPinned(friendship.isPinned());
        copy.setEx(friendship.getEx());
        copy.setCreatedAt(friendship.getCreatedAt());
        return copy;
    }

    private List<FriendRequest> copyRequests(List<FriendRequest> requests) {
        if (requests == null || requests.isEmpty()) {
            return new ArrayList<>();
        }
        return requests.stream()
                .map(this::copyRequest)
                .collect(Collectors.toCollection(ArrayList::new));
    }

    private FriendRequest copyRequest(FriendRequest request) {
        if (request == null) {
            return null;
        }
        FriendRequest copy = new FriendRequest();
        copy.setId(request.getId());
        copy.setFromUserId(request.getFromUserId());
        copy.setToUserId(request.getToUserId());
        copy.setHandleResult(request.getHandleResult());
        copy.setReqMsg(request.getReqMsg());
        copy.setHandlerUserId(request.getHandlerUserId());
        copy.setHandleMsg(request.getHandleMsg());
        copy.setHandleTime(request.getHandleTime());
        copy.setEx(request.getEx());
        copy.setCreateTime(request.getCreateTime());
        copy.setUpdatedAt(request.getUpdatedAt());
        return copy;
    }
}
