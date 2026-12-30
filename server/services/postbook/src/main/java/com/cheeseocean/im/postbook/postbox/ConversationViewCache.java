package com.cheeseocean.im.postbook.postbox;

import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.business.domain.UserConversationSyncPoint;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ReceiveOption;
import com.cheeseocean.im.common.api.message.MessageHistoryQueryService;
import com.cheeseocean.im.common.core.business.repository.ConversationDeliveryPreferenceRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.common.core.cache.CacheInvalidationRegion;
import com.cheeseocean.im.common.core.cache.CacheRegion;
import com.cheeseocean.im.common.core.cache.CacheStore;
import com.cheeseocean.im.common.core.cache.PostCommitCacheInvalidator;
import com.cheeseocean.im.common.core.util.ConversationIdUtil;
import com.cheeseocean.im.postbook.service.permission.ConversationPermissionServiceImpl;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 会话视图读取、实时权限过滤与缓存失效协作者。
 *
 * <p>集中管理 5 个会话相关 {@link CacheRegion}，保证所有视图读取都经过当前归属与群成员事实过滤，
 * 并按 canonical ID 还原防御性副本；写后通过 {@link PostCommitCacheInvalidator} 隔离失效。</p>
 *
 * @author xxxcrel
 */
@Component
public final class ConversationViewCache {

    private static final Duration CACHE_TTL = Duration.ofHours(12);
    private static final Duration NOT_RECEIVE_TTL = Duration.ofSeconds(30);

    private final UserConversationRepository stateRepository;
    private final ConversationDeliveryPreferenceRepository deliveryPreferenceRepository;
    private final UserConversationSyncPointRepository syncPointRepository;
    private final ConversationVisibilityResolver visibilityResolver;
    private final ConversationPermissionServiceImpl accessPermissionService;
    private final PostCommitCacheInvalidator cacheInvalidator;

    @DubboReference(check = false, retries = 0)
    private MessageHistoryQueryService messageHistoryQueryService;

    private final CacheRegion<UserConversation> conversationDetailCache;
    private final CacheRegion<List<String>> conversationIdsCache;
    private final CacheRegion<List<String>> pinnedConversationIdsCache;
    private final CacheRegion<List<String>> notNotifyConversationIdsCache;
    private final CacheRegion<List<String>> conversationNotReceiveUserIdsCache;

    @Autowired
    public ConversationViewCache(
            UserConversationRepository stateRepository,
            ConversationDeliveryPreferenceRepository deliveryPreferenceRepository,
            CacheStore cacheStore,
            ConversationPermissionServiceImpl accessPermissionService,
            PostCommitCacheInvalidator cacheInvalidator,
            ObjectProvider<UserConversationSyncPointRepository> syncPointRepositoryProvider,
            ObjectProvider<ConversationVisibilityResolver> visibilityResolverProvider) {
        this(
                stateRepository,
                deliveryPreferenceRepository,
                cacheStore,
                accessPermissionService,
                cacheInvalidator,
                syncPointRepositoryProvider == null ? null : syncPointRepositoryProvider.getIfAvailable(),
                visibilityResolverProvider == null ? null : visibilityResolverProvider.getIfAvailable(),
                null);
    }

    public ConversationViewCache(
            UserConversationRepository stateRepository,
            ConversationDeliveryPreferenceRepository deliveryPreferenceRepository,
            CacheStore cacheStore,
            ConversationPermissionServiceImpl accessPermissionService,
            PostCommitCacheInvalidator cacheInvalidator) {
        this(
                stateRepository,
                deliveryPreferenceRepository,
                cacheStore,
                accessPermissionService,
                cacheInvalidator,
                (UserConversationSyncPointRepository) null,
                (ConversationVisibilityResolver) null,
                null);
    }

