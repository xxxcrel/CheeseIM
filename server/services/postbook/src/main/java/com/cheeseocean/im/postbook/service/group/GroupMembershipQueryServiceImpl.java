package com.cheeseocean.im.postbook.service.group;

import com.cheeseocean.im.common.api.business.domain.Group;
import com.cheeseocean.im.common.api.business.domain.GroupMember;
import com.cheeseocean.im.common.api.business.domain.GroupMemberEpoch;
import com.cheeseocean.im.common.api.enums.GroupTypeEnum;
import com.cheeseocean.im.common.api.group.GroupFanoutReceivePermissionResult;
import com.cheeseocean.im.common.api.group.GroupMemberPage;
import com.cheeseocean.im.common.api.group.GroupMembershipQueryService;
import com.cheeseocean.im.common.core.business.repository.GroupMemberEpochRepository;
import com.cheeseocean.im.common.core.business.repository.GroupMemberRepository;
import com.cheeseocean.im.common.core.business.repository.GroupRepository;
import lombok.RequiredArgsConstructor;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 群成员列表与分页查询 RPC 服务实现。
 *
 * @author xxxcrel
 */
@Service
@DubboService
@RequiredArgsConstructor
public class GroupMembershipQueryServiceImpl implements GroupMembershipQueryService {

    private final GroupMemberRepository groupMemberRepository;
    private final GroupMemberEpochRepository groupMemberEpochRepository;
    private final GroupRepository groupRepository;

    @Override
    public List<String> queryConversationMembers(String conversationId) {
        if (conversationId == null) {
            return new ArrayList<>();
        }
        String groupId = stripGroupPrefix(conversationId);
        if (groupId == null) {
            return new ArrayList<>();
        }
        return groupMemberRepository.findByGroupId(groupId)
                .stream()
                .map(member -> member.getUserId())
                .toList();
    }

    @Override
    public List<String> queryGroupMembers(String groupId) {
        if (groupId == null || groupId.isBlank()) {
            return new ArrayList<>();
        }
        return groupMemberRepository.findByGroupId(groupId)
                .stream()
                .map(member -> member.getUserId())
                .toList();
    }

    @Override
    public GroupMemberPage queryGroupMembersPage(
            String groupId,
            long snapshotVersion,
            long afterJoinedVersion,
            String afterUserId,
            String afterEpochId,
            int limit) {
        GroupMemberPage page = new GroupMemberPage();
        if (groupId == null || groupId.isBlank()) {
            return page;
        }
        if (snapshotVersion <= 0L) {
            throw new IllegalStateException(
                    "Group membership epoch baseline is unavailable: groupId=" + groupId);
        }
        int pageSize = Math.min(2_000, Math.max(1, limit));
        List<GroupMemberEpoch> loaded = groupMemberEpochRepository.findPage(
                groupId, snapshotVersion, afterJoinedVersion, afterUserId, afterEpochId, pageSize);
        boolean hasMore = loaded.size() > pageSize;
        List<GroupMemberEpoch> visible = hasMore ? loaded.subList(0, pageSize) : loaded;
        page.setUserIds(visible.stream().map(GroupMemberEpoch::getUserId).toList());
        page.setHasMore(hasMore);
        if (!visible.isEmpty()) {
            GroupMemberEpoch last = visible.get(visible.size() - 1);
            page.setNextJoinedVersion(last.getJoinedVersion());
            page.setNextUserId(last.getUserId());
            page.setNextEpochId(last.getEpochId());
        }
        return page;
    }

    @Override
    public GroupFanoutReceivePermissionResult checkFanoutReceivePermissions(
            String groupId, long pageMembershipVersion, List<String> pageMemberIds) {
        if (groupId == null || groupId.isBlank() || pageMembershipVersion <= 0L
                || pageMemberIds == null || pageMemberIds.isEmpty()) {
            return new GroupFanoutReceivePermissionResult();
        }
        Group group = groupRepository.findById(groupId).orElse(null);
        if (group == null || !group.isNormal() || group.getMembershipVersion() <= 0L) {
            return new GroupFanoutReceivePermissionResult();
        }
        List<String> candidates = pageMemberIds.stream()
                .filter(memberId -> memberId != null && !memberId.isBlank())
                .distinct()
                .toList();
        long currentMembershipVersion = group.getMembershipVersion();
        if (currentMembershipVersion == pageMembershipVersion || candidates.isEmpty()) {
            return new GroupFanoutReceivePermissionResult(currentMembershipVersion, candidates);
        }
        Set<String> currentMembers = new HashSet<>();
        for (GroupMember member : groupMemberRepository.find(groupId, candidates)) {
            currentMembers.add(member.getUserId());
        }
        List<String> authorizedMembers = candidates.stream().filter(currentMembers::contains).toList();
        return new GroupFanoutReceivePermissionResult(currentMembershipVersion, authorizedMembers);
    }

