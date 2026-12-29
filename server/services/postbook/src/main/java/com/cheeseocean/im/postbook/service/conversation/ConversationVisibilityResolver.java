package com.cheeseocean.im.postbook.service.conversation;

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
 *   <li>普通群与单聊维持个人可见进度，超级群对有效成员读取群级发布进度并应用成员版本区间，
 *       旧个人缓存与迟到未读回填不得截断超级群进度；</li>
 *   <li>群成员版本区间无法确认时 fail-closed，拒绝越界读取。</li>
 * </ul></p>
 *
 * @author xxxcrel
 */
@Component
final class ConversationVisibilityResolver {

    /** 单会话在指定授权快照下的统一可见水位与版本区间。 */
    record VisibleConversationRange(
            String conversationId,
            boolean authorized,
            boolean superGroup,
            long minSeq,
            long publishedMaxSeq,
            List<MemberVersionRange> visibleVersionRanges,
            long groupMembershipVersion) {

        VisibleConversationRange(
                String conversationId,
                boolean authorized,
                boolean superGroup,
                long minSeq,
                long publishedMaxSeq,
                List<MemberVersionRange> visibleVersionRanges) {
            this(conversationId, authorized, superGroup, minSeq, publishedMaxSeq, visibleVersionRanges, 0L);
        }
    }

    /** 送达/已读确认所需的最小水位：授权结果、是否超级群、已发布上界与已知已读水位。 */
    record AckWatermark(boolean authorized, boolean superGroup, long publishedMaxSeq, long knownReadSeq) {
        static final AckWatermark UNAUTHORIZED = new AckWatermark(false, false, 0L, 0L);
    }

    /** 群已读快路径授权结果：仅校验实时成员资格与群类型，不读取 im:conv:detail。 */
    record GroupReadAccess(boolean authorized, boolean superGroup, List<MemberVersionRange> ranges) {
        static final GroupReadAccess UNAUTHORIZED = new GroupReadAccess(false, false, List.of());
    }

    /** 全量分页同步使用的排序会话条目（按活跃时间降序、会话 ID 升序稳定排列）。 */
    record OrderedConversationEntry(String conversationId, long sortTime) {
        String toCursor() {
            return sortTime + "|" + conversationId;
        }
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
     */
    UserConversation resolveAuthorizedConversation(
            ConversationService conversationService,
            String userId,
            String conversationId) {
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
        return syntheticSuperGroupView(userId, conversationId, groupId);
    }