    ConversationViewCache(
            UserConversationRepository stateRepository,
            ConversationDeliveryPreferenceRepository deliveryPreferenceRepository,
            CacheStore cacheStore,
            ConversationPermissionServiceImpl accessPermissionService,
            PostCommitCacheInvalidator cacheInvalidator,
            UserConversationSyncPointRepository syncPointRepository,
            ConversationVisibilityResolver visibilityResolver,
            MessageHistoryQueryService messageHistoryQueryService) {
        this.stateRepository = Objects.requireNonNull(stateRepository, "stateRepository");
        this.deliveryPreferenceRepository = Objects.requireNonNull(
                deliveryPreferenceRepository, "deliveryPreferenceRepository");
        Objects.requireNonNull(cacheStore, "cacheStore");
        this.accessPermissionService = Objects.requireNonNull(accessPermissionService, "accessPermissionService");
        this.cacheInvalidator = Objects.requireNonNull(cacheInvalidator, "cacheInvalidator");
        this.syncPointRepository = syncPointRepository;
        this.visibilityResolver = visibilityResolver;
        this.messageHistoryQueryService = messageHistoryQueryService;
        this.conversationDetailCache = cacheStore.region("im:conv:detail:", UserConversation.class, CACHE_TTL);
        this.conversationIdsCache = cacheStore.listRegion("im:conv:ids:", String.class, CACHE_TTL);
        this.pinnedConversationIdsCache = cacheStore.listRegion("im:conv:pinned:", String.class, CACHE_TTL);
        this.notNotifyConversationIdsCache = cacheStore.listRegion("im:conv:not_notify:", String.class, CACHE_TTL);
        this.conversationNotReceiveUserIdsCache = cacheStore.listRegion(
                "im:conv:not_receive:v2:",
                String.class,
                NOT_RECEIVE_TTL);
    }

    UserConversation getConversation(String ownerUserId, String conversationId) {
        if (!accessPermissionService.canAccess(ownerUserId, conversationId)) {
            return null;
        }
        if (isLogicallyHidden(ownerUserId, conversationId)) {
            return null;
        }
        return authorizedCopy(ownerUserId, conversationId, conversationDetailCache.getOrLoad(
                detailKey(ownerUserId, conversationId),
                () -> stateRepository.findOne(ownerUserId, conversationId)));
    }

    List<UserConversation> getConversations(String ownerUserId, List<String> conversationIds) {
        if (isBlank(ownerUserId) || conversationIds == null || conversationIds.isEmpty()) {
            return new ArrayList<>();
        }
        List<String> dedupedConversationIds = visibleIds(ownerUserId, dedupeConversationIds(conversationIds));
        return loadAuthorizedConversations(ownerUserId, dedupedConversationIds);
    }

    List<UserConversation> getAllConversations(String ownerUserId) {
        if (isBlank(ownerUserId)) {
            return new ArrayList<>();
        }
        List<String> conversationIds = getConversationIds(ownerUserId);
        if (conversationIds.isEmpty()) {
            return new ArrayList<>();
        }
        List<UserConversation> conversations = loadAuthorizedConversations(ownerUserId, conversationIds);
        if (conversations.isEmpty()) {
            return new ArrayList<>();
        }
        return conversations.stream()
                .sorted(Comparator.comparingLong(UserConversation::getUpdatedAt).reversed())
                .collect(Collectors.toCollection(ArrayList::new));
    }

    List<String> getConversationIds(String ownerUserId) {
        if (isBlank(ownerUserId)) {
            return new ArrayList<>();
        }
        List<String> cached = conversationIdsCache.get(ownerUserId);
        if (cached != null) {
            return visibleIds(ownerUserId, cached);
        }
        List<String> loaded = stateRepository.findConversationIds(ownerUserId);
        if (loaded == null) {
            loaded = new ArrayList<>();
        }
        conversationIdsCache.put(ownerUserId, loaded);
        return visibleIds(ownerUserId, loaded);
    }

    long getConversationIdsHash(String ownerUserId) {
        if (isBlank(ownerUserId)) {
            return 0L;
        }
        List<String> ids = new ArrayList<>(getConversationIds(ownerUserId));
        ids.sort(String::compareTo);
        return (long) ids.hashCode() & 0xFFFFFFFFL;
    }

    List<String> getNotNotifyConversationIds(String ownerUserId) {
        if (isBlank(ownerUserId)) {
            return new ArrayList<>();
        }
        List<String> cached = notNotifyConversationIdsCache.get(ownerUserId);
        if (cached != null) {
            return visibleIds(ownerUserId, cached);
        }
        List<String> loaded = stateRepository.findNotNotifyConversationIds(ownerUserId);
        if (loaded == null) {
            loaded = new ArrayList<>();
        }
        notNotifyConversationIdsCache.put(ownerUserId, loaded);
        return visibleIds(ownerUserId, loaded);
    }