    @Override
    public boolean isGroupMember(String groupId, String userId) {
        return groupId != null
                && userId != null
                && groupMemberRepository.existsByGroupAndUser(groupId, userId);
    }

    @Override
    public Group queryGroup(String groupId) {
        if (groupId == null || groupId.isBlank()) {
            return null;
        }
        return groupRepository.findById(groupId).orElse(null);
    }

    @Override
    public List<Group> queryMemberGroups(String userId, List<String> groupIds) {
        if (userId == null || userId.isBlank() || groupIds == null || groupIds.isEmpty()) {
            return List.of();
        }
        List<String> deduped = new ArrayList<>(new LinkedHashSet<>(groupIds.stream()
                .filter(id -> id != null && !id.isBlank())
                .toList()));
        if (deduped.isEmpty()) {
            return List.of();
        }
        List<GroupMember> memberships = groupMemberRepository.findInGroups(userId, deduped);
        if (memberships == null || memberships.isEmpty()) {
            return List.of();
        }
        Set<String> memberGroupIds = new LinkedHashSet<>();
        for (GroupMember member : memberships) {
            if (member != null && member.getGroupId() != null && !member.getGroupId().isBlank()) {
                memberGroupIds.add(member.getGroupId());
            }
        }
        if (memberGroupIds.isEmpty()) {
            return List.of();
        }
        List<Group> loaded = groupRepository.findByIds(new ArrayList<>(memberGroupIds));
        if (loaded == null || loaded.isEmpty()) {
            return List.of();
        }
        Map<String, Group> byId = new HashMap<>(loaded.size());
        for (Group group : loaded) {
            if (group != null && group.getGroupId() != null) {
                byId.put(group.getGroupId(), group);
            }
        }
        List<Group> ordered = new ArrayList<>(byId.size());
        for (String groupId : deduped) {
            Group group = byId.get(groupId);
            if (group != null) {
                ordered.add(group);
            }
        }
        return ordered;
    }

    @Override
    public GroupTypeEnum queryGroupType(String groupId) {
        if (groupId == null || groupId.isBlank()) {
            return null;
        }
        Group group = queryGroup(groupId);
        return group == null ? null : group.getGroupType();
    }

    @Override
    public List<GroupMember> queryGroupMemberDetails(String groupId) {
        if (groupId == null || groupId.isBlank()) {
            return List.of();
        }
        List<GroupMember> members = new ArrayList<>(groupMemberRepository.findByGroupId(groupId));
        members.sort(Comparator
                .comparingInt((GroupMember member) -> member.getRoleLevel() == null ? 0 : member.getRoleLevel().rank())
                .reversed()
                .thenComparingLong(GroupMember::getJoinTime)
                .thenComparing(member -> member.getUserId() == null ? "" : member.getUserId()));
        return members;
    }

    @Override
    public GroupMember queryGroupMember(String groupId, String userId) {
        if (groupId == null || groupId.isBlank() || userId == null || userId.isBlank()) {
            return null;
        }
        return groupMemberRepository.findByGroupAndUser(groupId, userId).orElse(null);
    }

    @Override
    public long countGroupMembers(String groupId) {
        if (groupId == null || groupId.isBlank()) {
            return 0L;
        }
        return groupMemberRepository.countByGroupId(groupId);
    }

    /**
     * 解析会话 id 中的 groupId。
     *
     * <p>只接受 {@code g:{groupId}}；其它前缀返回 null（调用方按未识别处理，返回空成员列表）。
     */
    private static String stripGroupPrefix(String conversationId) {
        if (conversationId.startsWith("g:")) {
            return conversationId.substring("g:".length());
        }
        return null;
    }
}