    /**
     * 解析用户在指定请求范围内可见的会话 ID 列表，兼容无持久化视图行的超级群有效成员。
     */
    List<String> resolveVisibleConversationIds(
            ConversationService conversationService,
            String userId,
            List<String> requestedConversationIds) {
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
                    if (groups != null) {
                        for (Group group : groups) {
                            if (isActiveSuperGroup(group)) {
                                visible.add(ConversationIdUtil.group(group.getGroupId()));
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
        for (String groupId : superGroupIds) {
            if (memberGroupIds.contains(groupId)) {
                List<String> convs = missingGroupConvs.get(groupId);
                if (convs != null) {
                    visible.addAll(convs);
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
                    if (groups != null) {
                        for (Group group : groups) {
                            if (isActiveSuperGroup(group)) {
                                sortTimeByConv.putIfAbsent(ConversationIdUtil.group(group.getGroupId()), 0L);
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
     * 冷未读历史回源完成后、回填 Redis 热缓存前二次校验 minSeq/deletedSeq 与群成员版本是否仍与读取快照一致，
     * 防止扫描期间并发清空会话或退群/变更版本导致脏未读写入热缓存。
     */
    Set<String> validateWarmSnapshotsBatch(
            String userId,
            Collection<VisibleConversationRange> candidates) {
        if (isBlank(userId) || candidates == null || candidates.isEmpty()) {
            return Set.of();
        }
        List<String> convIds = new ArrayList<>(candidates.size());
        Set<String> groupIds = new LinkedHashSet<>();
        for (VisibleConversationRange candidate : candidates) {
            if (candidate == null || isBlank(candidate.conversationId())) {
                continue;
            }
            convIds.add(candidate.conversationId());
            if (candidate.groupMembershipVersion() > 0L) {
                String gid = extractGroupId(candidate.conversationId());
                if (gid != null) {
                    groupIds.add(gid);
                }
            }
        }
        Map<String, UserConversationSyncPoint> latestSyncPoints = loadSyncPoints(userId, convIds);
        Map<String, Group> latestGroups = groupIds.isEmpty() ? Map.of() : loadGroupsById(groupIds);
        Set<String> valid = new LinkedHashSet<>(convIds.size());
        for (VisibleConversationRange candidate : candidates) {
            if (candidate == null || isBlank(candidate.conversationId())) {
                continue;
            }
            String convId = candidate.conversationId();
            UserConversationSyncPoint sp = latestSyncPoints.get(convId);
            if (sp != null) {
                long latestMin = Math.max(Math.max(0L, sp.getMinSeq()), Math.max(0L, sp.getDeletedSeq()));
                if (latestMin > candidate.minSeq()) {
                    continue;
                }
            }
            if (candidate.groupMembershipVersion() > 0L && groupRepository != null) {
                String gid = extractGroupId(convId);
                Group latestGroup = gid == null ? null : latestGroups.get(gid);
                if (latestGroup == null || latestGroup.getMembershipVersion() != candidate.groupMembershipVersion()) {
                    continue;
                }
            }
            valid.add(convId);
        }
        return valid;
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
        if (group == null || group.getStatus() != GroupStatusEnum.NORMAL || group.getGroupType() == null
                || groupMemberEpochRepository == null) {
            return GroupReadAccess.UNAUTHORIZED;
        }
        List<MemberVersionRange> ranges = loadEpochsByGroup(userId, groupIds).getOrDefault(groupId, List.of());
        if (ranges.isEmpty()) {
            return GroupReadAccess.UNAUTHORIZED;
        }
        return new GroupReadAccess(true, group.getGroupType() == GroupTypeEnum.SUPER_GROUP, ranges);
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
                userId, conversationId, access.superGroup(), access.ranges(), historyQueryService, includeReadSeq);
    }

    /**
     * 送达/已读确认专用水位解析：仅需要已发布上界（及可选已读水位），不读取 minSeq。
     *
     * <p>Redis 热水位存在时不查询 {@code sync_point}；群成员版本区间无法确认时仍 fail-closed。
     * 热水位缺失时回退 {@link #resolveSingle}，语义与统一解析一致。</p>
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
        List<MemberVersionRange> ranges = null;
        if (groupId != null) {
            Set<String> groupIds = Set.of(groupId);
            Group group = loadGroupsById(groupIds).get(groupId);
            superGroup = group != null && group.getGroupType() == GroupTypeEnum.SUPER_GROUP;
            if (groupMemberEpochRepository != null) {
                ranges = loadEpochsByGroup(userId, groupIds).getOrDefault(groupId, List.of());
                if (ranges.isEmpty()) {
                    return AckWatermark.UNAUTHORIZED;
                }
            }
        }
        return resolveAckWatermarkWithGroup(
                userId, conversationId, superGroup, ranges, historyQueryService, includeReadSeq);
    }

    private AckWatermark resolveAckWatermarkWithGroup(
            String userId,
            String conversationId,
            boolean superGroup,
            List<MemberVersionRange> ranges,
            MessageHistoryQueryService historyQueryService,
            boolean includeReadSeq) {
        if (superGroup) {
            ConversationStateStore.PublishedProgress published = conversationStateStore == null
                    ? null : conversationStateStore.getConversationPublished(conversationId);
            if (published != null && published.seq() > 0L && isPublishedVisibleForRanges(published, ranges)) {
                long knownReadSeq = includeReadSeq ? resolveReadSeq(userId, conversationId) : 0L;
                return new AckWatermark(true, true, published.seq(), knownReadSeq);
            }
            long persistedMax = 0L;
            if (historyQueryService != null) {
                persistedMax = Math.max(0L, historyQueryService.findMaxPersistedSeq(conversationId, ranges));
            }
            long knownReadSeq = includeReadSeq ? resolveReadSeq(userId, conversationId) : 0L;
            return new AckWatermark(true, true, persistedMax, knownReadSeq);
        }
        Long hotUserMax = conversationStateStore == null
                ? null : conversationStateStore.getUserMaxSeq(userId, conversationId);
        if (hotUserMax != null && hotUserMax > 0L) {
            long knownReadSeq = includeReadSeq ? resolveReadSeq(userId, conversationId) : 0L;
            return new AckWatermark(true, false, hotUserMax, knownReadSeq);
        }
        VisibleConversationRange visible = resolveSingle(userId, conversationId, historyQueryService);
        if (!visible.authorized()) {
            return AckWatermark.UNAUTHORIZED;
        }
        long knownReadSeq = includeReadSeq ? resolveReadSeq(userId, conversationId) : 0L;
        return new AckWatermark(true, visible.superGroup(), visible.publishedMaxSeq(), knownReadSeq);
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
            if (groupMemberEpochRepository != null) {
                List<MemberVersionRange> ranges = epochsByGroup.getOrDefault(groupId, List.of());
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

        // 2. 批量读取个人同步位点（minSeq 与 persistedUserMaxSeq）。
        Map<String, UserConversationSyncPoint> syncPointsByConv = loadSyncPoints(userId, authorizedIds);
        List<String> superGroupConvIds = new ArrayList<>();
        List<String> personalConvIds = new ArrayList<>();
        for (String convId : authorizedIds) {
            if (Boolean.TRUE.equals(superGroupFlags.get(convId))) {
                superGroupConvIds.add(convId);
            } else {
                personalConvIds.add(convId);
            }
        }

        // 3. 非超级群维持个人可见进度（hotUserMax / persistedUserMax 统一优先级，单查批查完全一致）。
        Map<String, Long> hotUserMaxByConv = loadHotUserMax(userId, personalConvIds);
        Map<String, Long> resolvedMaxSeq = new HashMap<>(authorizedIds.size());
        List<String> needPublishedProgressIds = new ArrayList<>(superGroupConvIds);
        List<SeqRangeRequest> historyFallbackRequests = new ArrayList<>();

        for (String convId : personalConvIds) {
            Long cachedUserMax = hotUserMaxByConv.get(convId);
            long hotUserMax = cachedUserMax == null ? 0L : Math.max(0L, cachedUserMax);
            long persistedUserMax = readPersistedUserMax(userId, convId, syncPointsByConv, personalConvIds.size() == 1);
            long personalMax = Math.max(hotUserMax, persistedUserMax);
            if (personalMax > 0L) {
                resolvedMaxSeq.put(convId, personalMax);
                // 有持久个人位点但缺热缓存时，位点只能证明已知下界；历史中可能已有更晚提交消息。
                // 用一次批量可见历史查询补齐冷缓存尾部，绝不以无授权的全局发布上界代替。
                if (hotUserMax <= 0L && persistedUserMax > 0L && historyQueryService != null) {
                    SeqRangeRequest request = new SeqRangeRequest();
                    request.setConversationId(convId);
                    request.setVisibleVersionRanges(versionRangesByConv.get(convId));
                    historyFallbackRequests.add(request);
                }
            } else {
                needPublishedProgressIds.add(convId);
            }
        }

        // 4. 超级群（及个人热/持久均缺失的会话）读取群级/会话级热发布进度，按成员版本区间核验归属。
        Map<String, ConversationStateStore.PublishedProgress> publishedByConv =
                loadConversationPublished(needPublishedProgressIds);

        for (String convId : needPublishedProgressIds) {
            List<MemberVersionRange> ranges = versionRangesByConv.get(convId);
            ConversationStateStore.PublishedProgress published = publishedByConv.get(convId);
            if (published != null && published.seq() > 0L && isPublishedVisibleForRanges(published, ranges)) {
                resolvedMaxSeq.put(convId, published.seq());
                continue;
            }
            SeqRangeRequest fallbackReq = new SeqRangeRequest();
            fallbackReq.setConversationId(convId);
            fallbackReq.setVisibleVersionRanges(ranges);
            historyFallbackRequests.add(fallbackReq);
        }

        // 5. 热发布缺失或最新消息版本不在当前成员区间内时，从历史存储恢复可证明的已落盘最高可见 seq；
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
                    groupVersion));
        }
        return results;
    }

    /** 解析单个会话的已读水位（优先 Redis 热态，回退持久同步位点）。 */
    long resolveReadSeq(String userId, String conversationId) {
        if (isBlank(userId) || isBlank(conversationId)) {
            return 0L;
        }
        Long hotReadSeq = conversationStateStore == null
                ? null : conversationStateStore.getUserReadSeq(userId, conversationId);
        if (hotReadSeq != null && hotReadSeq > 0L) {
            return hotReadSeq;
        }
        return syncPointRepository == null ? 0L : Math.max(0L, syncPointRepository.getReadSeq(userId, conversationId));
    }

    /** 批量解析用户在多个会话上的已读水位（单会话复用单查路径）。 */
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
        List<String> missHot = new ArrayList<>();
        for (String convId : conversationIds) {
            Long hot = hotRead == null ? null : hotRead.get(convId);
            if (hot == null || hot <= 0L) {
                missHot.add(convId);
            }
        }
        Map<String, Long> persistedRead = (!missHot.isEmpty() && syncPointRepository != null)
                ? syncPointRepository.getReadSeqMap(userId, missHot)
                : Map.of();
        Map<String, Long> result = new LinkedHashMap<>(conversationIds.size());
        for (String convId : conversationIds) {
            Long hot = hotRead == null ? null : hotRead.get(convId);
            if (hot != null && hot > 0L) {
                result.put(convId, hot);
            } else {
                Long persisted = persistedRead == null ? null : persistedRead.get(convId);
                result.put(convId, persisted == null ? 0L : Math.max(0L, persisted));
            }
        }
        return result;
    }

    private static boolean isPublishedVisibleForRanges(
            ConversationStateStore.PublishedProgress published,
            List<MemberVersionRange> ranges) {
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
        return MemberVersionRange.coversAllVersions(ranges);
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

    private long readPersistedUserMax(
            String userId,
            String conversationId,
            Map<String, UserConversationSyncPoint> syncPointsByConv,
            boolean singleItemFallback) {
        UserConversationSyncPoint sp = syncPointsByConv.get(conversationId);
        if (sp != null && sp.getMaxSeq() > 0L) {
            return sp.getMaxSeq();
        }
        if (singleItemFallback && syncPointRepository != null) {
            return Math.max(0L, syncPointRepository.getMaxSeq(userId, conversationId));
        }
        return 0L;
    }

    private Map<String, Long> loadHotUserMax(String userId, List<String> conversationIds) {
        if (conversationStateStore == null || conversationIds.isEmpty()) {
            return Map.of();
        }
        if (conversationIds.size() == 1) {
            String convId = conversationIds.get(0);
            Long value = conversationStateStore.getUserMaxSeq(userId, convId);
            return value != null && value > 0L ? Map.of(convId, value) : Map.of();
        }
        Map<String, Long> batch = conversationStateStore.getUserMaxSeqBatch(userId, conversationIds);
        return batch == null ? Map.of() : batch;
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

    private Map<String, Long> loadPersistedHistoryMax(
            MessageHistoryQueryService historyQueryService,
            List<SeqRangeRequest> requests) {
        if (requests.size() == 1) {
            SeqRangeRequest single = requests.get(0);
            long maxSeq = historyQueryService.findMaxPersistedSeq(
                    single.getConversationId(), single.getVisibleVersionRanges());
            return maxSeq > 0L ? Map.of(single.getConversationId(), maxSeq) : Map.of();
        }
        Map<String, Long> batch = historyQueryService.findMaxPersistedSeqBatch(requests);
        return batch == null ? Map.of() : batch;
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

    private static boolean isActiveSuperGroup(Group group) {
        return group != null
                && group.getGroupType() == GroupTypeEnum.SUPER_GROUP
                && (group.getStatus() == null || group.getStatus() == GroupStatusEnum.NORMAL);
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
