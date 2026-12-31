package com.cheeseocean.im.postbook.postbox;

import com.cheeseocean.im.common.api.business.domain.Group;
import com.cheeseocean.im.common.api.business.domain.GroupMember;
import com.cheeseocean.im.common.api.business.domain.GroupMemberEpoch;
import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.business.domain.UserConversationSyncPoint;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.dto.conversation.MemberVersionRange;
import com.cheeseocean.im.common.api.dto.conversation.SeqRangeRequest;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.GroupStatusEnum;
import com.cheeseocean.im.common.api.enums.GroupTypeEnum;
import com.cheeseocean.im.common.api.message.MessageHistoryQueryService;
import com.cheeseocean.im.common.core.business.repository.GroupMemberEpochRepository;
import com.cheeseocean.im.common.core.business.repository.GroupMemberRepository;
import com.cheeseocean.im.common.core.business.repository.GroupRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.common.core.util.ConversationIdUtil;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 会话可见水位与成员区间统一解析器，供单查、批查、补拉、已读与送达上限校验共用。
 *
 * <p>核心不变量：
 * <ul>
 *   <li>单查与批查走同一份解析实现，数据源优先级完全一致；</li>
 *   <li>严禁读取 {@code im_conversation_sequence.max_seq}（号段预留上界）作为已发布或已落库水位；</li>
 *   <li>普通群、单聊与超级群统一读取会话级发布进度 {@code conv:pubState}（缺失或版本不覆盖时回源持久历史），
 *       群会话按成员版本区间校验归属；不再维护或依赖个人级 {@code user_max_seq} 与热未读缓存；</li>
 *   <li>群成员版本区间无法确认时 fail-closed，拒绝越界读取。</li>
 * </ul></p>
 *
 * @author xxxcrel
 */
@Component
final class ConversationVisibilityResolver {

    /** 单次调用 {@code findMaxPersistedSeqBatch} 的最大会话分片大小。 */
    private static final int HISTORY_MAX_BATCH_SIZE = 50;

    /** 单会话在指定授权快照下的统一可见水位与版本区间。 */
    record VisibleConversationRange(
            String conversationId,
            boolean authorized,
            boolean superGroup,
            long minSeq,
            long publishedMaxSeq,
            List<MemberVersionRange> visibleVersionRanges,
            long groupMembershipVersion,
            long persistedReadSeq) {

        VisibleConversationRange(
                String conversationId,
                boolean authorized,
                boolean superGroup,
                long minSeq,
                long publishedMaxSeq,
                List<MemberVersionRange> visibleVersionRanges) {
            this(conversationId, authorized, superGroup, minSeq, publishedMaxSeq, visibleVersionRanges, 0L, 0L);
        }

        VisibleConversationRange(
                String conversationId,
                boolean authorized,
                boolean superGroup,
                long minSeq,
                long publishedMaxSeq,
                List<MemberVersionRange> visibleVersionRanges,
                long groupMembershipVersion) {
            this(conversationId, authorized, superGroup, minSeq, publishedMaxSeq, visibleVersionRanges, groupMembershipVersion, 0L);
        }
    }

    /** 送达/已读确认所需的最小水位：授权结果、是否超级群、已发布上界与已知已读水位。 */
    record AckWatermark(boolean authorized, boolean superGroup, long publishedMaxSeq, long knownReadSeq) {
        static final AckWatermark UNAUTHORIZED = new AckWatermark(false, false, 0L, 0L);
    }

    /** 群已读快路径授权结果：仅校验实时成员资格与群类型，不读取 im:conv:detail。 */
    record GroupReadAccess(
            boolean authorized,
            boolean superGroup,
            List<MemberVersionRange> ranges,
            long groupMembershipVersion) {
        static final GroupReadAccess UNAUTHORIZED = new GroupReadAccess(false, false, List.of(), 0L);

        GroupReadAccess(boolean authorized, boolean superGroup, List<MemberVersionRange> ranges) {
            this(authorized, superGroup, ranges, 0L);
        }
    }

    /** 全量分页同步使用的排序会话条目（按活跃时间降序、会话 ID 升序稳定排列）。 */
    record OrderedConversationEntry(String conversationId, long sortTime) {
        String toCursor() {
            return sortTime + "|" + conversationId;
        }
    }

    /** 跨用户批量查询使用的 {@code (userId, conversationId)} 复合键。 */
    record UserConversationKey(String userId, String conversationId) {
    }

    /** 按会话 ID 与成员可见版本区间归并历史回源请求，避免同群不同成员区间在批查结果 Map 中键冲突。 */
    private record HistoryRangeKey(String conversationId, List<MemberVersionRange> ranges) {
    }

    private final ConversationStateStore conversationStateStore;
    private final UserConversationSyncPointRepository syncPointRepository;
    private final GroupRepository groupRepository;
    private final GroupMemberRepository groupMemberRepository;
    private final GroupMemberEpochRepository groupMemberEpochRepository;

    @Autowired
    ConversationVisibilityResolver(
            ConversationStateStore conversationStateStore,
            UserConversationSyncPointRepository syncPointRepository,
            ObjectProvider<GroupRepository> groupRepositoryProvider,
            ObjectProvider<GroupMemberRepository> groupMemberRepositoryProvider,
            ObjectProvider<GroupMemberEpochRepository> groupMemberEpochRepositoryProvider) {
        this(
                conversationStateStore,
                syncPointRepository,
                groupRepositoryProvider == null ? null : groupRepositoryProvider.getIfAvailable(),
                groupMemberRepositoryProvider == null ? null : groupMemberRepositoryProvider.getIfAvailable(),
                groupMemberEpochRepositoryProvider == null ? null : groupMemberEpochRepositoryProvider.getIfAvailable());
    }

    ConversationVisibilityResolver(
            ConversationStateStore conversationStateStore,
            UserConversationSyncPointRepository syncPointRepository,
            GroupRepository groupRepository,
            GroupMemberRepository groupMemberRepository,
            GroupMemberEpochRepository groupMemberEpochRepository) {
        this.conversationStateStore = conversationStateStore;
        this.syncPointRepository = syncPointRepository;
        this.groupRepository = groupRepository;
        this.groupMemberRepository = groupMemberRepository;
        this.groupMemberEpochRepository = groupMemberEpochRepository;
    }

    static ConversationVisibilityResolver basic(
            ConversationStateStore conversationStateStore,
            UserConversationSyncPointRepository syncPointRepository) {
        return new ConversationVisibilityResolver(
                conversationStateStore, syncPointRepository,
                (GroupRepository) null, (GroupMemberRepository) null, (GroupMemberEpochRepository) null);
    }