    List<String> getPinnedConversationIds(String ownerUserId) {
        if (isBlank(ownerUserId)) {
            return new ArrayList<>();
        }
        List<String> cached = pinnedConversationIdsCache.get(ownerUserId);
        if (cached != null) {
            return visibleIds(ownerUserId, cached);
        }
        List<String> loaded = stateRepository.findPinnedConversationIds(ownerUserId);
        if (loaded == null) {
            loaded = new ArrayList<>();
        }
        pinnedConversationIdsCache.put(ownerUserId, loaded);
        return visibleIds(ownerUserId, loaded);
    }

    int getReceiveOption(String ownerUserId, String conversationId) {
        UserConversation conversation = getConversation(ownerUserId, conversationId);
        return conversation == null ? ReceiveOption.RECEIVE.getCode() : conversation.getReceiveOpt();
    }

    List<String> getOfflinePushUserIds(String conversationId, List<String> candidateUserIds) {
        if (isBlank(conversationId) || candidateUserIds == null || candidateUserIds.isEmpty()) {
            return new ArrayList<>();
        }
        List<String> notReceiveUserIds = conversationNotReceiveUserIdsCache.getOrLoad(
                conversationId,
                () -> deliveryPreferenceRepository.findOfflinePushSuppressedOwnerUserIds(conversationId));
        if (notReceiveUserIds == null) {
            notReceiveUserIds = new ArrayList<>();
        } else {
            notReceiveUserIds = new ArrayList<>(notReceiveUserIds);
        }
        Set<String> notReceiveSet = new HashSet<>(notReceiveUserIds);
        return candidateUserIds.stream()
                .filter(userId -> !notReceiveSet.contains(userId))
                .collect(Collectors.toCollection(ArrayList::new));
    }

    /** 每次读取都按当前成员关系批量过滤可访问会话，并过滤 {@code deleted_seq >= 0} 且无新消息到达的逻辑隐藏会话。 */
    List<String> visibleIds(String ownerUserId, List<String> conversationIds) {
        if (conversationIds == null || conversationIds.isEmpty()) {
            return new ArrayList<>();
        }
        Set<String> allowed = accessPermissionService.filterAccessible(ownerUserId, conversationIds);
        List<String> allowedList = conversationIds.stream()
                .filter(allowed::contains)
                .distinct()
                .collect(Collectors.toCollection(ArrayList::new));
        return filterNotDeleted(ownerUserId, allowedList);
    }

    /** 判断指定会话当前是否因 {@code deleted_seq} 逻辑隐藏（无新消息超过删除水位）。 */
    boolean isLogicallyHidden(String ownerUserId, String conversationId) {
        if (syncPointRepository == null || isBlank(ownerUserId) || isBlank(conversationId)) {
            return false;
        }
        return filterNotDeleted(ownerUserId, List.of(conversationId)).isEmpty();
    }

    /**
     * 检查用户是否存在 {@code deleted_seq >= 0} 且当前已重现（有权限且 {@code visibleMaxSeq > deleted_seq}）
     * 但未出现在本批增量 {@code insert} 集合中的会话。
     */
    boolean hasReappearedDeletedConversationNotIn(String ownerUserId, Set<String> reportedInsertIds) {
        if (syncPointRepository == null || isBlank(ownerUserId)) {
            return false;
        }
        List<UserConversationSyncPoint> syncPoints = syncPointRepository.findByUserId(ownerUserId);
        if (syncPoints == null || syncPoints.isEmpty()) {
            return false;
        }
        List<String> candidateIds = new ArrayList<>();
        for (UserConversationSyncPoint sp : syncPoints) {
            if (sp == null || isBlank(sp.getConversationId()) || sp.getDeletedSeq() < 0L) {
                continue;
            }
            if (reportedInsertIds == null || !reportedInsertIds.contains(sp.getConversationId())) {
                candidateIds.add(sp.getConversationId());
            }
        }
        if (candidateIds.isEmpty()) {
            return false;
        }
        return !visibleIds(ownerUserId, candidateIds).isEmpty();
    }

