package com.cheeseocean.im.postbook.service.conversation;

import com.cheeseocean.im.common.api.business.domain.Group;
import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.business.domain.UserConversationSyncPoint;
import com.cheeseocean.im.common.api.dto.conversation.EnsureSingleConversationRequest;
import com.cheeseocean.im.common.api.dto.conversation.MemberVersionRange;
import com.cheeseocean.im.common.api.dto.conversation.SeqRangeRequest;
import com.cheeseocean.im.common.api.dto.conversation.SetConversationRequest;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ConversationVersionOperation;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.enums.GroupStatusEnum;
import com.cheeseocean.im.common.api.enums.GroupTypeEnum;
import com.cheeseocean.im.common.api.enums.ReceiveOption;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.api.message.MessageHistoryQueryService;
import com.cheeseocean.im.common.core.business.repository.ConversationDeliveryPreferenceRepository;
import com.cheeseocean.im.common.core.business.repository.ConversationVersionLogRepository;
import com.cheeseocean.im.common.core.business.repository.ConversationVersionLogRepository.VersionLogEntry;
import com.cheeseocean.im.common.core.business.repository.GroupMemberEpochRepository;
import com.cheeseocean.im.common.core.business.repository.GroupRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationRepository.ConversationKey;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.common.core.business.transaction.PersistenceTransactionExecutor;
import com.cheeseocean.im.common.core.cache.CacheRegion;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.common.core.util.ConversationIdUtil;
import com.cheeseocean.im.postbook.service.permission.ConversationPermissionServiceImpl;
import org.apache.dubbo.config.annotation.DubboReference;
import org.slf4j.Logger;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * 会话视图生命周期与配置写路径协作者。
 *
 * <p>职责边界：
 * <ul>
 *     <li>消息驱动建会话（{@link #ensureSingleChatConversations} / {@link #ensureGroupChatConversations}）：
 *         强制校验 {@code triggerSeq > 0}，按明确删除边界与清空边界 {@code max(deleted_seq, min_seq)} 判定，
 *         并在本地事务内通过 {@code sync_point} 行锁串行化并发删除与创建；</li>
 *     <li>显式建群/入群视图维护（{@link #createGroupConversationsInCurrentTransaction}）：
 *         供 {@code postbook} 群成员领域服务在同一本地事务内调用，无 Dubbo 自调用，不覆盖已有成员配置；</li>
 *     <li>删除会话（{@link #deleteConversation}）：仅使用该用户自身可证明进度单调落盘 {@code deleted_seq}
 *         （绝不读取全局 {@code conv:maxSeq}，绝不修改 {@code max_seq}），提交前预写 {@code DEL:*} 阻断并发回写，
 *         提交后经 {@code PostCommitCacheInvalidator} 写入 {@code D:*} 并有界重试；</li>
 *     <li>同步期自愈（{@link #reconcileMissingViewsForUser}）：在会话同步入口依据数据库持久化事实
 *         {@code max_seq > max(deleted_seq, min_seq)} 补建因陈旧 Redis 就绪标记漏建的视图。</li>
 * </ul>
 *
 * @author xxxcrel
 */
@Component
public class ConversationSettingsMutationService {

    private static final Logger log = CommonLoggers.POSTBOOK;
    private static final int MAX_SYNC_RECONCILE_LIMIT = 200;
    private static final int MAX_SYNC_RECONCILE_PAGES = 2;

    private final UserConversationRepository stateRepository;
    private final ConversationVersionLogRepository versionLogRepository;
    private final ConversationDeliveryPreferenceRepository deliveryPreferenceRepository;
    private final UserConversationSyncPointRepository syncPointRepository;
    private final GroupRepository groupRepository;
    private final GroupMemberEpochRepository groupMemberEpochRepository;
    private final ConversationStateStore conversationStateStore;
    private final ConversationPermissionServiceImpl accessPermissionService;
    private final PersistenceTransactionExecutor transactionExecutor;
    private final ConversationViewCache viewCache;
    private final CacheRegion<String> viewReadyInvalidationRegion;

    @DubboReference(check = false, retries = 0)
    private MessageHistoryQueryService messageHistoryQueryService;

    @Autowired
    public ConversationSettingsMutationService(
            UserConversationRepository stateRepository,
            ConversationVersionLogRepository versionLogRepository,
            ConversationDeliveryPreferenceRepository deliveryPreferenceRepository,
            UserConversationSyncPointRepository syncPointRepository,
            GroupRepository groupRepository,
            ObjectProvider<GroupMemberEpochRepository> groupMemberEpochRepositoryProvider,
            ConversationStateStore conversationStateStore,
            ConversationPermissionServiceImpl accessPermissionService,
            PersistenceTransactionExecutor transactionExecutor,
            ConversationViewCache viewCache) {
        this(
                stateRepository,
                versionLogRepository,
                deliveryPreferenceRepository,
                syncPointRepository,
                groupRepository,
                groupMemberEpochRepositoryProvider == null ? null : groupMemberEpochRepositoryProvider.getIfAvailable(),
                conversationStateStore,
                accessPermissionService,
                transactionExecutor,
                viewCache,
                null);
    }

    public ConversationSettingsMutationService(
            UserConversationRepository stateRepository,
            ConversationVersionLogRepository versionLogRepository,
            ConversationDeliveryPreferenceRepository deliveryPreferenceRepository,
            UserConversationSyncPointRepository syncPointRepository,
            GroupRepository groupRepository,
            ConversationStateStore conversationStateStore,
            ConversationPermissionServiceImpl accessPermissionService,
            PersistenceTransactionExecutor transactionExecutor,
            ConversationViewCache viewCache) {
        this(
                stateRepository,
                versionLogRepository,
                deliveryPreferenceRepository,
                syncPointRepository,
                groupRepository,
                (GroupMemberEpochRepository) null,
                conversationStateStore,
                accessPermissionService,
                transactionExecutor,
                viewCache,
                null);
    }

    ConversationSettingsMutationService(
            UserConversationRepository stateRepository,
            ConversationVersionLogRepository versionLogRepository,
            ConversationDeliveryPreferenceRepository deliveryPreferenceRepository,
            UserConversationSyncPointRepository syncPointRepository,
            GroupRepository groupRepository,
            GroupMemberEpochRepository groupMemberEpochRepository,
            ConversationStateStore conversationStateStore,
            ConversationPermissionServiceImpl accessPermissionService,
            PersistenceTransactionExecutor transactionExecutor,
            ConversationViewCache viewCache,
            MessageHistoryQueryService messageHistoryQueryService) {
        this.stateRepository = Objects.requireNonNull(stateRepository, "stateRepository");
        this.versionLogRepository = Objects.requireNonNull(versionLogRepository, "versionLogRepository");
        this.deliveryPreferenceRepository = Objects.requireNonNull(
                deliveryPreferenceRepository, "deliveryPreferenceRepository");
        this.syncPointRepository = Objects.requireNonNull(syncPointRepository, "syncPointRepository");
        this.groupRepository = Objects.requireNonNull(groupRepository, "groupRepository");
        this.groupMemberEpochRepository = groupMemberEpochRepository;
        this.conversationStateStore = Objects.requireNonNull(conversationStateStore, "conversationStateStore");
        this.accessPermissionService = Objects.requireNonNull(accessPermissionService, "accessPermissionService");
        this.transactionExecutor = Objects.requireNonNull(transactionExecutor, "transactionExecutor");
        this.viewCache = Objects.requireNonNull(viewCache, "viewCache");
        this.viewReadyInvalidationRegion = new ViewReadyInvalidationRegion(this.conversationStateStore);
        this.messageHistoryQueryService = messageHistoryQueryService;
    }

    /**
     * 显式建群或新增普通群成员时在调用方当前事务内幂等补建成员会话视图与 {@code INSERT} 版本日志。
     *
     * <p>显式加入群不依赖消息序号 {@code triggerSeq}，保留已有成员的草稿/置顶/静音设置；
     * 写失败直接抛异常回滚外层群成员事务，缓存失效由调用方在提交后通过 {@code evictPlan} 执行。</p>
     */
    public void createGroupConversationsInCurrentTransaction(
            String groupId,
            String conversationId,
            List<String> userIds,
            ConversationViewCache.EvictPlan evictPlan) {
        if (isBlank(groupId) || isBlank(conversationId) || userIds == null || userIds.isEmpty()) {
            return;
        }
        Objects.requireNonNull(evictPlan, "evictPlan");
        List<String> dedupedUserIds = userIds.stream()
                .filter(userId -> userId != null && !userId.isBlank())
                .collect(Collectors.collectingAndThen(
                        Collectors.toCollection(LinkedHashSet::new),
                        ArrayList::new));
        if (dedupedUserIds.isEmpty()) {
            return;
        }
        dedupedUserIds.sort(String::compareTo);

        List<String> existingUserIds = stateRepository.findExistingOwnerUserIds(dedupedUserIds, conversationId);
        Set<String> existingSet = new HashSet<>(existingUserIds);
        List<UserConversation> toCreate = new ArrayList<>(dedupedUserIds.size());
        for (String userId : dedupedUserIds) {
            if (!existingSet.contains(userId)) {
                toCreate.add(buildExplicitState(userId, conversationId, ChatType.GROUP.getCode(), groupId));
            }
        }
        if (toCreate.isEmpty()) {
            return;
        }
        List<ConversationKey> insertedKeys = stateRepository.createIfAbsentBatch(toCreate);
        if (insertedKeys.isEmpty()) {
            return;
        }
        insertedKeys = new ArrayList<>(insertedKeys);
        insertedKeys.sort(Comparator.comparing(ConversationKey::ownerUserId)
                .thenComparing(ConversationKey::conversationId));
        List<VersionLogEntry> logEntries = new ArrayList<>(insertedKeys.size());
        for (ConversationKey key : insertedKeys) {
            logEntries.add(new VersionLogEntry(
                    key.ownerUserId(),
                    key.conversationId(),
                    ConversationVersionOperation.INSERT));
            evictPlan.addDetail(key.ownerUserId(), key.conversationId());
            evictPlan.addConversationIdsUser(key.ownerUserId());
        }
        versionLogRepository.appendBatch(logEntries);
        evictPlan.addNotReceiveConversation(conversationId);
    }

    /**
     * 批量保障消息驱动的单聊会话视图存在。
     *
     * <p>全部有效请求强制校验 {@code triggerSeq > 0}；全部视图已存在时零写事务快速返回；
     * 缺失侧先乐观按 {@code max(deleted_seq, min_seq)} 过滤旧重放，进入本地写事务后锁定
     * {@code sync_point} 当前读复核删除与清空边界，仅对原子新插记录写入一次 {@code INSERT} 版本日志。</p>
     */
    Set<String> ensureSingleChatConversations(List<EnsureSingleConversationRequest> requests) {
        if (requests == null || requests.isEmpty()) {
            return Set.of();
        }
        Map<String, EnsureSingleConversationRequest> mergedByConv = new LinkedHashMap<>(requests.size());
        for (EnsureSingleConversationRequest req : requests) {
            if (req == null || isBlank(req.getConversationId())) {
                continue;
            }
            requirePositiveTriggerSeq(req.getConversationId(), req.getTriggerSeq());
            EnsureSingleConversationRequest existing = mergedByConv.get(req.getConversationId());
            if (existing == null || req.getTriggerSeq() > existing.getTriggerSeq()) {
                mergedByConv.put(req.getConversationId(), req);
            }
        }
        if (mergedByConv.isEmpty()) {
            return Set.of();
        }

        Map<ConversationKey, CandidateView> candidatesByKey = new LinkedHashMap<>();
        Map<String, List<ConversationKey>> requiredKeysByConv = new LinkedHashMap<>(mergedByConv.size());
        for (EnsureSingleConversationRequest req : mergedByConv.values()) {
            List<UserConversation> participants = buildSingleChatParticipants(
                    req.getSenderId(), req.getReceiverId(), req.getConversationId(), req.getConversationType());
            if (participants.isEmpty()) {
                continue;
            }
            List<ConversationKey> convKeys = new ArrayList<>(participants.size());
            for (UserConversation participant : participants) {
                ConversationKey key = new ConversationKey(
                        participant.getOwnerUserId(), participant.getConversationId());
                convKeys.add(key);
                CandidateView prev = candidatesByKey.get(key);
                if (prev == null || req.getTriggerSeq() > prev.triggerSeq()) {
                    candidatesByKey.put(key, new CandidateView(key, participant, req.getTriggerSeq()));
                }
            }
            requiredKeysByConv.put(req.getConversationId(), convKeys);
        }
        if (candidatesByKey.isEmpty()) {
            return Set.of();
        }

        Set<ConversationKey> existingKeys = stateRepository.findExistingKeys(candidatesByKey.keySet());
        List<CandidateView> missing = new ArrayList<>();
        for (CandidateView candidate : candidatesByKey.values()) {
            if (!existingKeys.contains(candidate.key())) {
                missing.add(candidate);
            }
        }
        if (missing.isEmpty()) {
            return new LinkedHashSet<>(requiredKeysByConv.keySet());
        }

        Map<ConversationKey, Long> optimisticFloorByKey = loadFloorSeqByKeys(missing);
        List<CandidateView> optimisticallyEligible = new ArrayList<>(missing.size());
        Set<ConversationKey> suppressedKeys = new HashSet<>();
        for (CandidateView candidate : missing) {
            if (isAllowedByWatermark(candidate.triggerSeq(), optimisticFloorByKey.getOrDefault(candidate.key(), 0L))) {
                optimisticallyEligible.add(candidate);
            } else {
                suppressedKeys.add(candidate.key());
            }
        }

        if (!optimisticallyEligible.isEmpty()) {
            optimisticallyEligible.sort(Comparator.comparing((CandidateView c) -> c.key().ownerUserId())
                    .thenComparing(c -> c.key().conversationId()));
            List<ConversationKey> eligibleKeys = optimisticallyEligible.stream()
                    .map(CandidateView::key)
                    .toList();
            ConversationViewCache.EvictPlan plan = new ConversationViewCache.EvictPlan();
            Set<ConversationKey> txSuppressedKeys = new HashSet<>();
            transactionExecutor.execute(() -> {
                plan.clear();
                txSuppressedKeys.clear();
                // 事务内锁定 sync_point 当前读复核 deleted_seq/min_seq，阻断并发删除与旧消息先查后写复活竞态。
                Map<ConversationKey, Long> lockedFloorByKey = lockAndLoadFloorSeqMap(eligibleKeys);
                List<CandidateView> confirmedEligible = new ArrayList<>(optimisticallyEligible.size());
                for (CandidateView candidate : optimisticallyEligible) {
                    long lockedFloor = lockedFloorByKey.getOrDefault(candidate.key(), 0L);
                    if (isAllowedByWatermark(candidate.triggerSeq(), lockedFloor)) {
                        confirmedEligible.add(candidate);
                    } else {
                        txSuppressedKeys.add(candidate.key());
                    }
                }
                if (confirmedEligible.isEmpty()) {
                    return;
                }
                if (confirmedEligible.size() == 1) {
                    createParticipantConversation(confirmedEligible.get(0).conversation(), plan);
                    return;
                }
                List<UserConversation> toInsert = new ArrayList<>(confirmedEligible.size());
                for (CandidateView candidate : confirmedEligible) {
                    toInsert.add(candidate.conversation());
                }
                List<ConversationKey> insertedKeys = stateRepository.createIfAbsentBatch(toInsert);
                if (insertedKeys.isEmpty()) {
                    return;
                }
                insertedKeys = new ArrayList<>(insertedKeys);
                insertedKeys.sort(Comparator.comparing(ConversationKey::ownerUserId)
                        .thenComparing(ConversationKey::conversationId));
                List<VersionLogEntry> logEntries = new ArrayList<>(insertedKeys.size());
                for (ConversationKey insertedKey : insertedKeys) {
                    logEntries.add(new VersionLogEntry(
                            insertedKey.ownerUserId(),
                            insertedKey.conversationId(),
                            ConversationVersionOperation.INSERT));
                    plan.addDetail(insertedKey.ownerUserId(), insertedKey.conversationId());
                    plan.addConversationIdsUser(insertedKey.ownerUserId());
                    plan.addNotReceiveConversation(insertedKey.conversationId());
                }
                versionLogRepository.appendBatch(logEntries);
            });
            suppressedKeys.addAll(txSuppressedKeys);
            viewCache.evictAfterCommit(plan);
        }

        Set<String> confirmedReady = new LinkedHashSet<>(requiredKeysByConv.size());
        for (Map.Entry<String, List<ConversationKey>> entry : requiredKeysByConv.entrySet()) {
            boolean allReady = true;
            for (ConversationKey key : entry.getValue()) {
                if (suppressedKeys.contains(key)) {
                    allReady = false;
                    break;
                }
            }
            if (allReady) {
                confirmedReady.add(entry.getKey());
            }
        }
        return confirmedReady;
    }

    /**
     * 消息驱动批量幂等补建普通群成员会话视图：强制要求 {@code triggerSeq > 0}，
     * 按 {@code max(deleted_seq, min_seq)} 阻断旧重放并在事务内锁定 {@code sync_point} 串行化并发删除。
     */
    boolean ensureGroupChatConversations(
            String groupId,
            String conversationId,
            List<String> userIds,
            long triggerSeq) {
        requirePositiveTriggerSeq(conversationId, triggerSeq);
        if (isBlank(groupId) || isBlank(conversationId) || userIds == null || userIds.isEmpty()) {
            return true;
        }
        List<String> dedupedUserIds = userIds.stream()
                .filter(userId -> userId != null && !userId.isBlank())
                .collect(Collectors.collectingAndThen(
                        Collectors.toCollection(LinkedHashSet::new),
                        ArrayList::new));
        if (dedupedUserIds.isEmpty()) {
            return true;
        }
        dedupedUserIds.sort(String::compareTo);

        List<String> existingUserIds = stateRepository.findExistingOwnerUserIds(dedupedUserIds, conversationId);
        Set<String> existingUserIdSet = new HashSet<>(existingUserIds);
        List<String> missingUserIds = new ArrayList<>();
        for (String userId : dedupedUserIds) {
            if (!existingUserIdSet.contains(userId)) {
                missingUserIds.add(userId);
            }
        }
        if (missingUserIds.isEmpty()) {
            return true;
        }

        List<ConversationKey> missingKeys = new ArrayList<>(missingUserIds.size());
        for (String userId : missingUserIds) {
            missingKeys.add(new ConversationKey(userId, conversationId));
        }
        Map<ConversationKey, Long> optimisticFloorByKey = loadFloorSeqMap(missingKeys);
        List<String> optimisticallyEligible = new ArrayList<>(missingUserIds.size());
        boolean hasSuppressed = false;
        for (String userId : missingUserIds) {
            long floorSeq = optimisticFloorByKey.getOrDefault(new ConversationKey(userId, conversationId), 0L);
            if (isAllowedByWatermark(triggerSeq, floorSeq)) {
                optimisticallyEligible.add(userId);
            } else {
                hasSuppressed = true;
            }
        }
        if (optimisticallyEligible.isEmpty()) {
            return !hasSuppressed;
        }

        List<ConversationKey> eligibleKeys = optimisticallyEligible.stream()
                .map(userId -> new ConversationKey(userId, conversationId))
                .toList();
        ConversationViewCache.EvictPlan plan = new ConversationViewCache.EvictPlan();
        AtomicBoolean txHasSuppressed = new AtomicBoolean(false);
        transactionExecutor.execute(() -> {
            plan.clear();
            txHasSuppressed.set(false);
            Map<ConversationKey, Long> lockedFloorByKey = lockAndLoadFloorSeqMap(eligibleKeys);
            List<UserConversation> toCreate = new ArrayList<>(optimisticallyEligible.size());
            for (String userId : optimisticallyEligible) {
                long lockedFloor = lockedFloorByKey.getOrDefault(new ConversationKey(userId, conversationId), 0L);
                if (isAllowedByWatermark(triggerSeq, lockedFloor)) {
                    toCreate.add(buildExplicitState(userId, conversationId, ChatType.GROUP.getCode(), groupId));
                } else {
                    txHasSuppressed.set(true);
                }
            }
            if (toCreate.isEmpty()) {
                return;
            }
            List<ConversationKey> insertedKeys = stateRepository.createIfAbsentBatch(toCreate);
            if (insertedKeys.isEmpty()) {
                return;
            }
            insertedKeys = new ArrayList<>(insertedKeys);
            insertedKeys.sort(Comparator.comparing(ConversationKey::ownerUserId)
                    .thenComparing(ConversationKey::conversationId));
            List<String> createdOwnerIds = new ArrayList<>(insertedKeys.size());
            for (ConversationKey key : insertedKeys) {
                createdOwnerIds.add(key.ownerUserId());
                plan.addDetail(key.ownerUserId(), key.conversationId());
                plan.addConversationIdsUser(key.ownerUserId());
            }
            versionLogRepository.appendBatch(createdOwnerIds, conversationId, ConversationVersionOperation.INSERT);
            plan.addNotReceiveConversation(conversationId);
        });
        viewCache.evictAfterCommit(plan);
        return !(hasSuppressed || txHasSuppressed.get());
    }

    /**
     * 只更新已有且当前授权的视图；在任何持久化副作用前整体预检 owner/type/target/receiveOpt。
     */
    void setConversations(List<String> userIds, SetConversationRequest request) {
        if (userIds == null || userIds.isEmpty() || request == null || isBlank(request.getConversationId())) {
            throw new BusinessException(ErrorCode.INVALID_PARAM);
        }
        List<String> owners = new ArrayList<>(new LinkedHashSet<>(userIds));
        owners.sort(String::compareTo);
        for (String userId : owners) {
            if (!accessPermissionService.canAccess(userId, request.getConversationId())) {
                throw new BusinessException(ErrorCode.CONVERSATION_ACCESS_DENIED);
            }
            UserConversation existing = stateRepository.findOne(userId, request.getConversationId());
            if (existing == null) {
                throw new BusinessException(ErrorCode.CONVERSATION_ACCESS_DENIED);
            }
            existing = viewCache.authorizedCopy(userId, request.getConversationId(), existing);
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
        ConversationViewCache.EvictPlan plan = new ConversationViewCache.EvictPlan();
        transactionExecutor.execute(() -> {
            plan.clear();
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
                        ConversationVersionOperation.UPDATE);
                plan.addDetail(userId, request.getConversationId());
                plan.addConversationIdsUser(userId);
                if (request.getPinned() != null) {
                    plan.addPinnedUser(userId);
                }
                if (request.getRecvMsgOpt() != null) {
                    plan.addNotNotifyUser(userId);
                    plan.addNotReceiveConversation(request.getConversationId());
                }
            }
        });
        viewCache.evictAfterCommit(plan);
    }

    /**
     * 删除当前用户维度的会话视图并记录单调 {@code deleted_seq} 边界。
     *
     * <p>绝不读取全局 {@code conv:maxSeq}，绝不修改 {@code sync_point.max_seq}；
     * 事务前预写 {@code DEL:*} 阻断并发 ensure 覆写就绪标记（Redis 故障时 fail-open 不阻塞删除），
     * 事务内按固定表锁序同步落盘 {@code deleted_seq}、物理删视图、删投递偏好与 {@code DELETE} 版本日志，
     * 提交后经 {@code PostCommitCacheInvalidator} 写入 {@code D:*} 并承担有界指数退避补偿。</p>
     */
    void deleteConversation(String ownerUserId, String conversationId) {
        if (isBlank(ownerUserId) || isBlank(conversationId)) {
            return;
        }
        long hotUserProgress = readHotUserProgressSafely(ownerUserId, conversationId);
        // Redis 冷缺失时，仅按当前授权与群成员版本区间回查已落盘历史水位作为删除边界候选，
        // 避免异步水位未落库且 Redis 清空后删除会话被下一次冷同步复活；历史服务异常时 fail-open 不阻塞删除。
        long coldHistoryProgress = hotUserProgress > 0L
                ? 0L
                : readColdHistoryProgressSafely(ownerUserId, conversationId);
        long preTxProgress = Math.max(hotUserProgress, coldHistoryProgress);
        markDeletePendingSafely(conversationId);

        ConversationViewCache.EvictPlan plan = new ConversationViewCache.EvictPlan();
        boolean committed = false;
        try {
            transactionExecutor.execute(() -> {
                plan.clear();
                long persistedProgress = readPersistedUserProgress(ownerUserId, conversationId);
                long deleteBoundary = Math.max(preTxProgress, persistedProgress);
                // 始终先执行单调 updateDeletedSeq 获取 sync_point 行锁，与并发 ensure 的 lockByKeys 保持统一表锁序。
                syncPointRepository.updateDeletedSeq(ownerUserId, conversationId, deleteBoundary);
                stateRepository.delete(ownerUserId, conversationId);
                deliveryPreferenceRepository.remove(ownerUserId, conversationId);
                versionLogRepository.append(ownerUserId, conversationId, ConversationVersionOperation.DELETE);
                plan.addDetail(ownerUserId, conversationId);
                plan.addConversationIdsUser(ownerUserId);
                plan.addPinnedUser(ownerUserId);
                plan.addNotNotifyUser(ownerUserId);
                plan.addNotReceiveConversation(conversationId);
            });
            committed = true;
        } finally {
            if (!committed) {
                clearDeletePendingAfterRollbackSafely(conversationId);
            }
        }
        viewCache.evictAfterCommit(plan);
        viewCache.evictRegionAfterCommit(viewReadyInvalidationRegion, conversationId);
    }

    /**
     * 会话同步入口的持久化事实自愈：针对因陈旧 Redis 就绪标记跳过建会话、且此后无新消息的场景，
     * 依据 {@code sync_point.max_seq > max(deleted_seq, min_seq)}（或异步刷库窗口内热 {@code uc:max}）
     * 经实时权限与普通群类型校验后，在事务内锁表复核并幂等补建缺失视图与 {@code INSERT} 版本日志。
     */
    void reconcileMissingViewsForUser(String ownerUserId) {
        if (isBlank(ownerUserId)) {
            return;
        }
        UserConversationSyncPointRepository.ViewRepairCheckpoint checkpoint =
                syncPointRepository.findViewRepairCheckpoint(ownerUserId);
        String after = checkpoint.afterConversationId();
        int remainingRepairs = MAX_SYNC_RECONCILE_LIMIT;
        boolean wrapped = false;
        for (int pageIndex = 0; pageIndex < MAX_SYNC_RECONCILE_PAGES && remainingRepairs > 0; pageIndex++) {
            int limit = Math.min(MAX_SYNC_RECONCILE_LIMIT, remainingRepairs);
            List<UserConversationSyncPoint> page = syncPointRepository.findViewRepairPage(ownerUserId, after, limit);
            if (page.isEmpty()) {
                wrapped = true;
                break;
            }
            // 所有页项处理成功后才能记录页尾；异常保留旧检查点，已提交的视图由幂等写重放。
            remainingRepairs -= reconcileViewRepairPage(ownerUserId, page);
            after = page.getLast().getConversationId();
            if (page.size() < limit) {
                wrapped = true;
                break;
            }
        }
        // 首尾同为起点时没有续扫位置变化，小用户静默同步无需检查点写入。
        if (wrapped && checkpoint.afterConversationId() == null) {
            return;
        }
        syncPointRepository.compareAndSetViewRepairCheckpoint(ownerUserId, checkpoint, after, wrapped);
    }

    private int reconcileViewRepairPage(String ownerUserId, List<UserConversationSyncPoint> page) {
        Set<ConversationKey> existing = stateRepository.findExistingKeys(page.stream()
                .map(sp -> new ConversationKey(ownerUserId, sp.getConversationId())).toList());
        List<UserConversationSyncPoint> candidates = page.stream()
                .filter(sp -> !existing.contains(new ConversationKey(ownerUserId, sp.getConversationId())))
                .toList();
        Map<String, Long> provableSeqByConv = new LinkedHashMap<>();
        List<UserConversationSyncPoint> deletedToCheckHot = new ArrayList<>();
        Map<String, Long> persistedMaxByConv = new HashMap<>(candidates.size());
        for (UserConversationSyncPoint sp : candidates) {
            if (sp == null || isBlank(sp.getConversationId())) {
                continue;
            }
            String convId = sp.getConversationId();
            if (!isViewBackedConversation(convId)) {
                continue;
            }
            persistedMaxByConv.put(convId, sp.getMaxSeq());
            long floorSeq = Math.max(sp.getDeletedSeq(), sp.getMinSeq());
            if (sp.getMaxSeq() > floorSeq) {
                provableSeqByConv.put(convId, sp.getMaxSeq());
            } else if (sp.getDeletedSeq() > 0L) {
                deletedToCheckHot.add(sp);
            }
        }
        List<UserConversationSyncPoint> coldDeletedToCheckHistory = new ArrayList<>();
        if (!deletedToCheckHot.isEmpty()) {
            List<String> checkIds = deletedToCheckHot.stream()
                    .map(UserConversationSyncPoint::getConversationId)
                    .toList();
            Map<String, Long> hotUserMaxByConv = readHotUserMaxBatch(ownerUserId, checkIds);
            for (UserConversationSyncPoint sp : deletedToCheckHot) {
                Long hotMax = hotUserMaxByConv.get(sp.getConversationId());
                long floorSeq = Math.max(sp.getDeletedSeq(), sp.getMinSeq());
                if (hotMax != null) {
                    if (hotMax > floorSeq) {
                        provableSeqByConv.put(sp.getConversationId(), hotMax);
                    }
                } else {
                    coldDeletedToCheckHistory.add(sp);
                }
            }
        }
        // Redis 冷缺失且异步水位未落库时，对已删除会话经权限与普通群成员区间过滤后回查持久历史，
        // 避免末条提交后进程崩溃叠加 Redis 清空导致会话无法通过同步发现。
        if (!coldDeletedToCheckHistory.isEmpty() && messageHistoryQueryService != null) {
            resolveColdDeletedFromHistory(ownerUserId, coldDeletedToCheckHistory, provableSeqByConv);
        }
        if (provableSeqByConv.isEmpty()) {
            return 0;
        }

        Set<String> accessible = accessPermissionService.filterAccessible(ownerUserId, provableSeqByConv.keySet());
        if (accessible.isEmpty()) {
            return 0;
        }

        Set<String> groupIdsToCheck = new LinkedHashSet<>();
        for (String convId : accessible) {
            String groupId = extractGroupId(convId);
            if (groupId != null) {
                groupIdsToCheck.add(groupId);
            }
        }
        Set<String> allowedNormalGroups = Set.of();
        if (!groupIdsToCheck.isEmpty()) {
            allowedNormalGroups = new HashSet<>();
            List<Group> groups = groupRepository.findByIds(new ArrayList<>(groupIdsToCheck));
            if (groups != null) {
                for (Group group : groups) {
                    if (group != null
                            && group.getStatus() == GroupStatusEnum.NORMAL
                            && group.getGroupType() == GroupTypeEnum.NORMAL_GROUP) {
                        allowedNormalGroups.add(group.getGroupId());
                    }
                }
            }
        }

        Map<ConversationKey, CandidateView> repairByKey = new LinkedHashMap<>();
        for (String convId : accessible) {
            String groupId = extractGroupId(convId);
            if (groupId != null && !allowedNormalGroups.contains(groupId)) {
                continue;
            }
            UserConversation view = buildViewFromCanonicalId(ownerUserId, convId);
            if (view == null) {
                continue;
            }
            ConversationKey key = new ConversationKey(ownerUserId, convId);
            repairByKey.put(key, new CandidateView(key, view, provableSeqByConv.get(convId)));
        }
        if (repairByKey.isEmpty()) {
            return 0;
        }

        Set<ConversationKey> existingKeys = stateRepository.findExistingKeys(repairByKey.keySet());
        List<CandidateView> toRepair = new ArrayList<>();
        for (CandidateView candidate : repairByKey.values()) {
            if (!existingKeys.contains(candidate.key())) {
                toRepair.add(candidate);
            }
        }
        if (toRepair.isEmpty()) {
            return 0;
        }
        toRepair.sort(Comparator.comparing((CandidateView c) -> c.key().ownerUserId())
                .thenComparing(c -> c.key().conversationId()));
        List<ConversationKey> repairKeys = toRepair.stream().map(CandidateView::key).toList();
        ConversationViewCache.EvictPlan plan = new ConversationViewCache.EvictPlan();
        transactionExecutor.execute(() -> {
            plan.clear();
            Map<ConversationKey, Long> lockedFloorByKey = lockAndLoadFloorSeqMap(repairKeys);
            List<UserConversation> confirmed = new ArrayList<>(toRepair.size());
            for (CandidateView candidate : toRepair) {
                long lockedFloor = lockedFloorByKey.getOrDefault(candidate.key(), 0L);
                if (isAllowedByWatermark(candidate.triggerSeq(), lockedFloor)) {
                    confirmed.add(candidate.conversation());
                }
            }
            if (confirmed.isEmpty()) {
                return;
            }
            List<ConversationKey> insertedKeys = stateRepository.createIfAbsentBatch(confirmed);
            if (insertedKeys.isEmpty()) {
                return;
            }
            insertedKeys = new ArrayList<>(insertedKeys);
            insertedKeys.sort(Comparator.comparing(ConversationKey::ownerUserId)
                    .thenComparing(ConversationKey::conversationId));
            List<VersionLogEntry> logEntries = new ArrayList<>(insertedKeys.size());
            List<UserConversationSyncPointRepository.MaxSeqUpdate> healedMaxSeqs = new ArrayList<>();
            for (ConversationKey insertedKey : insertedKeys) {
                logEntries.add(new VersionLogEntry(
                        insertedKey.ownerUserId(),
                        insertedKey.conversationId(),
                        ConversationVersionOperation.INSERT));
                CandidateView repaired = repairByKey.get(insertedKey);
                long persistedMax = persistedMaxByConv.getOrDefault(insertedKey.conversationId(), 0L);
                if (repaired != null && repaired.triggerSeq() > persistedMax) {
                    healedMaxSeqs.add(new UserConversationSyncPointRepository.MaxSeqUpdate(
                            insertedKey.ownerUserId(),
                            insertedKey.conversationId(),
                            repaired.triggerSeq()));
                }
                plan.addDetail(insertedKey.ownerUserId(), insertedKey.conversationId());
                plan.addConversationIdsUser(insertedKey.ownerUserId());
                plan.addNotReceiveConversation(insertedKey.conversationId());
            }
            if (!healedMaxSeqs.isEmpty()) {
                syncPointRepository.updateMaxSeqBatch(healedMaxSeqs);
            }
            versionLogRepository.appendBatch(logEntries);
        });
        viewCache.evictAfterCommit(plan);
        return toRepair.size();
    }

    private void createParticipantConversation(UserConversation conversation, ConversationViewCache.EvictPlan plan) {
        if (!stateRepository.createIfAbsent(conversation)) {
            return;
        }
        versionLogRepository.append(
                conversation.getOwnerUserId(),
                conversation.getConversationId(),
                ConversationVersionOperation.INSERT);
        plan.addDetail(conversation.getOwnerUserId(), conversation.getConversationId());
        plan.addConversationIdsUser(conversation.getOwnerUserId());
        plan.addNotReceiveConversation(conversation.getConversationId());
    }

    private List<UserConversation> buildSingleChatParticipants(
            String senderId,
            String recvId,
            String conversationId,
            int conversationType) {
        Map<String, UserConversation> byOwner = new LinkedHashMap<>(2);
        if (conversationType == ChatType.PRIVATE.getCode()) {
            if (!isBlank(senderId)) {
                byOwner.put(senderId, buildExplicitState(senderId, conversationId, conversationType, recvId));
            }
            if (!isBlank(recvId)) {
                byOwner.putIfAbsent(recvId, buildExplicitState(recvId, conversationId, conversationType, senderId));
            }
        } else if (!isBlank(recvId)) {
            byOwner.put(recvId, buildExplicitState(recvId, conversationId, conversationType, senderId));
        }
        return new ArrayList<>(byOwner.values());
    }

    private Map<ConversationKey, Long> loadFloorSeqByKeys(List<CandidateView> missing) {
        if (missing.isEmpty()) {
            return Map.of();
        }
        List<ConversationKey> keys = new ArrayList<>(missing.size());
        for (CandidateView candidate : missing) {
            keys.add(candidate.key());
        }
        return loadFloorSeqMap(keys);
    }

    private Map<ConversationKey, Long> loadFloorSeqMap(List<ConversationKey> keys) {
        if (keys == null || keys.isEmpty()) {
            return Map.of();
        }
        return extractFloorSeqMap(syncPointRepository.findByKeys(keys));
    }

    private Map<ConversationKey, Long> lockAndLoadFloorSeqMap(List<ConversationKey> keys) {
        if (keys == null || keys.isEmpty()) {
            return Map.of();
        }
        return extractFloorSeqMap(syncPointRepository.lockByKeys(keys));
    }

    private Map<ConversationKey, Long> extractFloorSeqMap(List<UserConversationSyncPoint> syncPoints) {
        if (syncPoints == null || syncPoints.isEmpty()) {
            return Map.of();
        }
        Map<ConversationKey, Long> floorByKey = new HashMap<>(syncPoints.size());
        for (UserConversationSyncPoint sp : syncPoints) {
            if (sp == null || isBlank(sp.getUserId()) || isBlank(sp.getConversationId())) {
                continue;
            }
            // 删除与清空边界均与历史查询有效起点 min_seq + 1 对齐，绝不借 max_seq 替代 deleted_seq。
            long floor = Math.max(sp.getDeletedSeq(), sp.getMinSeq());
            if (floor > 0L) {
                floorByKey.put(new ConversationKey(sp.getUserId(), sp.getConversationId()), floor);
            }
        }
        return floorByKey;
    }

    private boolean isAllowedByWatermark(long triggerSeq, long floorSeq) {
        return triggerSeq > floorSeq;
    }

    private static void requirePositiveTriggerSeq(String conversationId, long triggerSeq) {
        if (triggerSeq <= 0L) {
            throw new IllegalArgumentException(
                    "triggerSeq must be positive for message-driven conversation creation: conversationId="
                            + conversationId + ", triggerSeq=" + triggerSeq);
        }
    }

    private long readHotUserProgressSafely(String ownerUserId, String conversationId) {
        long progress = 0L;
        try {
            Long hotUserMax = conversationStateStore.getUserMaxSeq(ownerUserId, conversationId);
            if (hotUserMax != null && hotUserMax > progress) {
                progress = hotUserMax;
            }
            Long hotUserRead = conversationStateStore.getUserReadSeq(ownerUserId, conversationId);
            if (hotUserRead != null && hotUserRead > progress) {
                progress = hotUserRead;
            }
        } catch (RuntimeException ex) {
            log.warn("event=conversation_delete_boundary_hot_read_failed ownerUserId={} conversationId={}",
                    ownerUserId, conversationId, SafeLogSanitizer.sanitizeThrowable(ex));
        }
        return progress;
    }

    private long readColdHistoryProgressSafely(String ownerUserId, String conversationId) {
        if (messageHistoryQueryService == null || !isViewBackedConversation(conversationId)) {
            return 0L;
        }
        try {
            if (!accessPermissionService.canAccess(ownerUserId, conversationId)) {
                return 0L;
            }
            List<MemberVersionRange> visibleRanges = null;
            String groupId = extractGroupId(conversationId);
            if (groupId != null) {
                Group group = groupRepository.findById(groupId).orElse(null);
                if (group == null
                        || group.getStatus() != GroupStatusEnum.NORMAL
                        || group.getGroupType() != GroupTypeEnum.NORMAL_GROUP) {
                    return 0L;
                }
                if (groupMemberEpochRepository != null) {
                    Map<String, List<MemberVersionRange>> epochsByGroup =
                            ConversationVisibilityResolver.loadActiveEpochsByGroup(
                                    groupMemberEpochRepository, ownerUserId, Set.of(groupId));
                    visibleRanges = epochsByGroup.getOrDefault(groupId, List.of());
                    if (visibleRanges.isEmpty()) {
                        return 0L;
                    }
                }
            }
            return Math.max(0L, messageHistoryQueryService.findMaxPersistedSeq(conversationId, visibleRanges));
        } catch (RuntimeException ex) {
            log.warn("event=conversation_delete_boundary_history_read_failed ownerUserId={} conversationId={}",
                    ownerUserId, conversationId, SafeLogSanitizer.sanitizeThrowable(ex));
            return 0L;
        }
    }

    private Map<String, Long> readHotUserMaxBatch(String ownerUserId, List<String> conversationIds) {
        if (conversationIds == null || conversationIds.isEmpty()) {
            return Map.of();
        }
        Map<String, Long> result = conversationStateStore.getUserMaxSeqBatch(ownerUserId, conversationIds);
        return result == null ? Map.of() : result;
    }

    private void resolveColdDeletedFromHistory(
            String ownerUserId,
            List<UserConversationSyncPoint> coldDeleted,
            Map<String, Long> provableSeqByConv) {
        List<String> coldIds = coldDeleted.stream()
                .map(UserConversationSyncPoint::getConversationId)
                .toList();
        Set<String> accessible = accessPermissionService.filterAccessible(ownerUserId, coldIds);
        if (accessible.isEmpty()) {
            return;
        }
        Set<String> groupIds = new LinkedHashSet<>();
        for (String convId : accessible) {
            String groupId = extractGroupId(convId);
            if (groupId != null) {
                groupIds.add(groupId);
            }
        }
        Set<String> allowedNormalGroups = Set.of();
        if (!groupIds.isEmpty()) {
            allowedNormalGroups = new HashSet<>();
            List<Group> groups = groupRepository.findByIds(new ArrayList<>(groupIds));
            if (groups != null) {
                for (Group group : groups) {
                    if (group != null
                            && group.getStatus() == GroupStatusEnum.NORMAL
                            && group.getGroupType() == GroupTypeEnum.NORMAL_GROUP) {
                        allowedNormalGroups.add(group.getGroupId());
                    }
                }
            }
        }
        Map<String, List<MemberVersionRange>> epochsByGroup = allowedNormalGroups.isEmpty()
                ? Map.of()
                : ConversationVisibilityResolver.loadActiveEpochsByGroup(
                        groupMemberEpochRepository, ownerUserId, allowedNormalGroups);

        List<SeqRangeRequest> historyRequests = new ArrayList<>(accessible.size());
        Map<String, Long> floorByConv = new HashMap<>(accessible.size());
        for (UserConversationSyncPoint sp : coldDeleted) {
            String convId = sp.getConversationId();
            if (!accessible.contains(convId)) {
                continue;
            }
            String groupId = extractGroupId(convId);
            List<MemberVersionRange> visibleRanges = null;
            if (groupId != null) {
                if (!allowedNormalGroups.contains(groupId)) {
                    continue;
                }
                if (groupMemberEpochRepository != null) {
                    visibleRanges = epochsByGroup.getOrDefault(groupId, List.of());
                    if (visibleRanges.isEmpty()) {
                        continue;
                    }
                }
            }
            SeqRangeRequest request = new SeqRangeRequest();
            request.setConversationId(convId);
            request.setVisibleVersionRanges(visibleRanges);
            historyRequests.add(request);
            floorByConv.put(convId, Math.max(sp.getDeletedSeq(), sp.getMinSeq()));
        }
        if (historyRequests.isEmpty()) {
            return;
        }
        Map<String, Long> persistedHistoryMax;
        if (historyRequests.size() == 1) {
            SeqRangeRequest single = historyRequests.get(0);
            long maxSeq = messageHistoryQueryService.findMaxPersistedSeq(
                    single.getConversationId(), single.getVisibleVersionRanges());
            persistedHistoryMax = maxSeq > 0L ? Map.of(single.getConversationId(), maxSeq) : Map.of();
        } else {
            Map<String, Long> batch = messageHistoryQueryService.findMaxPersistedSeqBatch(historyRequests);
            persistedHistoryMax = batch == null ? Map.of() : batch;
        }
        for (Map.Entry<String, Long> entry : floorByConv.entrySet()) {
            String convId = entry.getKey();
            long historyMax = persistedHistoryMax.getOrDefault(convId, 0L);
            if (historyMax > entry.getValue()) {
                provableSeqByConv.put(convId, historyMax);
            }
        }
    }

    private long readPersistedUserProgress(String ownerUserId, String conversationId) {
        Optional<UserConversationSyncPoint> existing = syncPointRepository.find(ownerUserId, conversationId);
        if (existing.isEmpty()) {
            return 0L;
        }
        UserConversationSyncPoint sp = existing.get();
        return Math.max(
                Math.max(sp.getMaxSeq(), sp.getReadSeq()),
                Math.max(sp.getMinSeq(), sp.getDeletedSeq()));
    }

    private void markDeletePendingSafely(String conversationId) {
        try {
            conversationStateStore.markConversationViewDeletePending(conversationId);
        } catch (RuntimeException ex) {
            log.warn("event=conversation_delete_pending_mark_failed conversationId={}",
                    conversationId, SafeLogSanitizer.sanitizeThrowable(ex));
        }
    }

    private void clearDeletePendingAfterRollbackSafely(String conversationId) {
        try {
            conversationStateStore.invalidateConversationViewReady(conversationId);
        } catch (RuntimeException ex) {
            log.warn("event=conversation_delete_pending_cleanup_failed conversationId={}",
                    conversationId, SafeLogSanitizer.sanitizeThrowable(ex));
        }
    }

    private UserConversation buildViewFromCanonicalId(String ownerUserId, String conversationId) {
        if (conversationId.startsWith("s:")) {
            String peer = ConversationIdUtil.peerUser(conversationId, ownerUserId);
            if (isBlank(peer)) {
                return null;
            }
            return buildExplicitState(ownerUserId, conversationId, ChatType.PRIVATE.getCode(), peer);
        }
        String groupId = extractGroupId(conversationId);
        if (!isBlank(groupId)) {
            return buildExplicitState(ownerUserId, conversationId, ChatType.GROUP.getCode(), groupId);
        }
        return null;
    }

    private static boolean isViewBackedConversation(String conversationId) {
        return conversationId.startsWith("s:")
                || conversationId.startsWith("g:")
                || conversationId.startsWith("ng:");
    }

    private static String extractGroupId(String conversationId) {
        if (conversationId.startsWith("g:")) {
            String groupId = conversationId.substring(2);
            return groupId.isBlank() ? null : groupId;
        }
        if (conversationId.startsWith("ng:")) {
            String groupId = conversationId.substring(3);
            return groupId.isBlank() ? null : groupId;
        }
        return null;
    }

    private UserConversation buildExplicitState(
            String ownerUserId,
            String conversationId,
            int conversationType,
            String targetId) {
        UserConversation state = new UserConversation();
        state.setOwnerUserId(ownerUserId);
        state.setConversationId(conversationId);
        state.setChatType(conversationType);
        state.setTargetId(targetId);
        return state;
    }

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

    private boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private record CandidateView(
            ConversationKey key,
            UserConversation conversation,
            long triggerSeq) {
    }

    /** 将 {@code conv:view_ready} 提交后失效接入既有 {@code PostCommitCacheInvalidator} 有界退避重试队列。 */
    private static final class ViewReadyInvalidationRegion implements CacheRegion<String> {

        private final ConversationStateStore stateStore;

        private ViewReadyInvalidationRegion(ConversationStateStore stateStore) {
            this.stateStore = Objects.requireNonNull(stateStore, "stateStore");
        }

        @Override
        public String name() {
            return "conv:view_ready:";
        }

        @Override
        public void evict(String key) {
            stateStore.invalidateConversationViewReady(key);
        }

        @Override
        public void evictAll(Collection<String> keys) {
            if (keys == null || keys.isEmpty()) {
                return;
            }
            for (String key : keys) {
                if (key != null && !key.isBlank()) {
                    stateStore.invalidateConversationViewReady(key);
                }
            }
        }

        @Override
        public String get(String key) {
            throw new UnsupportedOperationException("ViewReadyInvalidationRegion supports evict only");
        }

        @Override
        public Map<String, String> getAll(Collection<String> keys) {
            throw new UnsupportedOperationException("ViewReadyInvalidationRegion supports evict only");
        }

        @Override
        public String getOrLoad(String key, Supplier<String> loader) {
            throw new UnsupportedOperationException("ViewReadyInvalidationRegion supports evict only");
        }

        @Override
        public void put(String key, String value) {
            throw new UnsupportedOperationException("ViewReadyInvalidationRegion supports evict only");
        }

        @Override
        public void put(String key, String value, Duration ttl) {
            throw new UnsupportedOperationException("ViewReadyInvalidationRegion supports evict only");
        }

        @Override
        public void putAll(Map<String, String> values) {
            throw new UnsupportedOperationException("ViewReadyInvalidationRegion supports evict only");
        }
    }
}
