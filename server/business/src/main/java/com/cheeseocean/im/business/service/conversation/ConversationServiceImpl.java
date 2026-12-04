package com.cheeseocean.im.business.service.conversation;

import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.business.domain.ConversationVersionLog;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.dto.conversation.ConversationIncrementalSyncResult;
import com.cheeseocean.im.common.api.dto.conversation.SetConversationRequest;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ConversationVersionOperation;
import com.cheeseocean.im.common.api.enums.ReceiveOption;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.business.service.permission.ConversationPermissionServiceImpl;
import com.cheeseocean.im.common.core.cache.CacheRegion;
import com.cheeseocean.im.common.core.cache.CacheStore;
import com.cheeseocean.im.common.core.business.repository.ConversationVersionLogRepository;
import com.cheeseocean.im.common.core.business.repository.ConversationDeliveryPreferenceRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationRepository;
import com.cheeseocean.im.common.core.util.ConversationIdUtil;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.time.Duration;
import java.util.stream.Collectors;

/**
 * 会话统一服务实现。
 *
 * <p>统一承载会话查询、会话创建和会话配置更新，
 * 并在内部完成会话相关类型化远端缓存的读穿透与批量失效。
 */
@Service
@DubboService
public class ConversationServiceImpl implements ConversationService {

    private static final Duration CACHE_TTL = Duration.ofHours(12);
    private static final int VERSION_SYNC_LIMIT = 200;

    private final UserConversationRepository stateRepository;
    private final ConversationVersionLogRepository versionLogRepository;
    private final ConversationDeliveryPreferenceRepository deliveryPreferenceRepository;
    private final ConversationPermissionServiceImpl accessPermissionService;
    /**
     * 单条会话配置缓存。
     * key: ownerUserId:conversationId
     */
    private final CacheRegion<UserConversation> conversationDetailCache;

    /**
     * 用户会话 ID 列表缓存。
     */
    private final CacheRegion<List<String>> conversationIdsCache;

    /**
     * 用户会话 ID 列表 hash 缓存。
     */
    private final CacheRegion<Long> conversationIdsHashCache;

    /**
     * 用户置顶会话 ID 列表缓存。
     */
    private final CacheRegion<List<String>> pinnedConversationIdsCache;

    /**
     * 用户免提醒会话 ID 列表缓存。
     */
    private final CacheRegion<List<String>> notNotifyConversationIdsCache;

    /**
     * 会话下不接收消息的用户 ID 列表缓存。
     */
    private final CacheRegion<List<String>> conversationNotReceiveUserIdsCache;

    public ConversationServiceImpl(UserConversationRepository stateRepository,
                                   ConversationVersionLogRepository versionLogRepository,
                                   ConversationDeliveryPreferenceRepository deliveryPreferenceRepository,
                                   CacheStore cacheStore,
                                   ConversationPermissionServiceImpl accessPermissionService) {
        this.stateRepository = stateRepository;
        this.versionLogRepository = versionLogRepository;
        this.deliveryPreferenceRepository = deliveryPreferenceRepository;
        this.accessPermissionService = accessPermissionService;
        this.conversationDetailCache = cacheStore.region("im:conv:detail:", UserConversation.class, CACHE_TTL);
        this.conversationIdsCache = cacheStore.listRegion("im:conv:ids:", String.class, CACHE_TTL);
        this.conversationIdsHashCache = cacheStore.region("im:conv:ids_hash:", Long.class, CACHE_TTL);
        this.pinnedConversationIdsCache = cacheStore.listRegion("im:conv:pinned:", String.class, CACHE_TTL);
        this.notNotifyConversationIdsCache = cacheStore.listRegion("im:conv:not_notify:", String.class, CACHE_TTL);
        this.conversationNotReceiveUserIdsCache = cacheStore.listRegion(
                "im:conv:not_receive:v2:",
                String.class,
                Duration.ofSeconds(30));
    }

    @Override
    /**
     * 单条会话读取走 detail cache 读穿透，避免频繁击穿仓储层。
     */
    public UserConversation getConversation(String ownerUserId, String conversationId) {
        if (!accessPermissionService.canAccess(ownerUserId, conversationId)) {
            return null;
        }
        return authorizedCopy(ownerUserId, conversationId, conversationDetailCache.getOrLoad(
                detailKey(ownerUserId, conversationId),
                () -> stateRepository.findOne(ownerUserId, conversationId)
        ));
    }