    /**
     * 解析单个会话的已授权视图：优先读取持久化会话视图，若缺失且为当前成员所属超级群则返回合成为读扩散授权视图。
     * 合成视图同样服从 {@code deleted_seq >= 0} 的逻辑隐藏判定。
     */
    UserConversation resolveAuthorizedConversation(
            ConversationService conversationService,
            String userId,
            String conversationId) {
        return resolveAuthorizedConversation(conversationService, userId, conversationId, null);
    }

    UserConversation resolveAuthorizedConversation(
            ConversationService conversationService,
            String userId,
            String conversationId,
            MessageHistoryQueryService historyQueryService) {
        if (isBlank(userId) || isBlank(conversationId)) {
            return null;
        }
        UserConversation persisted = conversationService == null
                ? null : conversationService.getConversation(userId, conversationId);
        if (persisted != null) {
            return persisted;
        }
        String groupId = extractGroupId(conversationId);
        if (groupId == null || groupRepository == null || groupMemberRepository == null) {
            return null;
        }
        Group group = groupRepository.findById(groupId).orElse(null);
        if (!isActiveSuperGroup(group)) {
            return null;
        }
        if (!groupMemberRepository.existsByGroupAndUser(groupId, userId)) {
            return null;
        }
        if (findLogicallyHiddenSyntheticSuperGroups(userId, List.of(conversationId), historyQueryService)
                .contains(conversationId)) {
            return null;
        }
        return syntheticSuperGroupView(userId, conversationId, groupId);
    }

    /**
     * 解析用户在指定请求范围内可见的会话 ID 列表，兼容无持久化视图行的超级群有效成员。
     * 合成超级群视图同样服从 {@code deleted_seq >= 0} 的逻辑隐藏判定。
     */
    List<String> resolveVisibleConversationIds(
            ConversationService conversationService,
            String userId,
            List<String> requestedConversationIds) {
        return resolveVisibleConversationIds(conversationService, userId, requestedConversationIds, null);
    }

    List<String> resolveVisibleConversationIds(
            ConversationService conversationService,
            String userId,
            List<String> requestedConversationIds,
            MessageHistoryQueryService historyQueryService) {
        if (isBlank(userId)) {
            return new ArrayList<>();
        }
        LinkedHashSet<String> visible = new LinkedHashSet<>();
        boolean fullRequest = requestedConversationIds == null || requestedConversationIds.isEmpty();
        List<UserConversation> conversations = conversationService == null
                ? List.of()
                : (fullRequest
                        ? conversationService.getAllConversations(userId)
                        : conversationService.getConversations(userId, requestedConversationIds));
        if (conversations != null) {
            for (UserConversation conversation : conversations) {
                if (conversation != null && !isBlank(conversation.getConversationId())) {
                    visible.add(conversation.getConversationId());
                }
            }
        }
        if (groupRepository == null || groupMemberRepository == null) {
            return fullRequest ? new ArrayList<>(visible) : reorderByRequested(requestedConversationIds, visible);
        }
        if (fullRequest) {
            List<String> joinedGroupIds = groupMemberRepository.findGroupIdsByUserId(userId);
            if (joinedGroupIds != null && !joinedGroupIds.isEmpty()) {
                List<String> missingGroupIds = joinedGroupIds.stream()
                        .filter(gid -> !isBlank(gid) && !visible.contains(ConversationIdUtil.group(gid)))
                        .distinct()
                        .toList();
                if (!missingGroupIds.isEmpty()) {
                    List<Group> groups = groupRepository.findByIds(missingGroupIds);
                    List<String> syntheticCandidates = new ArrayList<>();
                    if (groups != null) {
                        for (Group group : groups) {
                            if (isActiveSuperGroup(group)) {
                                syntheticCandidates.add(ConversationIdUtil.group(group.getGroupId()));
                            }
                        }
                    }
                    if (!syntheticCandidates.isEmpty()) {
                        Set<String> hidden = findLogicallyHiddenSyntheticSuperGroups(
                                userId, syntheticCandidates, historyQueryService);
                        for (String convId : syntheticCandidates) {
                            if (!hidden.contains(convId)) {
                                visible.add(convId);
                            }
                        }
                    }
                }
            }
            return new ArrayList<>(visible);
        }

        Map<String, List<String>> missingGroupConvs = new LinkedHashMap<>();
        for (String convId : requestedConversationIds) {
            if (isBlank(convId) || visible.contains(convId)) {
                continue;
            }
            String groupId = extractGroupId(convId);
            if (groupId != null) {
                missingGroupConvs.computeIfAbsent(groupId, ignored -> new ArrayList<>()).add(convId);
            }
        }
        if (missingGroupConvs.isEmpty()) {
            return reorderByRequested(requestedConversationIds, visible);
        }
        List<String> candidateGroupIds = new ArrayList<>(missingGroupConvs.keySet());
        List<Group> groups = groupRepository.findByIds(candidateGroupIds);
        List<String> superGroupIds = new ArrayList<>();
        if (groups != null) {
            for (Group group : groups) {
                if (isActiveSuperGroup(group)) {
                    superGroupIds.add(group.getGroupId());
                }
            }
        }
        if (superGroupIds.isEmpty()) {
            return reorderByRequested(requestedConversationIds, visible);
        }
        Set<String> memberGroupIds = findMemberGroupIds(userId, superGroupIds);
        List<String> syntheticCandidates = new ArrayList<>();
        for (String groupId : superGroupIds) {
            if (memberGroupIds.contains(groupId)) {
                List<String> convs = missingGroupConvs.get(groupId);
                if (convs != null) {
                    syntheticCandidates.addAll(convs);
                }
            }
        }
        if (!syntheticCandidates.isEmpty()) {
            Set<String> hidden = findLogicallyHiddenSyntheticSuperGroups(
                    userId, syntheticCandidates, historyQueryService);
            for (String convId : syntheticCandidates) {
                if (!hidden.contains(convId)) {
                    visible.add(convId);
                }
            }
        }
        return reorderByRequested(requestedConversationIds, visible);
    }

    private static List<String> reorderByRequested(List<String> requestedIds, Set<String> visible) {
        List<String> ordered = new ArrayList<>(visible.size());
        Set<String> added = new HashSet<>(visible.size());
        for (String id : requestedIds) {
            if (id != null && visible.contains(id) && added.add(id)) {
                ordered.add(id);
            }
        }
        for (String id : visible) {
            if (added.add(id)) {
                ordered.add(id);
            }
        }
        return ordered;
    }

    /**
     * 解析用户全部可见会话并按“近期活跃优先（updatedAt DESC, conversationId ASC）”稳定排序，
     * 供全会话游标分页同步使用。
     */
    List<OrderedConversationEntry> resolveOrderedFullVisibleConversations(
            ConversationService conversationService,
            String userId) {
        return resolveOrderedFullVisibleConversations(conversationService, userId, null);
    }

