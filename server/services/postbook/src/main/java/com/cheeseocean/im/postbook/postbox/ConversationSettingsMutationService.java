package com.cheeseocean.im.postbook.postbox;

import com.cheeseocean.im.common.api.business.domain.Group;
import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.business.domain.UserConversationSyncPoint;
import com.cheeseocean.im.common.api.dto.conversation.EnsureSingleConversationRequest;
import com.cheeseocean.im.common.api.dto.conversation.MemberVersionRange;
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

import java.util.ArrayList;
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
import java.util.stream.Collectors;

/**
 * 会话视图生命周期与配置写路径协作者。
 *
 * <p>职责边界：
 * <ul>
 *     <li>单聊首条建会话（{@link #ensureSingleChatConversations}）：
 *         纯幂等 {@code createIfAbsentBatch} 与 {@code INSERT} 版本日志；</li>
 *     <li>显式建群/入群视图维护（{@link #createGroupConversationsInCurrentTransaction}）：
 *         供 {@code postbook} 群成员领域服务在同一本地事务内调用，无 Dubbo 自调用，不覆盖已有成员配置；</li>
 *     <li>删除会话（{@link #deleteConversation}）：改为逻辑隐藏，永不物理删除 {@code im_user_conversation} 行，
 *         单调推进 {@code deleted_seq}、重置置顶/草稿/默认接收选项、删除投递偏好并追加 {@code DELETE} 版本日志；
 *         读侧按 {@code visiblePublishedMaxSeq > deleted_seq} 自动重现。</li>
 * </ul>
 *
 * @author xxxcrel
 */
@Component
public class ConversationSettingsMutationService {