    @Override
    /**
     * 批量会话读取优先命中缓存，未命中的部分再批量回源并回填缓存。
     */
    public List<UserConversation> getConversations(String ownerUserId, List<String> conversationIds) {
        if (isBlank(ownerUserId) || conversationIds == null || conversationIds.isEmpty()) {
            return new ArrayList<>();
        }
        List<String> dedupedConversationIds = visibleIds(ownerUserId, dedupeConversationIds(conversationIds));
        return loadAuthorizedConversations(ownerUserId, dedupedConversationIds);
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
                            LinkedHashMap::new
                    ));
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

    @Override
    /**
     * 全量会话查询复用“会话 ID 列表 + 单条详情”两级缓存，避免缓存整份大列表对象。
     */
    public List<UserConversation> getAllConversations(String ownerUserId) {
        if (isBlank(ownerUserId)) {
            return new ArrayList<>();
        }
        List<String> conversationIds = getConversationIds(ownerUserId);
        if (conversationIds.isEmpty()) {
            return new ArrayList<>();
        }
        // conversationIds 已经过实时权限过滤，直接加载详情，避免一次全量拉取重复校验两遍权限。
        List<UserConversation> conversations = loadAuthorizedConversations(ownerUserId, conversationIds);
        if (conversations.isEmpty()) {
            return new ArrayList<>();
        }
        return conversations.stream()
                .sorted(Comparator.comparingLong(UserConversation::getUpdatedAt).reversed())
                .collect(Collectors.toCollection(ArrayList::new));
    }

    @Override
    /**
     * 会话 ID 列表是会话列表同步的基础缓存项。
     */
    public List<String> getConversationIds(String ownerUserId) {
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

    @Override
    /**
     * hash 由排序后的会话 ID 列表计算，保证同一集合在不同读取顺序下结果一致。
     */
    public long getConversationIdsHash(String ownerUserId) {
        if (isBlank(ownerUserId)) {
            return 0L;
        }
        // 成员退出不会必然更新视图缓存；hash 必须按本次授权后的列表计算，不能复用旧正授权快照。
        List<String> ids = new ArrayList<>(getConversationIds(ownerUserId));
        ids.sort(String::compareTo);
        long hash = (long) ids.hashCode() & 0xFFFFFFFFL;
        conversationIdsHashCache.put(ownerUserId, hash);
        return hash;
    }

    @Override
    /**
     * 免提醒会话 ID 列表单独缓存，避免会话列表和消息链路重复扫描用户会话表。
     */
    public List<String> getNotNotifyConversationIds(String ownerUserId) {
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

    @Override
    /**
     * 置顶会话 ID 列表单独缓存，便于客户端快速恢复置顶排序。
     */
    public List<String> getPinnedConversationIds(String ownerUserId) {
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

    @Override
    public ConversationIncrementalSyncResult syncConversations(String ownerUserId, String versionId, long version, long idHash) {
        ConversationIncrementalSyncResult result = new ConversationIncrementalSyncResult();
        if (isBlank(ownerUserId)) {
            result.setFull(true);
            return result;
        }

        ConversationVersionLog latest = versionLogRepository.findLatest(ownerUserId).orElse(null);
        long currentHash = getConversationIdsHash(ownerUserId);
        result.setIdHash(currentHash);
        if (latest != null) {
            result.setVersionId(latest.getVersionId());
            result.setVersion(latest.getVersion());
        }

        if (latest == null || isBlank(versionId) || !Objects.equals(latest.getVersionId(), versionId) || version > latest.getVersion()) {
            fillFullSync(ownerUserId, result);
            return result;
        }
        if (version == latest.getVersion()) {
            result.setFull(false);
            return result;
        }

        ConversationVersionLog earliest = versionLogRepository.findEarliest(ownerUserId, versionId).orElse(null);
        if (earliest == null || version < earliest.getVersion() - 1L) {
            // TTL 已删除客户端游标后的首段日志时，必须回退全量，不能返回不完整增量。
            fillFullSync(ownerUserId, result);
            return result;
        }

        List<ConversationVersionLog> logs = versionLogRepository.findAfter(ownerUserId, versionId, version, VERSION_SYNC_LIMIT);
        if (logs.size() >= VERSION_SYNC_LIMIT) {
            fillFullSync(ownerUserId, result);
            return result;
        }
        fillIncrementalSync(ownerUserId, logs, result);
        return result;
    }

    @Override
    /**
     * 接收选项直接复用会话详情缓存，不单独维护字段级缓存副本。
     */
    public int getReceiveOption(String ownerUserId, String conversationId) {
        UserConversation conversation = getConversation(ownerUserId, conversationId);
        return conversation == null ? ReceiveOption.RECEIVE.getCode() : conversation.getReceiveOpt();
    }

    @Override
    /**
     * 离线推送过滤依赖会话级 not-receive 用户集合缓存，适合高频复用。
     */
    public List<String> getOfflinePushUserIds(String conversationId, List<String> candidateUserIds) {
        if (isBlank(conversationId) || candidateUserIds == null || candidateUserIds.isEmpty()) {
            return new ArrayList<>();
        }
        List<String> notReceiveUserIds = conversationNotReceiveUserIdsCache.getOrLoad(
                conversationId,
                () -> deliveryPreferenceRepository.findBlockedOwnerUserIds(conversationId)
        );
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

    @Override
    @Transactional
    /**
     * 单聊创建时为双方初始化用户维度会话记录；通知会话只为接收方创建。
     */
    public void createSingleChatConversation(String senderId, String recvId, String conversationId, int conversationType) {
        ConversationCacheEvictPlan plan = new ConversationCacheEvictPlan();
        if (conversationType == ChatType.PRIVATE.getCode()) {
            createParticipantConversation(buildExplicitState(senderId, conversationId, conversationType, recvId), plan);
            createParticipantConversation(buildExplicitState(recvId, conversationId, conversationType, senderId), plan);
        } else {
            createParticipantConversation(buildExplicitState(recvId, conversationId, conversationType, senderId), plan);
        }
        evictAfterCommit(plan);
    }

    @Override
    @Transactional
    /**
     * 群会话创建只为缺失会话记录的成员补建用户会话。
     * 已存在记录的成员保持原个性化配置不变。
     */
    public void createGroupChatConversations(String groupId, String conversationId, List<String> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return;
        }
        List<String> dedupedUserIds = userIds.stream()
                .filter(userId -> userId != null && !userId.isBlank())
                .collect(Collectors.collectingAndThen(
                        Collectors.toCollection(LinkedHashSet::new),
                        ArrayList::new
                ));
        if (dedupedUserIds.isEmpty()) {
            return;
        }
        List<String> existingUserIds = stateRepository.findExistingOwnerUserIds(dedupedUserIds, conversationId);
        Set<String> existingUserIdSet = new HashSet<>(existingUserIds);
        ConversationCacheEvictPlan plan = new ConversationCacheEvictPlan();
        for (String userId : dedupedUserIds) {
            if (existingUserIdSet.contains(userId)) {
                continue;
            }
            createParticipantConversation(
                    buildExplicitState(userId, conversationId, ChatType.GROUP.getCode(), groupId),
                    plan
            );
        }
        evictAfterCommit(plan);
    }

    @Override
    @Transactional
    /**
     * 配置写入只更新已有且当前授权的视图，创建会话由消息/群业务入口负责。
     * 批量请求在任何副作用前整体预检，避免单机无事务模式下写入部分未授权偏好。
     * 这里只维护用户会话元数据，不负责推进 seq 同步位点。
     */
    public void setConversations(List<String> userIds, SetConversationRequest request) {
        if (userIds == null || userIds.isEmpty() || request == null || isBlank(request.getConversationId())) {
            throw new BusinessException(ErrorCode.INVALID_PARAM);
        }
        List<String> owners = new ArrayList<>(new LinkedHashSet<>(userIds));
        for (String userId : owners) {
            if (!accessPermissionService.canAccess(userId, request.getConversationId())) {
                throw new BusinessException(ErrorCode.CONVERSATION_ACCESS_DENIED);
            }
            UserConversation existing = stateRepository.findOne(userId, request.getConversationId());
            if (existing == null) {
                throw new BusinessException(ErrorCode.CONVERSATION_ACCESS_DENIED);
            }
            existing = authorizedCopy(userId, request.getConversationId(), existing);
            if ((request.getConversationType() != 0 && request.getConversationType() != existing.getChatType())
                    || (!isBlank(request.getTargetId()) && !Objects.equals(request.getTargetId(), existing.getTargetId()))) {
                throw new BusinessException(ErrorCode.INVALID_PARAM);
            }
        }
        if (request.getRecvMsgOpt() != null) {
            try {
                ReceiveOption.fromCode(request.getRecvMsgOpt());
            } catch (IllegalArgumentException exception) {
                throw new BusinessException(ErrorCode.INVALID_PARAM);
            }
        }
        Map<String, Object> fields = buildUpdateFields(request);
        ConversationCacheEvictPlan plan = new ConversationCacheEvictPlan();
        if (request.getRecvMsgOpt() != null) {
            deliveryPreferenceRepository.setReceiveOptions(
                    owners, request.getConversationId(), request.getRecvMsgOpt());
        }
        for (String userId : owners) {
            if (!fields.isEmpty()) {
                stateRepository.updateFields(userId, request.getConversationId(), fields);
            }
            versionLogRepository.append(
                    userId,
                    request.getConversationId(),
                    ConversationVersionOperation.UPDATE
            );
            plan.addDetail(userId, request.getConversationId());
            plan.addConversationIdsUser(userId);
            plan.addConversationIdsHashUser(userId);
            if (request.getPinned() != null) {
                plan.addPinnedUser(userId);
            }
            if (request.getRecvMsgOpt() != null) {
                plan.addNotNotifyUser(userId);
                plan.addNotReceiveConversation(request.getConversationId());
            }
        }
        evictAfterCommit(plan);
    }

    @Override
    @Transactional
    public void deleteConversation(String ownerUserId, String conversationId) {
        if (isBlank(ownerUserId) || isBlank(conversationId)) {
            return;
        }
        stateRepository.delete(ownerUserId, conversationId);
        deliveryPreferenceRepository.remove(ownerUserId, conversationId);
        versionLogRepository.append(ownerUserId, conversationId, ConversationVersionOperation.DELETE);
        ConversationCacheEvictPlan plan = new ConversationCacheEvictPlan();
        plan.addDetail(ownerUserId, conversationId);
        plan.addConversationIdsUser(ownerUserId);
        plan.addConversationIdsHashUser(ownerUserId);
        plan.addPinnedUser(ownerUserId);
        plan.addNotNotifyUser(ownerUserId);
        plan.addNotReceiveConversation(conversationId);
        evictAfterCommit(plan);
    }

    /**
     * 初始化单个用户在该会话下的基础状态，并登记相关缓存失效计划。
     * 这里不写用户 seq 位点，避免在建会话时伪造 0L 的 maxSeq。
     */
    private void createParticipantConversation(UserConversation conversation, ConversationCacheEvictPlan plan) {
        UserConversation existing = stateRepository.findOne(conversation.getOwnerUserId(), conversation.getConversationId());
        if (existing != null) {
            return;
        }
        stateRepository.createIfAbsent(conversation);
        versionLogRepository.append(
                conversation.getOwnerUserId(),
                conversation.getConversationId(),
                ConversationVersionOperation.INSERT
        );
        plan.addDetail(conversation.getOwnerUserId(), conversation.getConversationId());
        plan.addConversationIdsUser(conversation.getOwnerUserId());
        plan.addConversationIdsHashUser(conversation.getOwnerUserId());
        plan.addNotReceiveConversation(conversation.getConversationId());
    }

    private void fillFullSync(String ownerUserId, ConversationIncrementalSyncResult result) {
        result.setFull(true);
        List<UserConversation> conversations = stateRepository.findAll(ownerUserId);
        if (conversations == null || conversations.isEmpty()) {
            result.setInsert(new ArrayList<>());
        } else {
            List<String> allIds = conversations.stream()
                    .filter(Objects::nonNull)
                    .map(UserConversation::getConversationId)
                    .toList();
            Set<String> allowed = accessPermissionService.filterAccessible(ownerUserId, allIds);
            result.setInsert(conversations.stream()
                    .filter(conversation -> conversation != null && allowed.contains(conversation.getConversationId()))
                    .map(conversation -> authorizedCopy(ownerUserId, conversation.getConversationId(), conversation))
                    .collect(Collectors.toCollection(ArrayList::new)));
        }
        result.setUpdate(new ArrayList<>());
        result.setDelete(new ArrayList<>());
    }

    private void fillIncrementalSync(String ownerUserId,
                                     List<ConversationVersionLog> logs,
                                     ConversationIncrementalSyncResult result) {
        result.setFull(false);
        if (logs == null || logs.isEmpty()) {
            return;
        }
        Map<String, ConversationVersionOperation> lastOperationByConversation = new LinkedHashMap<>();
        Set<String> readStateChangedConversationIds = new LinkedHashSet<>();
        for (ConversationVersionLog log : logs) {
            if (log != null && !isBlank(log.getConversationId()) && log.getOperation() != null) {
                if (log.getOperation() == ConversationVersionOperation.READ_STATE_UPDATED) {
                    readStateChangedConversationIds.add(log.getConversationId());
                    continue;
                }
                lastOperationByConversation.put(log.getConversationId(), log.getOperation());
            }
        }
        result.setReadStateChangedConversationIds(visibleIds(ownerUserId, new ArrayList<>(readStateChangedConversationIds)));
        List<String> upsertIds = lastOperationByConversation.entrySet().stream()
                .filter(entry -> entry.getValue() != ConversationVersionOperation.DELETE)
                .map(Map.Entry::getKey)
                .collect(Collectors.toCollection(ArrayList::new));
        Map<String, UserConversation> current = stateRepository.findByIds(ownerUserId, upsertIds).stream()
                .collect(Collectors.toMap(
                        UserConversation::getConversationId,
                        conversation -> conversation,
                        (left, right) -> left,
                        LinkedHashMap::new
                ));
        Set<String> allowedUpserts = accessPermissionService.filterAccessible(ownerUserId, current.keySet());
        for (Map.Entry<String, ConversationVersionOperation> entry : lastOperationByConversation.entrySet()) {
            String conversationId = entry.getKey();
            ConversationVersionOperation operation = entry.getValue();
            if (operation == ConversationVersionOperation.DELETE) {
                result.getDelete().add(conversationId);
                continue;
            }
            UserConversation conversation = current.get(conversationId);
            if (conversation == null || !allowedUpserts.contains(conversationId)) {
                result.getDelete().add(conversationId);
                continue;
            }
            conversation = authorizedCopy(ownerUserId, conversationId, conversation);
            if (operation == ConversationVersionOperation.INSERT) {
                result.getInsert().add(conversation);
            } else {
                result.getUpdate().add(conversation);
            }
        }
    }

    /**
     * 构造写库所需的最小会话对象。
     */
    private UserConversation buildExplicitState(String ownerUserId, String conversationId, int conversationType, String targetId) {
        UserConversation state = new UserConversation();
        state.setOwnerUserId(ownerUserId);
        state.setConversationId(conversationId);
        state.setChatType(conversationType);
        state.setTargetId(targetId);
        return state;
    }

    /** 每次读取都按当前成员事实批量过滤，兼容库中和缓存中残留的旧伪视图同时避免 N+1 查询。 */
    private List<String> visibleIds(String ownerUserId, List<String> conversationIds) {
        if (conversationIds == null || conversationIds.isEmpty()) {
            return new ArrayList<>();
        }
        Set<String> allowed = accessPermissionService.filterAccessible(ownerUserId, conversationIds);
        return conversationIds.stream()
                .filter(allowed::contains)
                .distinct()
                .collect(Collectors.toCollection(ArrayList::new));
    }

    /** 旧设置入口可写入矛盾的 type/target；读取按已授权的 canonical ID 还原，避免回执误发第三方。 */
    private UserConversation authorizedCopy(String ownerUserId, String conversationId, UserConversation source) {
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

    /**
     * 只收集本次请求真正需要更新的字段，避免覆盖未传字段。
     */
    private Map<String, Object> buildUpdateFields(SetConversationRequest request) {
        Map<String, Object> fields = new HashMap<>();
        if (request.getRecvMsgOpt() != null) {
            fields.put("receiveOpt", request.getRecvMsgOpt());
        }
        if (request.getPinned() != null) {
            fields.put("pinned", request.getPinned());
        }
        if (request.getAttachedInfo() != null) {
            fields.put("attachedInfo", request.getAttachedInfo());
        }
        return fields;
    }

    /**
     * 若当前存在事务，则在事务提交后统一删缓存；否则立即失效。
     */
    private void evictAfterCommit(ConversationCacheEvictPlan plan) {
        if (plan.isEmpty()) {
            return;
        }
        Runnable task = () -> {
            removeKeys(conversationDetailCache, plan.detailKeys);
            removeKeys(conversationIdsCache, plan.conversationIdsUsers);
            removeKeys(conversationIdsHashCache, plan.conversationIdsHashUsers);
            removeKeys(pinnedConversationIdsCache, plan.pinnedUsers);
            removeKeys(notNotifyConversationIdsCache, plan.notNotifyUsers);
            removeKeys(conversationNotReceiveUserIdsCache, plan.notReceiveConversationIds);
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    task.run();
                }
            });
        } else {
            task.run();
        }
    }

    /**
     * 批量移除指定缓存键。
     */
    private <T> void removeKeys(CacheRegion<T> cache, Set<String> keys) {
        if (keys.isEmpty()) {
            return;
        }
        cache.evictAll(keys);
    }

    /**
     * 统一的 detail cache key 格式。
     */
    private String detailKey(String ownerUserId, String conversationId) {
        return ownerUserId + ":" + conversationId;
    }

    /**
     * 去重并过滤空白会话 ID，避免批量缓存/批量查询出现脏键。
     */
    private List<String> dedupeConversationIds(List<String> conversationIds) {
        return conversationIds.stream()
                .filter(conversationId -> conversationId != null && !conversationId.isBlank())
                .collect(Collectors.collectingAndThen(
                        Collectors.toCollection(LinkedHashSet::new),
                        ArrayList::new
                ));
    }

    /**
     * 统一空白字符串判断。
     */
    private boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    /**
     * 返回防御性副本，避免调用方直接修改缓存中的对象实例。
     */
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

    /**
     * 一次写操作涉及的缓存失效集合。
     */
    private static final class ConversationCacheEvictPlan {
        private final Set<String> detailKeys = new LinkedHashSet<>();
        private final Set<String> conversationIdsUsers = new LinkedHashSet<>();
        private final Set<String> conversationIdsHashUsers = new LinkedHashSet<>();
        private final Set<String> pinnedUsers = new LinkedHashSet<>();
        private final Set<String> notNotifyUsers = new LinkedHashSet<>();
        private final Set<String> notReceiveConversationIds = new LinkedHashSet<>();

        /** 记录单条会话详情缓存键。 */
        void addDetail(String ownerUserId, String conversationId) {
            detailKeys.add(ownerUserId + ":" + conversationId);
        }

        /** 记录需要失效会话 ID 列表缓存的用户。 */
        void addConversationIdsUser(String userId) {
            conversationIdsUsers.add(userId);
        }

        /** 记录需要失效会话 ID hash 缓存的用户。 */
        void addConversationIdsHashUser(String userId) {
            conversationIdsHashUsers.add(userId);
        }

        /** 记录需要失效置顶列表缓存的用户。 */
        void addPinnedUser(String userId) {
            pinnedUsers.add(userId);
        }

        /** 记录需要失效免提醒列表缓存的用户。 */
        void addNotNotifyUser(String userId) {
            notNotifyUsers.add(userId);
        }

        /** 记录需要失效不接收用户列表缓存的会话。 */
        void addNotReceiveConversation(String conversationId) {
            notReceiveConversationIds.add(conversationId);
        }

        /** 判断本次写操作是否真的涉及缓存失效。 */
        boolean isEmpty() {
            return detailKeys.isEmpty()
                    && conversationIdsUsers.isEmpty()
                    && conversationIdsHashUsers.isEmpty()
                    && pinnedUsers.isEmpty()
                    && notNotifyUsers.isEmpty()
                    && notReceiveConversationIds.isEmpty();
        }
    }
}