    List<OrderedConversationEntry> resolveOrderedFullVisibleConversations(
            ConversationService conversationService,
            String userId,
            MessageHistoryQueryService historyQueryService) {
        if (isBlank(userId)) {
            return List.of();
        }
        Map<String, Long> sortTimeByConv = new LinkedHashMap<>();
        List<UserConversation> conversations = conversationService == null
                ? List.of()
                : conversationService.getAllConversations(userId);
        if (conversations != null) {
            for (UserConversation conversation : conversations) {
                if (conversation != null && !isBlank(conversation.getConversationId())) {
                    long sortTime = Math.max(0L, conversation.getUpdatedAt());
                    sortTimeByConv.merge(conversation.getConversationId(), sortTime, Math::max);
                }
            }
        }
        if (groupRepository != null && groupMemberRepository != null) {
            List<String> joinedGroupIds = groupMemberRepository.findGroupIdsByUserId(userId);
            if (joinedGroupIds != null && !joinedGroupIds.isEmpty()) {
                List<String> missingGroupIds = joinedGroupIds.stream()
                        .filter(gid -> !isBlank(gid) && !sortTimeByConv.containsKey(ConversationIdUtil.group(gid)))
                        .distinct()
                        .toList();
                if (!missingGroupIds.isEmpty()) {
                    List<Group> groups = groupRepository.findByIds(missingGroupIds);
                    List<String> syntheticCandidates = new ArrayList<>();
                    if (groups != null) {
                        for (Group group : groups) {
                            if (isActiveSuperGroup(group)) {
                                syntheticCandidates.add(ConversationIdUtil.group(group.getGroupId()));
                            }
                        }
                    }
                    if (!syntheticCandidates.isEmpty()) {
                        Set<String> hidden = findLogicallyHiddenSyntheticSuperGroups(
                                userId, syntheticCandidates, historyQueryService);
                        for (String convId : syntheticCandidates) {
                            if (!hidden.contains(convId)) {
                                sortTimeByConv.putIfAbsent(convId, 0L);
                            }
                        }
                    }
                }
            }
        }
        List<OrderedConversationEntry> ordered = new ArrayList<>(sortTimeByConv.size());
        for (Map.Entry<String, Long> entry : sortTimeByConv.entrySet()) {
            ordered.add(new OrderedConversationEntry(entry.getKey(), entry.getValue()));
        }
        ordered.sort(Comparator.comparingLong(OrderedConversationEntry::sortTime).reversed()
                .thenComparing(OrderedConversationEntry::conversationId));
        return ordered;
    }

    /**
     * 单会话解析直接复用批量路径，保证单查与批查规则与优先级完全一致。
     */
    VisibleConversationRange resolveSingle(
            String userId,
            String conversationId,
            MessageHistoryQueryService historyQueryService) {
        if (isBlank(userId) || isBlank(conversationId)) {
            return new VisibleConversationRange(conversationId, false, false, 0L, 0L, List.of());
        }
        Map<String, VisibleConversationRange> map = resolveBatch(userId, List.of(conversationId), historyQueryService);
        VisibleConversationRange resolved = map.get(conversationId);
        return resolved == null
                ? new VisibleConversationRange(conversationId, false, false, 0L, 0L, List.of())
                : resolved;
    }

    /**
     * 群已读实时 fail-closed 授权检查：跳过 {@code im:conv:detail}，校验群状态与开放成员 epoch。
     */
    GroupReadAccess resolveGroupReadAccess(String userId, String conversationId) {
        if (isBlank(userId) || isBlank(conversationId)) {
            return GroupReadAccess.UNAUTHORIZED;
        }
        String groupId = extractGroupId(conversationId);
        if (groupId == null) {
            return GroupReadAccess.UNAUTHORIZED;
        }
        Set<String> groupIds = Set.of(groupId);
        Group group = loadGroupsById(groupIds).get(groupId);
        if (!isNormalGroup(group) || group.getGroupType() == null || groupMemberEpochRepository == null) {
            return GroupReadAccess.UNAUTHORIZED;
        }
        long groupVersion = Math.max(0L, group.getMembershipVersion());
        List<MemberVersionRange> ranges = capOpenEpochs(
                loadEpochsByGroup(userId, groupIds).getOrDefault(groupId, List.of()),
                groupVersion);
        if (ranges.isEmpty()) {
            return GroupReadAccess.UNAUTHORIZED;
        }
        return new GroupReadAccess(true, group.getGroupType() == GroupTypeEnum.SUPER_GROUP, ranges, groupVersion);
    }

    /**
     * 复用已通过 {@link #resolveGroupReadAccess} 校验的群类型与成员 epoch 区间解析水位，
     * 避免冷缓存或超级群回退时重复查询群元数据与 {@code im_group_member_epoch}。
     */
    AckWatermark resolveGroupAckWatermark(
            String userId,
            String conversationId,
            GroupReadAccess access,
            MessageHistoryQueryService historyQueryService,
            boolean includeReadSeq) {
        if (access == null || !access.authorized()) {
            return AckWatermark.UNAUTHORIZED;
        }
        return resolveAckWatermarkWithGroup(
                userId, conversationId, access.superGroup(), access.ranges(),
                access.groupMembershipVersion(), historyQueryService, includeReadSeq);
    }

    /**
     * 送达/已读确认专用水位解析：仅需要已发布上界（及可选已读水位），不读取 minSeq。
     *
     * <p>群会话校验正常群状态并按采样 {@code membershipVersion} 封顶开放 epoch，防止并发退群越权。</p>
     */
    AckWatermark resolveAckWatermark(
            String userId,
            String conversationId,
            MessageHistoryQueryService historyQueryService,
            boolean includeReadSeq) {
        if (isBlank(userId) || isBlank(conversationId)) {
            return AckWatermark.UNAUTHORIZED;
        }
        String groupId = extractGroupId(conversationId);
        boolean superGroup = false;
        long groupVersion = 0L;
        List<MemberVersionRange> ranges = null;
        if (groupId != null) {
            Set<String> groupIds = Set.of(groupId);
            Group group = loadGroupsById(groupIds).get(groupId);
            if (groupRepository != null && !isNormalGroup(group)) {
                return AckWatermark.UNAUTHORIZED;
            }
            superGroup = group != null && group.getGroupType() == GroupTypeEnum.SUPER_GROUP;
            groupVersion = group == null ? 0L : Math.max(0L, group.getMembershipVersion());
            if (groupMemberEpochRepository != null) {
                ranges = capOpenEpochs(
                        loadEpochsByGroup(userId, groupIds).getOrDefault(groupId, List.of()),
                        groupVersion);
                if (ranges.isEmpty()) {
                    return AckWatermark.UNAUTHORIZED;
                }
            }
        }
        return resolveAckWatermarkWithGroup(
                userId, conversationId, superGroup, ranges, groupVersion, historyQueryService, includeReadSeq);
    }

