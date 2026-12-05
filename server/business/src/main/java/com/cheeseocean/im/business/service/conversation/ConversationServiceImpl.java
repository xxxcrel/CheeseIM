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
import com.cheeseocean.im.common.core.cache.PostCommitCacheInvalidator;
import com.cheeseocean.im.common.core.business.repository.ConversationVersionLogRepository;
import com.cheeseocean.im.common.core.business.repository.ConversationVersionLogRepository.ConversationVersionAnchor;
import com.cheeseocean.im.common.core.business.repository.ConversationDeliveryPreferenceRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationRepository;
import com.cheeseocean.im.common.core.business.transaction.PersistenceTransactionExecutor;
import com.cheeseocean.im.common.core.util.ConversationIdUtil;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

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
import java.util.function.LongSupplier;
import java.util.stream.Collectors;

/**
 * 会话统一服务实现。
 *
 * <p>统一承载会话查询、会话创建和会话配置更新，多集合写经 {@link PersistenceTransactionExecutor}
 * 遵守统一事务开关，提交后经 {@link PostCommitCacheInvalidator} 隔离失效并有界补偿。</p>
 */
@Service
@DubboService
public class ConversationServiceImpl implements ConversationService {

    private static final Duration CACHE_TTL = Duration.ofHours(12);
    private static final int VERSION_SYNC_LIMIT = 200;
    /** 同 owner 并发写晚提交宽限窗口；窗口内遇到版本空洞时保守停留在连续前缀，超时后强制全量收敛。 */
    static final long DEFAULT_LATE_COMMIT_GRACE_MILLIS = 5_000L;

    private final UserConversationRepository stateRepository;
    private final ConversationVersionLogRepository versionLogRepository;
    private final ConversationDeliveryPreferenceRepository deliveryPreferenceRepository;
    private final ConversationPermissionServiceImpl accessPermissionService;
    private final PersistenceTransactionExecutor transactionExecutor;
    private final PostCommitCacheInvalidator cacheInvalidator;
    private final LongSupplier clockMillis;
    private final long lateCommitGraceMillis;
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

    @Autowired
    public ConversationServiceImpl(
            UserConversationRepository stateRepository,
            ConversationVersionLogRepository versionLogRepository,
            ConversationDeliveryPreferenceRepository deliveryPreferenceRepository,
            CacheStore cacheStore,
            ConversationPermissionServiceImpl accessPermissionService,
            PersistenceTransactionExecutor transactionExecutor,
            PostCommitCacheInvalidator cacheInvalidator) {
        this(stateRepository, versionLogRepository, deliveryPreferenceRepository, cacheStore,
                accessPermissionService, transactionExecutor, cacheInvalidator,
                System::currentTimeMillis, DEFAULT_LATE_COMMIT_GRACE_MILLIS);
    }

    public ConversationServiceImpl(
            UserConversationRepository stateRepository,
            ConversationVersionLogRepository versionLogRepository,
            ConversationDeliveryPreferenceRepository deliveryPreferenceRepository,
            CacheStore cacheStore,
            ConversationPermissionServiceImpl accessPermissionService) {
        this(stateRepository, versionLogRepository, deliveryPreferenceRepository, cacheStore,
                accessPermissionService, Runnable::run, PostCommitCacheInvalidator.manual(),
                System::currentTimeMillis, DEFAULT_LATE_COMMIT_GRACE_MILLIS);
    }