    private static final Logger log = CommonLoggers.POSTBOOK;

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
     * 批量幂等创建单聊会话视图：全部已存在时零写事务快速返回；
     * 缺失侧在本地事务内执行 {@code createIfAbsentBatch} 并仅对原子新插记录写入一次 {@code INSERT} 版本日志。
     */
    Set<String> ensureSingleChatConversations(List<EnsureSingleConversationRequest> requests) {
        if (requests == null || requests.isEmpty()) {
            return Set.of();
        }
        SingleChatCandidateBatch batch = collectSingleChatCandidates(requests);
        if (batch == null) {
            return Set.of();
        }
        Map<ConversationKey, CandidateView> candidatesByKey = batch.candidatesByKey();
        Map<String, List<ConversationKey>> requiredKeysByConv = batch.requiredKeysByConv();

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

        missing.sort(Comparator.comparing((CandidateView c) -> c.key().ownerUserId())
                .thenComparing(c -> c.key().conversationId()));
        ConversationViewCache.EvictPlan plan = new ConversationViewCache.EvictPlan();
        transactionExecutor.execute(() -> {
            plan.clear();
            if (missing.size() == 1) {
                createParticipantConversation(missing.get(0).conversation(), plan);
                return;
            }
            List<UserConversation> toInsert = new ArrayList<>(missing.size());
            for (CandidateView candidate : missing) {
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
        viewCache.evictAfterCommit(plan);
        return new LinkedHashSet<>(requiredKeysByConv.keySet());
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
            if (viewCache.isLogicallyHidden(userId, request.getConversationId())) {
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
            for (String userId : owners) {
                if (viewCache.isLogicallyHidden(userId, request.getConversationId())) {
                    throw new BusinessException(ErrorCode.CONVERSATION_ACCESS_DENIED);
                }
            }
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
     * 逻辑隐藏当前用户维度的会话视图并单调推进 {@code deleted_seq} 边界。
     *
     * <p>永不物理删除 {@code im_user_conversation} 行；事务内同步推进 {@code deleted_seq}、
     * 重置置顶/草稿/默认接收选项、删除投递偏好并追加 {@code DELETE} 版本日志；
     * 删后有新消息（{@code visiblePublishedMaxSeq > deleted_seq}）时读侧自动重现。</p>
     */
    void deleteConversation(String ownerUserId, String conversationId) {
        if (isBlank(ownerUserId) || isBlank(conversationId)) {
            return;
        }
        if (!ConversationIdUtil.isCanonical(conversationId)
                || !accessPermissionService.canAccess(ownerUserId, conversationId)) {
            throw new BusinessException(ErrorCode.CONVERSATION_ACCESS_DENIED);
        }
        BoundaryReadResult hot = readHotUserProgressSafely(ownerUserId, conversationId);
        // 仅当会话级热发布水位（publishedSeq）缺失或热态读取异常时才回查冷历史；
        // 不能因 hotUserRead > 0 跳过历史回源，否则冷 conv:pubState + 热 readSeq 会截断删除边界导致会话复活。
        BoundaryReadResult cold = (hot.publishedSeq() > 0L && !hot.failed())
                ? BoundaryReadResult.OK_ZERO
                : readColdHistoryProgressSafely(ownerUserId, conversationId);
        if (cold.failed() && (hot.failed() || hot.publishedSeq() == 0L)) {
            throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE);
        }
        long preTxProgress = Math.max(hot.progress(), cold.progress());

        Map<String, Object> resetFields = new HashMap<>(4);
        resetFields.put("pinned", false);
        resetFields.put("receiveOpt", ReceiveOption.RECEIVE.getCode());
        resetFields.put("attachedInfo", "");

        ConversationViewCache.EvictPlan plan = new ConversationViewCache.EvictPlan();
        transactionExecutor.execute(() -> {
            plan.clear();
            long persistedProgress = readPersistedUserProgress(ownerUserId, conversationId);
            long deleteBoundary = Math.max(preTxProgress, persistedProgress);
            syncPointRepository.updateDeletedSeq(ownerUserId, conversationId, deleteBoundary);
            stateRepository.updateFields(ownerUserId, conversationId, resetFields);
            deliveryPreferenceRepository.remove(ownerUserId, conversationId);
            versionLogRepository.append(ownerUserId, conversationId, ConversationVersionOperation.DELETE);
            plan.addDetail(ownerUserId, conversationId);
            plan.addConversationIdsUser(ownerUserId);
            plan.addPinnedUser(ownerUserId);
            plan.addNotNotifyUser(ownerUserId);
            plan.addNotReceiveConversation(conversationId);
        });
        viewCache.evictAfterCommit(plan);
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

    private SingleChatCandidateBatch collectSingleChatCandidates(List<EnsureSingleConversationRequest> requests) {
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
            return null;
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
            return null;
        }
        return new SingleChatCandidateBatch(candidatesByKey, requiredKeysByConv);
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

    private static void requirePositiveTriggerSeq(String conversationId, long triggerSeq) {
        if (triggerSeq <= 0L) {
            throw new IllegalArgumentException(
                    "triggerSeq must be positive for message-driven conversation creation: conversationId="
                            + conversationId + ", triggerSeq=" + triggerSeq);
        }
    }

    private BoundaryReadResult readHotUserProgressSafely(String ownerUserId, String conversationId) {
        long publishedSeq = 0L;
        long hotUserRead = 0L;
        boolean failed = false;
        try {
            ConversationStateStore.PublishedProgress published =
                    conversationStateStore.getConversationPublished(conversationId);
            if (published != null && published.seq() > 0L) {
                publishedSeq = published.seq();
            }
            Long readSeq = conversationStateStore.getUserReadSeq(ownerUserId, conversationId);
            if (readSeq != null && readSeq > 0L) {
                hotUserRead = readSeq;
            }
        } catch (RuntimeException ex) {
            failed = true;
            log.warn("event=conversation_delete_boundary_hot_read_failed ownerUserId={} conversationId={}",
                    ownerUserId, conversationId, SafeLogSanitizer.sanitizeThrowable(ex));
        }
        return new BoundaryReadResult(publishedSeq, hotUserRead, failed);
    }

    private BoundaryReadResult readColdHistoryProgressSafely(String ownerUserId, String conversationId) {
        if (messageHistoryQueryService == null || !isViewBackedConversation(conversationId)) {
            return BoundaryReadResult.OK_ZERO;
        }
        try {
            if (!accessPermissionService.canAccess(ownerUserId, conversationId)) {
                return BoundaryReadResult.OK_ZERO;
            }
            List<MemberVersionRange> visibleRanges = null;
            String groupId = extractGroupId(conversationId);
            if (groupId != null) {
                Group group = groupRepository.findById(groupId).orElse(null);
                if (group == null || group.getStatus() != GroupStatusEnum.NORMAL) {
                    return BoundaryReadResult.OK_ZERO;
                }
                if (groupMemberEpochRepository != null) {
                    Map<String, List<MemberVersionRange>> epochsByGroup =
                            ConversationVisibilityResolver.loadActiveEpochsByGroup(
                                    groupMemberEpochRepository, ownerUserId, Set.of(groupId));
                    visibleRanges = ConversationVisibilityResolver.capOpenEpochs(
                            epochsByGroup.getOrDefault(groupId, List.of()),
                            Math.max(0L, group.getMembershipVersion()));
                    if (visibleRanges.isEmpty()) {
                        return BoundaryReadResult.OK_ZERO;
                    }
                }
            }
            long maxPersisted = Math.max(0L, messageHistoryQueryService.findMaxPersistedSeq(conversationId, visibleRanges));
            return new BoundaryReadResult(maxPersisted, 0L, false);
        } catch (RuntimeException ex) {
            log.warn("event=conversation_delete_boundary_history_read_failed ownerUserId={} conversationId={}",
                    ownerUserId, conversationId, SafeLogSanitizer.sanitizeThrowable(ex));
            return BoundaryReadResult.FAILED;
        }
    }

    private record BoundaryReadResult(long publishedSeq, long hotUserRead, boolean failed) {
        static final BoundaryReadResult OK_ZERO = new BoundaryReadResult(0L, 0L, false);
        static final BoundaryReadResult FAILED = new BoundaryReadResult(0L, 0L, true);

        long progress() {
            return Math.max(publishedSeq, hotUserRead);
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

    private static boolean isViewBackedConversation(String conversationId) {
        return ConversationIdUtil.isCanonical(conversationId);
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

    private record SingleChatCandidateBatch(
            Map<ConversationKey, CandidateView> candidatesByKey,
            Map<String, List<ConversationKey>> requiredKeysByConv) {
    }

    private record CandidateView(
            ConversationKey key,
            UserConversation conversation,
            long triggerSeq) {
    }
}