    private AckWatermark resolveAckWatermarkWithGroup(
            String userId,
            String conversationId,
            boolean superGroup,
            List<MemberVersionRange> ranges,
            long groupMembershipVersion,
            MessageHistoryQueryService historyQueryService,
            boolean includeReadSeq) {
        ConversationStateStore.PublishedProgress published = conversationStateStore == null
                ? null : conversationStateStore.getConversationPublished(conversationId);
        long publishedMax;
        if (published != null && published.seq() > 0L
                && isPublishedVisibleForRanges(published, ranges, groupMembershipVersion)) {
            publishedMax = published.seq();
        } else {
            publishedMax = historyQueryService == null
                    ? 0L : Math.max(0L, historyQueryService.findMaxPersistedSeq(conversationId, ranges));
        }
        long knownReadSeq = includeReadSeq ? resolveReadSeq(userId, conversationId) : 0L;
        return new AckWatermark(true, superGroup, publishedMax, knownReadSeq);
    }

    /**
     * 批量解析单聊会话（{@code s:}）的已发布上界：单次批量直读 {@code conv:maxSeq}，
     * 跳过无效的 {@code conv:pubState} 读取；缺失正数热水位时批量回源持久化历史。
     */
    Map<String, Long> resolvePrivateAckWatermarksBatch(
            Collection<String> conversationIds,
            MessageHistoryQueryService historyQueryService) {
        if (conversationIds == null || conversationIds.isEmpty()) {
            return Map.of();
        }
        List<String> distinct = new ArrayList<>(new LinkedHashSet<>(conversationIds));
        distinct.removeIf(ConversationVisibilityResolver::isBlank);
        if (distinct.isEmpty()) {
            return Map.of();
        }
        Map<String, Long> hotMaxSeqs = conversationStateStore == null
                ? Map.of() : conversationStateStore.getConversationMaxSeqBatch(distinct);
        Map<String, Long> resolved = new LinkedHashMap<>(distinct.size());
        List<SeqRangeRequest> fallbackRequests = new ArrayList<>();
        for (String convId : distinct) {
            Long hot = hotMaxSeqs == null ? null : hotMaxSeqs.get(convId);
            if (hot != null && hot > 0L) {
                resolved.put(convId, hot);
            } else {
                SeqRangeRequest req = new SeqRangeRequest();
                req.setConversationId(convId);
                req.setVisibleVersionRanges(null);
                fallbackRequests.add(req);
            }
        }
        if (!fallbackRequests.isEmpty() && historyQueryService != null) {
            Map<String, Long> persistedHistoryMax =
                    loadPersistedHistoryMax(historyQueryService, fallbackRequests);
            for (SeqRangeRequest req : fallbackRequests) {
                long persisted = Math.max(0L, persistedHistoryMax.getOrDefault(req.getConversationId(), 0L));
                if (persisted > 0L) {
                    resolved.put(req.getConversationId(), persisted);
                }
            }
        }
        return resolved;
    }

    /**
     * 批量执行群已读实时 fail-closed 授权检查：在批内去重群元数据与按用户聚合的成员 epoch 查询，
     * 严格保持与单条 {@link #resolveGroupReadAccess(String, String)} 一致的准入与封顶语义。
     */
    Map<UserConversationKey, GroupReadAccess> resolveGroupReadAccessBatch(
            Collection<UserConversationKey> keys) {
        if (keys == null || keys.isEmpty()) {
            return Map.of();
        }
        LinkedHashSet<UserConversationKey> distinctKeys = new LinkedHashSet<>(keys);
        Map<UserConversationKey, GroupReadAccess> accessByKey = new LinkedHashMap<>(distinctKeys.size());
        Set<String> groupIds = new LinkedHashSet<>();
        Map<UserConversationKey, String> groupIdByKey = new LinkedHashMap<>(distinctKeys.size());
        for (UserConversationKey key : distinctKeys) {
            if (key == null) {
                continue;
            }
            if (isBlank(key.userId()) || isBlank(key.conversationId())) {
                accessByKey.put(key, GroupReadAccess.UNAUTHORIZED);
                continue;
            }
            String groupId = extractGroupId(key.conversationId());
            if (groupId == null) {
                accessByKey.put(key, GroupReadAccess.UNAUTHORIZED);
                continue;
            }
            groupIds.add(groupId);
            groupIdByKey.put(key, groupId);
        }
        if (groupIdByKey.isEmpty() || groupMemberEpochRepository == null) {
            for (UserConversationKey key : groupIdByKey.keySet()) {
                accessByKey.put(key, GroupReadAccess.UNAUTHORIZED);
            }
            return accessByKey;
        }

        Map<String, Group> groupsById = loadGroupsById(groupIds);
        Map<String, Set<String>> groupIdsByUser = new LinkedHashMap<>();
        for (Map.Entry<UserConversationKey, String> entry : groupIdByKey.entrySet()) {
            Group group = groupsById.get(entry.getValue());
            if (!isNormalGroup(group) || group.getGroupType() == null) {
                accessByKey.put(entry.getKey(), GroupReadAccess.UNAUTHORIZED);
                continue;
            }
            groupIdsByUser.computeIfAbsent(entry.getKey().userId(), ignored -> new LinkedHashSet<>())
                    .add(entry.getValue());
        }
        if (groupIdsByUser.isEmpty()) {
            return accessByKey;
        }

        Map<String, Map<String, List<MemberVersionRange>>> epochsByUser = new HashMap<>(groupIdsByUser.size());
        for (Map.Entry<String, Set<String>> entry : groupIdsByUser.entrySet()) {
            epochsByUser.put(entry.getKey(), loadEpochsByGroup(entry.getKey(), entry.getValue()));
        }

        for (Map.Entry<UserConversationKey, String> entry : groupIdByKey.entrySet()) {
            UserConversationKey key = entry.getKey();
            if (accessByKey.containsKey(key)) {
                continue;
            }
            String groupId = entry.getValue();
            Group group = groupsById.get(groupId);
            long groupVersion = Math.max(0L, group.getMembershipVersion());
            Map<String, List<MemberVersionRange>> userEpochs = epochsByUser.getOrDefault(key.userId(), Map.of());
            List<MemberVersionRange> ranges = capOpenEpochs(
                    userEpochs.getOrDefault(groupId, List.of()),
                    groupVersion);
            if (ranges.isEmpty()) {
                accessByKey.put(key, GroupReadAccess.UNAUTHORIZED);
                continue;
            }
            accessByKey.put(key, new GroupReadAccess(
                    true,
                    group.getGroupType() == GroupTypeEnum.SUPER_GROUP,
                    ranges,
                    groupVersion));
        }
        return accessByKey;
    }