    ConversationServiceImpl(UserConversationRepository stateRepository,
            ConversationVersionLogRepository versionLogRepository,
            ConversationDeliveryPreferenceRepository deliveryPreferenceRepository,
            CacheStore cacheStore,
            ConversationPermissionServiceImpl accessPermissionService,
            PersistenceTransactionExecutor transactionExecutor,
            PostCommitCacheInvalidator cacheInvalidator,
            LongSupplier clockMillis,
            long lateCommitGraceMillis) {
        this.stateRepository = stateRepository;
        this.versionLogRepository = versionLogRepository;
        this.deliveryPreferenceRepository = deliveryPreferenceRepository;
        this.accessPermissionService = accessPermissionService;
        this.transactionExecutor = Objects.requireNonNull(transactionExecutor, "transactionExecutor");
        this.cacheInvalidator = Objects.requireNonNull(cacheInvalidator, "cacheInvalidator");
        this.clockMillis = Objects.requireNonNull(clockMillis, "clockMillis");
        this.lateCommitGraceMillis = Math.max(0L, lateCommitGraceMillis);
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

        ConversationVersionAnchor anchor = resolveAnchor(ownerUserId);
        long currentHash = getConversationIdsHash(ownerUserId);
        result.setIdHash(currentHash);
        if (anchor == null) {
            fillFullSync(ownerUserId, result);
            return result;
        }

        result.setVersionId(anchor.versionId());
        long now = clockMillis.getAsLong();

        if (isBlank(versionId)
                || !Objects.equals(anchor.versionId(), versionId)
                || version < 0L
                || version > anchor.version()) {
            result.setVersion(resolveFullSyncSafeVersion(ownerUserId, anchor, now));
            fillFullSync(ownerUserId, result);
            return result;
        }
        if (version == anchor.version()) {
            if (idHash != currentHash) {
                result.setVersion(resolveFullSyncSafeVersion(ownerUserId, anchor, now));
                fillFullSync(ownerUserId, result);
                return result;
            }
            result.setVersion(anchor.version());
            result.setFull(false);
            return result;
        }

        ConversationVersionLog earliest = versionLogRepository.findEarliest(ownerUserId, anchor.versionId()).orElse(null);
        if (earliest == null) {
            // 若唯一待可见版本刚分配仍处于晚提交窗口，保持客户端版本不前移，避免跳过未落盘日志；否则视为日志已过期强制全量。
            if (version == anchor.version() - 1L && isWithinLateCommitGrace(anchor.updatedAtMillis(), now)) {
                result.setVersion(version);
                result.setFull(false);
                return result;
            }
            result.setVersion(resolveFullSyncSafeVersion(ownerUserId, anchor, now));
            fillFullSync(ownerUserId, result);
            return result;
        }
        if (version < earliest.getVersion() - 1L) {
            // TTL 已删除客户端游标后的首段日志时，必须回退全量，不能返回不完整增量。
            result.setVersion(resolveFullSyncSafeVersion(ownerUserId, anchor, now));
            fillFullSync(ownerUserId, result);
            return result;
        }

        List<ConversationVersionLog> logs = versionLogRepository.findAfter(ownerUserId, anchor.versionId(), version, VERSION_SYNC_LIMIT);
        if (logs.size() >= VERSION_SYNC_LIMIT) {
            result.setVersion(resolveFullSyncSafeVersion(ownerUserId, anchor, now));
            fillFullSync(ownerUserId, result);
            return result;
        }

        List<ConversationVersionLog> contiguous = new ArrayList<>(logs.size());
        long expected = version + 1L;
        ConversationVersionLog gapLog = null;
        for (ConversationVersionLog log : logs) {
            if (log == null) {
                continue;
            }
            if (log.getVersion() < expected) {
                continue;
            }
            if (log.getVersion() > expected) {
                gapLog = log;
                break;
            }
            contiguous.add(log);
            expected++;
        }
        long contiguousVersion = expected - 1L;

        if (gapLog != null) {
            if (isWithinLateCommitGrace(gapLog.getCreatedAt(), now)) {
                // 活跃晚提交空洞：只返回空洞前的连续前缀并停在该水位，待晚提交落盘后下轮补齐。
                result.setVersion(contiguousVersion);
                fillIncrementalSync(ownerUserId, contiguous, result);
                return result;
            }
            // 超出晚提交宽限期的永久空洞（回滚或部分过期）：强制全量收敛。
            result.setVersion(resolveFullSyncSafeVersion(ownerUserId, anchor, now));
            fillFullSync(ownerUserId, result);
            return result;
        }

        if (contiguousVersion < anchor.version()) {
            // 锚点领先于已可见日志尾部（尾部晚提交或尾部缺失）：宽限期内停留在已连续水位，超时则全量收敛。
            if (isWithinLateCommitGrace(anchor.updatedAtMillis(), now)) {
                result.setVersion(contiguousVersion);
                fillIncrementalSync(ownerUserId, contiguous, result);
                return result;
            }
            result.setVersion(resolveFullSyncSafeVersion(ownerUserId, anchor, now));
            fillFullSync(ownerUserId, result);
            return result;
        }

        result.setVersion(contiguousVersion);
        fillIncrementalSync(ownerUserId, contiguous, result);
        return result;
    }

    private ConversationVersionAnchor resolveAnchor(String ownerUserId) {
        return versionLogRepository.findAnchor(ownerUserId)
                .orElseGet(() -> versionLogRepository.findLatest(ownerUserId)
                        .map(latest -> new ConversationVersionAnchor(
                                latest.getOwnerUserId(),
                                latest.getVersionId(),
                                latest.getVersion(),
                                latest.getCreatedAt()))
                        .orElse(null));
    }