    private List<String> filterNotDeleted(String ownerUserId, List<String> allowedIds) {
        if (syncPointRepository == null || isBlank(ownerUserId) || allowedIds == null || allowedIds.isEmpty()) {
            return allowedIds == null ? new ArrayList<>() : allowedIds;
        }
        List<UserConversationSyncPoint> syncPoints = syncPointRepository.findByIds(ownerUserId, allowedIds);
        if (syncPoints == null || syncPoints.isEmpty()) {
            return allowedIds;
        }
        Map<String, Long> deletedSeqByConv = new LinkedHashMap<>();
        Map<String, Long> persistedMaxByConv = new HashMap<>();
        for (UserConversationSyncPoint sp : syncPoints) {
            if (sp != null && !isBlank(sp.getConversationId()) && sp.getDeletedSeq() >= 0L) {
                deletedSeqByConv.put(sp.getConversationId(), sp.getDeletedSeq());
                persistedMaxByConv.put(sp.getConversationId(), sp.getMaxSeq());
            }
        }
        if (deletedSeqByConv.isEmpty()) {
            return allowedIds;
        }
        Map<String, ConversationVisibilityResolver.VisibleConversationRange> ranges = visibilityResolver == null
                ? Map.of()
                : visibilityResolver.resolveBatch(
                        ownerUserId,
                        new ArrayList<>(deletedSeqByConv.keySet()),
                        messageHistoryQueryService);
        List<String> visible = new ArrayList<>(allowedIds.size());
        for (String convId : allowedIds) {
            Long deletedSeq = deletedSeqByConv.get(convId);
            if (deletedSeq == null) {
                visible.add(convId);
                continue;
            }
            long visibleMaxSeq;
            if (visibilityResolver != null) {
                ConversationVisibilityResolver.VisibleConversationRange range = ranges.get(convId);
                if (range == null || !range.authorized()) {
                    continue;
                }
                visibleMaxSeq = range.publishedMaxSeq();
            } else {
                visibleMaxSeq = persistedMaxByConv.getOrDefault(convId, 0L);
            }
            if (visibleMaxSeq > deletedSeq) {
                visible.add(convId);
            }
        }
        return visible;
    }

    /** 读取按已授权的 canonical ID 还原防御副本，避免旧视图矛盾 type/target 导致回执误发第三方。 */
    UserConversation authorizedCopy(String ownerUserId, String conversationId, UserConversation source) {
        UserConversation result = copy(source);
        if (result == null) {
            return null;
        }
        result.setOwnerUserId(ownerUserId);
        result.setConversationId(conversationId);
        if (conversationId.startsWith("s:")) {
            result.setChatType(ChatType.PRIVATE.getCode());
            result.setTargetId(ConversationIdUtil.peerUser(conversationId, ownerUserId));
        } else if (conversationId.startsWith("n:")) {
            result.setChatType(ChatType.NOTIFICATION.getCode());
        } else {
            result.setChatType(ChatType.GROUP.getCode());
            result.setTargetId(conversationId.substring(conversationId.startsWith("ng:") ? 3 : 2));
        }
        return result;
    }

    public void evictAfterCommit(EvictPlan plan) {
        if (plan == null || plan.isEmpty()) {
            return;
        }
        cacheInvalidator.batch()
                .evictAll(conversationDetailCache, plan.detailKeys)
                .evictAll(conversationIdsCache, plan.conversationIdsUsers)
                .evictAll(pinnedConversationIdsCache, plan.pinnedUsers)
                .evictAll(notNotifyConversationIdsCache, plan.notNotifyUsers)
                .evictAll(conversationNotReceiveUserIdsCache, plan.notReceiveConversationIds)
                .execute();
    }

    /** 复用统一 {@link PostCommitCacheInvalidator} 隔离执行自定义提交后缓存/状态失效并挂入有界退避重试。 */
    public void evictRegionAfterCommit(CacheInvalidationRegion region, String key) {
        cacheInvalidator.evict(region, key);
    }