    /**
     * 批量解析已通过 {@link #resolveGroupReadAccessBatch(Collection)} 授权的群会话水位：
     * 单次批量读取 {@code conv:pubState}，按各成员自身版本区间校验热进度归属；
     * 冷缺失或版本不覆盖的项按无键冲突波次批量回源持久化历史。
     */
    Map<UserConversationKey, AckWatermark> resolveGroupAckWatermarksBatch(
            Map<UserConversationKey, GroupReadAccess> authorizedAccessByKey,
            MessageHistoryQueryService historyQueryService) {
        if (authorizedAccessByKey == null || authorizedAccessByKey.isEmpty()) {
            return Map.of();
        }
        Map<UserConversationKey, AckWatermark> results = new LinkedHashMap<>(authorizedAccessByKey.size());
        List<UserConversationKey> authorizedKeys = new ArrayList<>(authorizedAccessByKey.size());
        LinkedHashSet<String> distinctConvIds = new LinkedHashSet<>();
        for (Map.Entry<UserConversationKey, GroupReadAccess> entry : authorizedAccessByKey.entrySet()) {
            UserConversationKey key = entry.getKey();
            GroupReadAccess access = entry.getValue();
            if (key == null) {
                continue;
            }
            if (access == null || !access.authorized() || isBlank(key.conversationId())) {
                results.put(key, AckWatermark.UNAUTHORIZED);
                continue;
            }
            authorizedKeys.add(key);
            distinctConvIds.add(key.conversationId());
        }
        if (authorizedKeys.isEmpty()) {
            return results;
        }

        Map<String, ConversationStateStore.PublishedProgress> publishedByConv = conversationStateStore == null
                ? Map.of()
                : conversationStateStore.getConversationPublishedBatch(new ArrayList<>(distinctConvIds));

        Map<HistoryRangeKey, List<UserConversationKey>> fallbackTargetsByRange = new LinkedHashMap<>();
        for (UserConversationKey key : authorizedKeys) {
            GroupReadAccess access = authorizedAccessByKey.get(key);
            ConversationStateStore.PublishedProgress published =
                    publishedByConv == null ? null : publishedByConv.get(key.conversationId());
            if (published != null && published.seq() > 0L
                    && isPublishedVisibleForRanges(published, access.ranges(), access.groupMembershipVersion())) {
                results.put(key, new AckWatermark(true, access.superGroup(), published.seq(), 0L));
            } else {
                HistoryRangeKey rangeKey = new HistoryRangeKey(key.conversationId(), access.ranges());
                fallbackTargetsByRange.computeIfAbsent(rangeKey, ignored -> new ArrayList<>()).add(key);
            }
        }

        if (!fallbackTargetsByRange.isEmpty()) {
            Map<HistoryRangeKey, Long> persistedMaxByRange = new HashMap<>(fallbackTargetsByRange.size());
            if (historyQueryService != null) {
                List<List<HistoryRangeKey>> waves =
                        partitionNonConflictingHistoryWaves(fallbackTargetsByRange.keySet());
                for (List<HistoryRangeKey> wave : waves) {
                    List<SeqRangeRequest> requests = new ArrayList<>(wave.size());
                    for (HistoryRangeKey rangeKey : wave) {
                        SeqRangeRequest req = new SeqRangeRequest();
                        req.setConversationId(rangeKey.conversationId());
                        req.setVisibleVersionRanges(rangeKey.ranges());
                        requests.add(req);
                    }
                    Map<String, Long> persisted = loadPersistedHistoryMax(historyQueryService, requests);
                    for (HistoryRangeKey rangeKey : wave) {
                        long maxSeq = Math.max(0L, persisted.getOrDefault(rangeKey.conversationId(), 0L));
                        persistedMaxByRange.put(rangeKey, maxSeq);
                    }
                }
            }
            for (Map.Entry<HistoryRangeKey, List<UserConversationKey>> entry : fallbackTargetsByRange.entrySet()) {
                long maxSeq = persistedMaxByRange.getOrDefault(entry.getKey(), 0L);
                for (UserConversationKey key : entry.getValue()) {
                    GroupReadAccess access = authorizedAccessByKey.get(key);
                    results.put(key, new AckWatermark(true, access.superGroup(), maxSeq, 0L));
                }
            }
        }
        return results;
    }

    /**
     * 按用户分组批量查询持久化 {@code read_seq} 下界（供冷缺失回源使用）。
     */
    Map<UserConversationKey, Long> loadPersistedReadSeqsBatch(
            Map<String, ? extends Collection<String>> conversationIdsByUser) {
        if (syncPointRepository == null || conversationIdsByUser == null || conversationIdsByUser.isEmpty()) {
            return Map.of();
        }
        Map<UserConversationKey, Long> persisted = new HashMap<>();
        for (Map.Entry<String, ? extends Collection<String>> entry : conversationIdsByUser.entrySet()) {
            String userId = entry.getKey();
            Collection<String> rawConvIds = entry.getValue();
            if (isBlank(userId) || rawConvIds == null || rawConvIds.isEmpty()) {
                continue;
            }
            List<String> convIds = new ArrayList<>(new LinkedHashSet<>(rawConvIds));
            convIds.removeIf(ConversationVisibilityResolver::isBlank);
            if (convIds.isEmpty()) {
                continue;
            }
            List<UserConversationSyncPoint> syncPoints = syncPointRepository.findByIds(userId, convIds);
            if (syncPoints == null || syncPoints.isEmpty()) {
                continue;
            }
            for (UserConversationSyncPoint sp : syncPoints) {
                if (sp != null && !isBlank(sp.getConversationId())) {
                    persisted.put(
                            new UserConversationKey(userId, sp.getConversationId()),
                            Math.max(0L, sp.getReadSeq()));
                }
            }
        }
        return persisted;
    }

    private static List<List<HistoryRangeKey>> partitionNonConflictingHistoryWaves(
            Collection<HistoryRangeKey> keys) {
        List<List<HistoryRangeKey>> waves = new ArrayList<>();
        List<Set<String>> seenConvIdsByWave = new ArrayList<>();
        for (HistoryRangeKey key : keys) {
            int targetWave = -1;
            for (int i = 0; i < seenConvIdsByWave.size(); i++) {
                if (!seenConvIdsByWave.get(i).contains(key.conversationId())) {
                    targetWave = i;
                    break;
                }
            }
            if (targetWave < 0) {
                List<HistoryRangeKey> wave = new ArrayList<>();
                wave.add(key);
                waves.add(wave);
                Set<String> seen = new HashSet<>();
                seen.add(key.conversationId());
                seenConvIdsByWave.add(seen);
            } else {
                waves.get(targetWave).add(key);
                seenConvIdsByWave.get(targetWave).add(key.conversationId());
            }
        }
        return waves;
    }