    /**
     * 计算全量同步可安全返回的锚点水位：若当前尾部存在活跃晚提交空洞，则保守停在空洞前的连续水位，
     * 防止全量快照读在晚提交落盘前完成却将客户端版本跳过未提交版本。
     */
    private long resolveFullSyncSafeVersion(String ownerUserId, ConversationVersionAnchor anchor, long now) {
        long anchorVersion = anchor.version();
        if (anchorVersion <= 0L) {
            return 0L;
        }
        ConversationVersionLog earliest = versionLogRepository.findEarliest(ownerUserId, anchor.versionId()).orElse(null);
        if (earliest == null) {
            if (anchorVersion == 1L && isWithinLateCommitGrace(anchor.updatedAtMillis(), now)) {
                return 0L;
            }
            return anchorVersion;
        }
        long scanFrom = Math.max(0L, anchorVersion - VERSION_SYNC_LIMIT);
        List<ConversationVersionLog> tailLogs = versionLogRepository.findAfter(
                ownerUserId, anchor.versionId(), scanFrom, VERSION_SYNC_LIMIT);
        if (tailLogs == null || tailLogs.isEmpty()) {
            return anchorVersion;
        }
        long expected = Math.max(scanFrom + 1L, earliest.getVersion());
        for (ConversationVersionLog log : tailLogs) {
            if (log == null || log.getVersion() < expected) {
                continue;
            }
            if (log.getVersion() > expected) {
                if (isWithinLateCommitGrace(log.getCreatedAt(), now)) {
                    return expected - 1L;
                }
                expected = log.getVersion() + 1L;
                continue;
            }
            expected++;
        }
        long visibleHead = expected - 1L;
        if (visibleHead < anchorVersion && isWithinLateCommitGrace(anchor.updatedAtMillis(), now)) {
            return visibleHead;
        }
        return anchorVersion;
    }

    private boolean isWithinLateCommitGrace(long timestampMillis, long nowMillis) {
        return lateCommitGraceMillis > 0L
                && timestampMillis > 0L
                && nowMillis - timestampMillis < lateCommitGraceMillis;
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
    /**
     * 单聊创建时为双方初始化用户维度会话记录；通知会话只为接收方创建。
     */
    public void createSingleChatConversation(String senderId, String recvId, String conversationId, int conversationType) {
        ConversationCacheEvictPlan plan = new ConversationCacheEvictPlan();
        transactionExecutor.execute(() -> {
            if (conversationType == ChatType.PRIVATE.getCode()) {
                createParticipantConversation(buildExplicitState(senderId, conversationId, conversationType, recvId), plan);
                createParticipantConversation(buildExplicitState(recvId, conversationId, conversationType, senderId), plan);
            } else {
                createParticipantConversation(buildExplicitState(recvId, conversationId, conversationType, senderId), plan);
            }
        });
        evictAfterCommit(plan);
    }

    @Override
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
        ConversationCacheEvictPlan plan = new ConversationCacheEvictPlan();
        transactionExecutor.execute(() -> {
            List<String> existingUserIds = stateRepository.findExistingOwnerUserIds(dedupedUserIds, conversationId);
            Set<String> existingUserIdSet = new HashSet<>(existingUserIds);
            for (String userId : dedupedUserIds) {
                if (existingUserIdSet.contains(userId)) {
                    continue;
                }
                createParticipantConversation(
                        buildExplicitState(userId, conversationId, ChatType.GROUP.getCode(), groupId),
                        plan
                );
            }
        });
        evictAfterCommit(plan);
    }

    @Override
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
        transactionExecutor.execute(() -> {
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
        });
        evictAfterCommit(plan);
    }

    @Override
    public void deleteConversation(String ownerUserId, String conversationId) {
        if (isBlank(ownerUserId) || isBlank(conversationId)) {
            return;
        }
        ConversationCacheEvictPlan plan = new ConversationCacheEvictPlan();
        transactionExecutor.execute(() -> {
            stateRepository.delete(ownerUserId, conversationId);
            deliveryPreferenceRepository.remove(ownerUserId, conversationId);
            versionLogRepository.append(ownerUserId, conversationId, ConversationVersionOperation.DELETE);
            plan.addDetail(ownerUserId, conversationId);
            plan.addConversationIdsUser(ownerUserId);
            plan.addConversationIdsHashUser(ownerUserId);
            plan.addPinnedUser(ownerUserId);
            plan.addNotNotifyUser(ownerUserId);
            plan.addNotReceiveConversation(conversationId);
        });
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

    private void fillIncrementalSync(
            String ownerUserId,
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
     * 持久化提交成功后按区域隔离执行缓存失效；单区域异常不阻断其余区域，失败键进入有界重试补偿。
     */
    private void evictAfterCommit(ConversationCacheEvictPlan plan) {
        if (plan.isEmpty()) {
            return;
        }
        cacheInvalidator.batch()
                .evictAll(conversationDetailCache, plan.detailKeys)
                .evictAll(conversationIdsCache, plan.conversationIdsUsers)
                .evictAll(conversationIdsHashCache, plan.conversationIdsHashUsers)
                .evictAll(pinnedConversationIdsCache, plan.pinnedUsers)
                .evictAll(notNotifyConversationIdsCache, plan.notNotifyUsers)
                .evictAll(conversationNotReceiveUserIdsCache, plan.notReceiveConversationIds)
                .execute();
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