    private List<UserConversation> loadAuthorizedConversations(String ownerUserId, List<String> authorizedIds) {
        if (authorizedIds.isEmpty()) {
            return new ArrayList<>();
        }
        Map<String, String> keyToConversationId = new LinkedHashMap<>();
        for (String conversationId : authorizedIds) {
            keyToConversationId.put(detailKey(ownerUserId, conversationId), conversationId);
        }
        Map<String, UserConversation> cached = conversationDetailCache.getAll(keyToConversationId.keySet());
        Map<String, UserConversation> resolved = new HashMap<>();
        if (cached != null) {
            resolved.putAll(cached);
        }

        List<String> misses = keyToConversationId.keySet().stream()
                .filter(key -> !resolved.containsKey(key))
                .map(keyToConversationId::get)
                .collect(Collectors.toCollection(ArrayList::new));
        if (!misses.isEmpty()) {
            List<UserConversation> loaded = stateRepository.findByIds(ownerUserId, misses);
            Map<String, UserConversation> loadedMap = loaded.stream()
                    .collect(Collectors.toMap(
                            conversation -> detailKey(ownerUserId, conversation.getConversationId()),
                            conversation -> conversation,
                            (left, right) -> left,
                            LinkedHashMap::new));
            if (!loadedMap.isEmpty()) {
                conversationDetailCache.putAll(loadedMap);
                resolved.putAll(loadedMap);
            }
        }

        return authorizedIds.stream()
                .map(conversationId -> resolved.get(detailKey(ownerUserId, conversationId)))
                .filter(Objects::nonNull)
                .map(conversation -> authorizedCopy(ownerUserId, conversation.getConversationId(), conversation))
                .collect(Collectors.toCollection(ArrayList::new));
    }

    private String detailKey(String ownerUserId, String conversationId) {
        return ownerUserId + ":" + conversationId;
    }

    private List<String> dedupeConversationIds(List<String> conversationIds) {
        return conversationIds.stream()
                .filter(conversationId -> conversationId != null && !conversationId.isBlank())
                .collect(Collectors.collectingAndThen(
                        Collectors.toCollection(LinkedHashSet::new),
                        ArrayList::new));
    }

    private boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private UserConversation copy(UserConversation state) {
        if (state == null) {
            return null;
        }
        UserConversation copy = new UserConversation();
        copy.setOwnerUserId(state.getOwnerUserId());
        copy.setConversationId(state.getConversationId());
        copy.setChatType(state.getChatType());
        copy.setTargetId(state.getTargetId());
        copy.setReceiveOpt(state.getReceiveOpt());
        copy.setUnreadCount(state.getUnreadCount());
        copy.setPinned(state.isPinned());
        copy.setAttachedInfo(state.getAttachedInfo());
        copy.setGroupAtType(state.getGroupAtType());
        copy.setAutoCleanup(state.isAutoCleanup());
        copy.setCleanupCycle(state.getCleanupCycle());
        copy.setLatestCleanupTime(state.getLatestCleanupTime());
        copy.setCreatedAt(state.getCreatedAt());
        copy.setUpdatedAt(state.getUpdatedAt());
        return copy;
    }

    /** 一次写操作涉及的缓存失效集合。 */
    public static final class EvictPlan {
        private final Set<String> detailKeys = new LinkedHashSet<>();
        private final Set<String> conversationIdsUsers = new LinkedHashSet<>();
        private final Set<String> pinnedUsers = new LinkedHashSet<>();
        private final Set<String> notNotifyUsers = new LinkedHashSet<>();
        private final Set<String> notReceiveConversationIds = new LinkedHashSet<>();

        public void addDetail(String ownerUserId, String conversationId) {
            detailKeys.add(ownerUserId + ":" + conversationId);
        }

        public void addConversationIdsUser(String userId) {
            conversationIdsUsers.add(userId);
        }

        public void addPinnedUser(String userId) {
            pinnedUsers.add(userId);
        }

        public void addNotNotifyUser(String userId) {
            notNotifyUsers.add(userId);
        }

        public void addNotReceiveConversation(String conversationId) {
            notReceiveConversationIds.add(conversationId);
        }

        /** 死锁重试开启新事务前清空上一轮未提交计划，避免失效集合残留。 */
        public void clear() {
            detailKeys.clear();
            conversationIdsUsers.clear();
            pinnedUsers.clear();
            notNotifyUsers.clear();
            notReceiveConversationIds.clear();
        }

        public boolean isEmpty() {
            return detailKeys.isEmpty()
                    && conversationIdsUsers.isEmpty()
                    && pinnedUsers.isEmpty()
                    && notNotifyUsers.isEmpty()
                    && notReceiveConversationIds.isEmpty();
        }
    }
}