    /**
     * 批量解析用户在已授权会话上的统一可见区间与发布水位。
     */
    Map<String, VisibleConversationRange> resolveBatch(
            String userId,
            List<String> conversationIds,
            MessageHistoryQueryService historyQueryService) {
        Map<String, VisibleConversationRange> results = new LinkedHashMap<>();
        if (isBlank(userId) || conversationIds == null || conversationIds.isEmpty()) {
            return results;
        }
        List<String> deduped = conversationIds.stream()
                .filter(id -> !isBlank(id))
                .distinct()
                .toList();
        if (deduped.isEmpty()) {
            return results;
        }

        // 1. 批量加载群元数据与成员生命周期区间（授权与版本确认严格先于进度合并）。
        Set<String> groupIds = new LinkedHashSet<>();
        for (String convId : deduped) {
            String groupId = extractGroupId(convId);
            if (groupId != null) {
                groupIds.add(groupId);
            }
        }
        Map<String, Group> groupsById = loadGroupsById(groupIds);
        Map<String, List<MemberVersionRange>> epochsByGroup = loadEpochsByGroup(userId, groupIds);

        Map<String, Boolean> superGroupFlags = new HashMap<>(deduped.size());
        Map<String, List<MemberVersionRange>> versionRangesByConv = new HashMap<>(deduped.size());
        List<String> authorizedIds = new ArrayList<>(deduped.size());
        for (String convId : deduped) {
            String groupId = extractGroupId(convId);
            if (groupId == null) {
                superGroupFlags.put(convId, false);
                versionRangesByConv.put(convId, null);
                authorizedIds.add(convId);
                continue;
            }
            Group group = groupsById.get(groupId);
            boolean isSuperGroup = group != null && group.getGroupType() == GroupTypeEnum.SUPER_GROUP;
            superGroupFlags.put(convId, isSuperGroup);
            if (groupRepository != null && !isNormalGroup(group)) {
                results.put(convId, new VisibleConversationRange(convId, false, isSuperGroup, 0L, 0L, List.of()));
                continue;
            }
            if (groupMemberEpochRepository != null) {
                long groupVersion = group == null ? 0L : Math.max(0L, group.getMembershipVersion());
                List<MemberVersionRange> ranges = capOpenEpochs(
                        epochsByGroup.getOrDefault(groupId, List.of()),
                        groupVersion);
                if (ranges.isEmpty()) {
                    // 成员版本无法确认时 fail-closed，禁止越界读取群进度。
                    results.put(convId, new VisibleConversationRange(convId, false, isSuperGroup, 0L, 0L, List.of()));
                    continue;
                }
                versionRangesByConv.put(convId, ranges);
            } else {
                versionRangesByConv.put(convId, null);
            }
            authorizedIds.add(convId);
        }
        if (authorizedIds.isEmpty()) {
            return results;
        }

        // 2. 批量读取个人同步位点（minSeq / deletedSeq / readSeq）。
        Map<String, UserConversationSyncPoint> syncPointsByConv = loadSyncPoints(userId, authorizedIds);

        // 3. 所有会话统一读取会话级热发布进度 conv:pubState，群会话按成员版本区间核验归属。
        Map<String, Long> resolvedMaxSeq = new HashMap<>(authorizedIds.size());
        List<SeqRangeRequest> historyFallbackRequests = new ArrayList<>();
        Map<String, ConversationStateStore.PublishedProgress> publishedByConv =
                loadConversationPublished(authorizedIds);

        for (String convId : authorizedIds) {
            List<MemberVersionRange> ranges = versionRangesByConv.get(convId);
            ConversationStateStore.PublishedProgress published = publishedByConv.get(convId);
            String gid = extractGroupId(convId);
            Group group = gid == null ? null : groupsById.get(gid);
            long groupVersion = group == null ? 0L : Math.max(0L, group.getMembershipVersion());
            if (published != null && published.seq() > 0L
                    && isPublishedVisibleForRanges(published, ranges, groupVersion)) {
                resolvedMaxSeq.put(convId, published.seq());
                continue;
            }
            SeqRangeRequest fallbackReq = new SeqRangeRequest();
            fallbackReq.setConversationId(convId);
            fallbackReq.setVisibleVersionRanges(ranges);
            historyFallbackRequests.add(fallbackReq);
        }

        // 4. 热发布缺失或最新消息版本不在当前成员区间内时，从历史存储恢复可证明的已落盘最高可见 seq；
        //    严禁回退读取 im_conversation_sequence 号段预留上界。
        if (!historyFallbackRequests.isEmpty() && historyQueryService != null) {
            Map<String, Long> persistedHistoryMax = loadPersistedHistoryMax(historyQueryService, historyFallbackRequests);
            for (SeqRangeRequest req : historyFallbackRequests) {
                long persistedMax = Math.max(0L, persistedHistoryMax.getOrDefault(req.getConversationId(), 0L));
                resolvedMaxSeq.merge(req.getConversationId(), persistedMax, Math::max);
            }
        }

        for (String convId : authorizedIds) {
            UserConversationSyncPoint sp = syncPointsByConv.get(convId);
            long minSeq = sp == null
                    ? 0L
                    : Math.max(Math.max(0L, sp.getMinSeq()), Math.max(0L, sp.getDeletedSeq()));
            long persistedReadSeq = sp == null ? 0L : Math.max(0L, sp.getReadSeq());
            long maxSeq = Math.max(0L, resolvedMaxSeq.getOrDefault(convId, 0L));
            String gid = extractGroupId(convId);
            Group group = gid == null ? null : groupsById.get(gid);
            long groupVersion = group == null ? 0L : Math.max(0L, group.getMembershipVersion());
            results.put(convId, new VisibleConversationRange(
                    convId,
                    true,
                    Boolean.TRUE.equals(superGroupFlags.get(convId)),
                    minSeq,
                    maxSeq,
                    versionRangesByConv.get(convId),
                    groupVersion,
                    persistedReadSeq));
        }
        return results;
    }

    /** 解析单个会话的已读水位（合并 Redis 热态与持久同步位点下界，防淘汰与异步写交错回退）。 */
    long resolveReadSeq(String userId, String conversationId) {
        if (isBlank(userId) || isBlank(conversationId)) {
            return 0L;
        }
        Long hotReadSeq = conversationStateStore == null
                ? null : conversationStateStore.getUserReadSeq(userId, conversationId);
        long hot = hotReadSeq == null ? 0L : Math.max(0L, hotReadSeq);
        long persisted = syncPointRepository == null
                ? 0L : Math.max(0L, syncPointRepository.getReadSeq(userId, conversationId));
        return Math.max(hot, persisted);
    }

    /** 批量解析用户在多个会话上的已读水位（合并 Redis 热态与持久同步位点下界）。 */
    Map<String, Long> resolveReadSeqBatch(String userId, List<String> conversationIds) {
        if (isBlank(userId) || conversationIds == null || conversationIds.isEmpty()) {
            return Map.of();
        }
        if (conversationIds.size() == 1) {
            String convId = conversationIds.get(0);
            Map<String, Long> single = new LinkedHashMap<>(1);
            single.put(convId, resolveReadSeq(userId, convId));
            return single;
        }
        Map<String, Long> hotRead = conversationStateStore == null
                ? Map.of() : conversationStateStore.getUserReadSeqBatch(userId, conversationIds);
        Map<String, Long> persistedRead = syncPointRepository == null
                ? Map.of() : syncPointRepository.getReadSeqMap(userId, conversationIds);
        Map<String, Long> result = new LinkedHashMap<>(conversationIds.size());
        for (String convId : conversationIds) {
            Long hot = hotRead == null ? null : hotRead.get(convId);
            Long persisted = persistedRead == null ? null : persistedRead.get(convId);
            result.put(convId, Math.max(
                    hot == null ? 0L : Math.max(0L, hot),
                    persisted == null ? 0L : Math.max(0L, persisted)));
        }
        return result;
    }

    private static boolean isPublishedVisibleForRanges(
            ConversationStateStore.PublishedProgress published,
            List<MemberVersionRange> ranges,
            long groupMembershipVersion) {
        if (ranges == null) {
            return true;
        }
        if (ranges.isEmpty()) {
            return false;
        }
        if (published.membershipVersion() > 0L) {
            return MemberVersionRange.anyContains(ranges, published.membershipVersion());
        }
        // 热状态缺失消息版本时，仅对自首版持续在群成员可证明该进度归属；中途加群或退群重入须回源历史核实。
        long capExclusive = (groupMembershipVersion > 0L && groupMembershipVersion < Long.MAX_VALUE)
                ? groupMembershipVersion + 1L
                : Long.MAX_VALUE;
        for (MemberVersionRange range : ranges) {
            if (range != null
                    && range.getJoinedVersion() > 0L
                    && range.getJoinedVersion() <= 1L
                    && (range.getLeftVersionExclusive() == Long.MAX_VALUE
                            || range.getLeftVersionExclusive() == capExclusive)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 将开放成员区间 {@code [joinedVersion, Long.MAX_VALUE)} 按本次采样的群 {@code membershipVersion}
     * 封顶为 {@code [joinedVersion, membershipVersion + 1)}，消除并发退群读取新版本消息的越权窗口。
     */
    static List<MemberVersionRange> capOpenEpochs(List<MemberVersionRange> ranges, long groupMembershipVersion) {
        if (ranges == null || ranges.isEmpty()) {
            return List.of();
        }
        if (groupMembershipVersion <= 0L) {
            return ranges;
        }
        long capExclusive = groupMembershipVersion == Long.MAX_VALUE
                ? Long.MAX_VALUE
                : groupMembershipVersion + 1L;
        List<MemberVersionRange> capped = new ArrayList<>(ranges.size());
        for (MemberVersionRange range : ranges) {
            if (range == null || range.getJoinedVersion() <= 0L
                    || range.getLeftVersionExclusive() <= range.getJoinedVersion()) {
                continue;
            }
            if (range.getLeftVersionExclusive() == Long.MAX_VALUE) {
                if (range.getJoinedVersion() < capExclusive) {
                    capped.add(new MemberVersionRange(range.getJoinedVersion(), capExclusive));
                }
            } else {
                capped.add(range);
            }
        }
        return capped;
    }

    private Map<String, Group> loadGroupsById(Set<String> groupIds) {
        if (groupRepository == null || groupIds.isEmpty()) {
            return Map.of();
        }
        Map<String, Group> map = new HashMap<>(groupIds.size());
        if (groupIds.size() == 1) {
            String groupId = groupIds.iterator().next();
            groupRepository.findById(groupId).ifPresent(group -> map.put(groupId, group));
            if (map.isEmpty()) {
                List<Group> loaded = groupRepository.findByIds(List.of(groupId));
                if (loaded != null) {
                    for (Group group : loaded) {
                        if (group != null && !isBlank(group.getGroupId())) {
                            map.put(group.getGroupId(), group);
                        }
                    }
                }
            }
            return map;
        }
        List<Group> loaded = groupRepository.findByIds(new ArrayList<>(groupIds));
        if (loaded != null) {
            for (Group group : loaded) {
                if (group != null && !isBlank(group.getGroupId())) {
                    map.put(group.getGroupId(), group);
                }
            }
        }
        return map;
    }

    private Map<String, List<MemberVersionRange>> loadEpochsByGroup(String userId, Set<String> groupIds) {
        return loadActiveEpochsByGroup(groupMemberEpochRepository, userId, groupIds);
    }

    /**
     * 批量加载用户当前仍存在开放 epoch（{@code leftVersionExclusive == Long.MAX_VALUE}）的群可见版本区间；
     * 已离群或无有效记录的群按 fail-closed 过滤。
     */
    static Map<String, List<MemberVersionRange>> loadActiveEpochsByGroup(
            GroupMemberEpochRepository groupMemberEpochRepository,
            String userId,
            Set<String> groupIds) {
        if (groupMemberEpochRepository == null || groupIds == null || groupIds.isEmpty()) {
            return Map.of();
        }
        List<GroupMemberEpoch> epochs = groupMemberEpochRepository.findForUser(userId, new ArrayList<>(groupIds));
        if (epochs == null || epochs.isEmpty()) {
            return Map.of();
        }
        Map<String, List<MemberVersionRange>> grouped = new HashMap<>(groupIds.size());
        Map<String, Boolean> hasOpenByGroup = new HashMap<>(groupIds.size());
        for (GroupMemberEpoch epoch : epochs) {
            if (epoch == null || isBlank(epoch.getGroupId())
                    || epoch.getJoinedVersion() <= 0L
                    || epoch.getLeftVersionExclusive() <= epoch.getJoinedVersion()) {
                continue;
            }
            grouped.computeIfAbsent(epoch.getGroupId(), ignored -> new ArrayList<>())
                    .add(new MemberVersionRange(epoch.getJoinedVersion(), epoch.getLeftVersionExclusive()));
            if (epoch.getLeftVersionExclusive() == Long.MAX_VALUE) {
                hasOpenByGroup.put(epoch.getGroupId(), Boolean.TRUE);
            }
        }
        // 仅保留当前仍有有效开放 epoch 的群，已离群但未清理的旧记录一律 fail-closed。
        Map<String, List<MemberVersionRange>> activeOnly = new HashMap<>(grouped.size());
        for (Map.Entry<String, List<MemberVersionRange>> entry : grouped.entrySet()) {
            if (Boolean.TRUE.equals(hasOpenByGroup.get(entry.getKey()))) {
                activeOnly.put(entry.getKey(), entry.getValue());
            }
        }
        return activeOnly;
    }

    private Map<String, UserConversationSyncPoint> loadSyncPoints(String userId, List<String> conversationIds) {
        if (syncPointRepository == null || conversationIds.isEmpty()) {
            return Map.of();
        }
        List<UserConversationSyncPoint> loaded = syncPointRepository.findByIds(userId, conversationIds);
        if (loaded == null || loaded.isEmpty()) {
            return Map.of();
        }
        Map<String, UserConversationSyncPoint> map = new HashMap<>(loaded.size());
        for (UserConversationSyncPoint sp : loaded) {
            if (sp != null && !isBlank(sp.getConversationId())) {
                map.put(sp.getConversationId(), sp);
            }
        }
        return map;
    }

    private Map<String, ConversationStateStore.PublishedProgress> loadConversationPublished(
            List<String> conversationIds) {
        if (conversationStateStore == null || conversationIds.isEmpty()) {
            return Map.of();
        }
        if (conversationIds.size() == 1) {
            String convId = conversationIds.get(0);
            ConversationStateStore.PublishedProgress progress =
                    conversationStateStore.getConversationPublished(convId);
            return progress != null && progress.seq() > 0L ? Map.of(convId, progress) : Map.of();
        }
        Map<String, ConversationStateStore.PublishedProgress> batch =
                conversationStateStore.getConversationPublishedBatch(conversationIds);
        return batch == null ? Map.of() : batch;
    }

    private Set<String> findLogicallyHiddenSyntheticSuperGroups(
            String userId,
            List<String> candidateConvIds,
            MessageHistoryQueryService historyQueryService) {
        if (syncPointRepository == null || candidateConvIds == null || candidateConvIds.isEmpty()) {
            return Set.of();
        }
        List<UserConversationSyncPoint> syncPoints = syncPointRepository.findByIds(userId, candidateConvIds);
        if (syncPoints == null || syncPoints.isEmpty()) {
            return Set.of();
        }
        Map<String, Long> deletedSeqByConv = new LinkedHashMap<>();
        Map<String, Long> persistedMaxByConv = new HashMap<>();
        for (UserConversationSyncPoint sp : syncPoints) {
            if (sp != null && !isBlank(sp.getConversationId()) && sp.getDeletedSeq() >= 0L) {
                deletedSeqByConv.put(sp.getConversationId(), sp.getDeletedSeq());
                persistedMaxByConv.put(sp.getConversationId(), Math.max(0L, sp.getMaxSeq()));
            }
        }
        if (deletedSeqByConv.isEmpty()) {
            return Set.of();
        }
        Map<String, VisibleConversationRange> ranges =
                resolveBatch(userId, new ArrayList<>(deletedSeqByConv.keySet()), historyQueryService);
        Set<String> hidden = new HashSet<>();
        for (Map.Entry<String, Long> entry : deletedSeqByConv.entrySet()) {
            String convId = entry.getKey();
            long deletedSeq = entry.getValue();
            VisibleConversationRange range = ranges.get(convId);
            if (range == null || !range.authorized()) {
                hidden.add(convId);
                continue;
            }
            long visibleMaxSeq = Math.max(0L, range.publishedMaxSeq());
            if (historyQueryService == null && visibleMaxSeq == 0L) {
                visibleMaxSeq = persistedMaxByConv.getOrDefault(convId, 0L);
            }
            if (visibleMaxSeq <= deletedSeq) {
                hidden.add(convId);
            }
        }
        return hidden;
    }

    private Map<String, Long> loadPersistedHistoryMax(
            MessageHistoryQueryService historyQueryService,
            List<SeqRangeRequest> requests) {
        if (requests.size() == 1) {
            SeqRangeRequest single = requests.get(0);
            long maxSeq = historyQueryService.findMaxPersistedSeq(
                    single.getConversationId(), single.getVisibleVersionRanges());
            return maxSeq > 0L ? Map.of(single.getConversationId(), maxSeq) : Map.of();
        }
        if (requests.size() <= HISTORY_MAX_BATCH_SIZE) {
            Map<String, Long> batch = historyQueryService.findMaxPersistedSeqBatch(requests);
            return batch == null ? Map.of() : batch;
        }
        Map<String, Long> merged = new LinkedHashMap<>(requests.size());
        for (int i = 0; i < requests.size(); i += HISTORY_MAX_BATCH_SIZE) {
            int end = Math.min(requests.size(), i + HISTORY_MAX_BATCH_SIZE);
            List<SeqRangeRequest> chunk = new ArrayList<>(requests.subList(i, end));
            Map<String, Long> batch = historyQueryService.findMaxPersistedSeqBatch(chunk);
            if (batch != null && !batch.isEmpty()) {
                merged.putAll(batch);
            }
        }
        return merged;
    }

    private Set<String> findMemberGroupIds(String userId, List<String> groupIds) {
        Set<String> members = new HashSet<>(groupIds.size());
        if (groupIds.size() == 1) {
            String groupId = groupIds.get(0);
            if (groupMemberRepository.existsByGroupAndUser(groupId, userId)) {
                members.add(groupId);
            }
            return members;
        }
        List<GroupMember> loaded = groupMemberRepository.findInGroups(userId, groupIds);
        if (loaded != null) {
            for (GroupMember member : loaded) {
                if (member != null && !isBlank(member.getGroupId())) {
                    members.add(member.getGroupId());
                }
            }
        }
        return members;
    }

    private static boolean isNormalGroup(Group group) {
        return group != null && group.getStatus() == GroupStatusEnum.NORMAL;
    }

    private static boolean isActiveSuperGroup(Group group) {
        return isNormalGroup(group) && group.getGroupType() == GroupTypeEnum.SUPER_GROUP;
    }

    private static UserConversation syntheticSuperGroupView(String userId, String conversationId, String groupId) {
        UserConversation view = new UserConversation();
        view.setOwnerUserId(userId);
        view.setConversationId(conversationId);
        view.setChatType(ChatType.GROUP.getCode());
        view.setTargetId(groupId);
        return view;
    }

    private static String extractGroupId(String conversationId) {
        if (conversationId == null) {
            return null;
        }
        if (conversationId.startsWith("g:") && conversationId.length() > 2) {
            return conversationId.substring(2);
        }
        if (conversationId.startsWith("ng:") && conversationId.length() > 3) {
            return conversationId.substring(3);
        }
        return null;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
