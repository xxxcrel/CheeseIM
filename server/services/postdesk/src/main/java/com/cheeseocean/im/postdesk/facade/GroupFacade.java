package com.cheeseocean.im.postdesk.facade;

import com.cheeseocean.im.common.api.business.domain.Group;
import com.cheeseocean.im.common.api.business.domain.GroupMember;
import com.cheeseocean.im.common.api.business.domain.User;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.enums.GroupMemberRoleEnum;
import com.cheeseocean.im.common.api.enums.GroupTypeEnum;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.api.group.GroupInfoUpdate;
import com.cheeseocean.im.common.api.group.GroupMembershipChangeResult;
import com.cheeseocean.im.common.api.group.GroupMembershipCommandService;
import com.cheeseocean.im.common.api.group.GroupMembershipQueryService;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import com.cheeseocean.im.common.api.user.UserInfoService;
import com.cheeseocean.im.common.core.util.ConversationIdUtil;
import com.cheeseocean.im.postdesk.model.request.CreateGroupRequest;
import com.cheeseocean.im.postdesk.model.request.MuteGroupMemberRequest;
import com.cheeseocean.im.postdesk.model.request.UpdateGroupRequest;
import com.cheeseocean.im.postdesk.model.response.GroupDetailResponse;
import com.cheeseocean.im.postdesk.model.response.GroupMemberResponse;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 群组管理与成员权限 HTTP Facade，统一收口客户端自助建群、资料维护、成员角色与禁言等能力。
 *
 * @author xxxcrel
 */
@Service
public class GroupFacade {

    private static final int MAX_CREATE_MEMBERS = 500;
    private static final int MAX_BATCH_MEMBERS = 200;

    private final GroupMembershipQueryService groupMembershipQueryService;
    private final GroupMembershipCommandService groupMembershipCommandService;
    private final ConversationService conversationService;
    private final UserInfoService userInfoService;

    public GroupFacade(
            GroupMembershipQueryService groupMembershipQueryService,
            GroupMembershipCommandService groupMembershipCommandService,
            ConversationService conversationService,
            UserInfoService userInfoService) {
        this.groupMembershipQueryService = groupMembershipQueryService;
        this.groupMembershipCommandService = groupMembershipCommandService;
        this.conversationService = conversationService;
        this.userInfoService = userInfoService;
    }

    /** 创建群聊，当前登录用户自动成为群主并同步初始化所有成员群会话。 */
    public GroupDetailResponse createGroup(SessionPrincipal session, CreateGroupRequest request) {
        String creatorUserId = requireUserId(session);
        if (request == null || request.getGroupName() == null || request.getGroupName().isBlank()) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "群名称不能为空");
        }
        Set<String> uniqueMemberIds = new LinkedHashSet<>();
        uniqueMemberIds.add(creatorUserId);
        if (request.getMemberUserIds() != null) {
            for (String raw : request.getMemberUserIds()) {
                if (raw != null && !raw.isBlank()) {
                    uniqueMemberIds.add(raw.trim());
                }
            }
        }
        if (uniqueMemberIds.size() > MAX_CREATE_MEMBERS) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "单次建群初始成员数超过上限");
        }

        Group group = new Group();
        group.setGroupName(request.getGroupName().trim());
        group.setIntroduction(trimToNull(request.getIntroduction()));
        group.setAvatarUrl(trimToNull(request.getAvatarUrl()));
        group.setCreatorUserId(creatorUserId);
        group.setGroupType(GroupTypeEnum.NORMAL_GROUP);

        long now = System.currentTimeMillis();
        List<GroupMember> initialMembers = new ArrayList<>(uniqueMemberIds.size());
        for (String memberId : uniqueMemberIds) {
            GroupMember member = new GroupMember();
            member.setUserId(memberId);
            member.setJoinTime(now);
            member.setInviterUserId(creatorUserId);
            member.setOperatorUserId(creatorUserId);
            member.setRoleLevel(memberId.equals(creatorUserId)
                    ? GroupMemberRoleEnum.OWNER
                    : GroupMemberRoleEnum.MEMBER);
            initialMembers.add(member);
        }

        Group created = groupMembershipCommandService.createGroup(group, initialMembers);
        List<String> memberIdList = new ArrayList<>(uniqueMemberIds);
        conversationService.createGroupChatConversations(
                created.getGroupId(),
                ConversationIdUtil.group(created.getGroupId()),
                memberIdList);

        GroupMember ownerRecord = initialMembers.get(0);
        return toDetailResponse(created, ownerRecord, creatorUserId, memberIdList.size());
    }

    /** 查询群详细资料与当前登录用户的群内角色（仅群成员可查看）。 */
    public GroupDetailResponse getGroupDetail(SessionPrincipal session, String groupId) {
        String userId = requireUserId(session);
        Group group = groupMembershipQueryService.queryGroup(groupId);
        if (group == null) {
            throw new BusinessException(ErrorCode.GROUP_NOT_FOUND);
        }
        GroupMember self = groupMembershipQueryService.queryGroupMember(groupId, userId);
        if (self == null) {
            throw new BusinessException(ErrorCode.GROUP_NOT_MEMBER, "当前用户不是该群成员");
        }
        List<GroupMember> members = groupMembershipQueryService.queryGroupMemberDetails(groupId);
        String ownerUserId = resolveOwnerUserId(group, members);
        long memberCount = members.isEmpty() ? groupMembershipQueryService.countGroupMembers(groupId) : members.size();
        return toDetailResponse(group, self, ownerUserId, memberCount);
    }

    /** 更新群基础资料（仅群主或管理员可操作）。 */
    public GroupDetailResponse updateGroup(SessionPrincipal session, String groupId, UpdateGroupRequest request) {
        String userId = requireUserId(session);
        GroupInfoUpdate update = new GroupInfoUpdate();
        if (request != null) {
            update.setGroupName(request.getGroupName());
            update.setNotification(request.getNotification());
            update.setIntroduction(request.getIntroduction());
            update.setAvatarUrl(request.getAvatarUrl());
        }
        Group updated = groupMembershipCommandService.updateGroupInfo(groupId, userId, update);
        GroupMember self = groupMembershipQueryService.queryGroupMember(groupId, userId);
        List<GroupMember> members = groupMembershipQueryService.queryGroupMemberDetails(groupId);
        String ownerUserId = resolveOwnerUserId(updated, members);
        long memberCount = members.isEmpty() ? groupMembershipQueryService.countGroupMembers(groupId) : members.size();
        return toDetailResponse(updated, self, ownerUserId, memberCount);
    }

    /** 查询群成员列表并补齐用户公开昵称与头像（仅群成员可查看）。 */
    public List<GroupMemberResponse> listMembers(SessionPrincipal session, String groupId) {
        String userId = requireUserId(session);
        if (!groupMembershipQueryService.isGroupMember(groupId, userId)) {
            throw new BusinessException(ErrorCode.GROUP_NOT_MEMBER, "当前用户不是该群成员");
        }
        List<GroupMember> members = groupMembershipQueryService.queryGroupMemberDetails(groupId);
        if (members.isEmpty()) {
            return List.of();
        }
        List<String> userIds = members.stream()
                .map(GroupMember::getUserId)
                .filter(id -> id != null && !id.isBlank())
                .distinct()
                .toList();
        Map<String, User> userById = loadUsersInBatches(userIds);
        List<GroupMemberResponse> responses = new ArrayList<>(members.size());
        for (GroupMember member : members) {
            User user = userById.get(member.getUserId());
            GroupMemberResponse item = new GroupMemberResponse();
            item.setGroupId(member.getGroupId());
            item.setUserId(member.getUserId());
            String groupNickname = member.getNickname() == null ? "" : member.getNickname().trim();
            String userNickname = (user != null && user.getNickname() != null) ? user.getNickname().trim() : "";
            String displayName = !groupNickname.isEmpty()
                    ? groupNickname
                    : (!userNickname.isEmpty() ? userNickname : member.getUserId());
            item.setDisplayName(displayName);
            item.setGroupNickname(groupNickname);
            item.setUserNickname(userNickname);
            String avatarUrl = (user != null && user.getAvatarUrl() != null && !user.getAvatarUrl().isBlank())
                    ? user.getAvatarUrl()
                    : (member.getAvatarUrl() == null ? "" : member.getAvatarUrl());
            item.setAvatarUrl(avatarUrl);
            item.setRoleLevel(member.getRoleLevel() == null
                    ? GroupMemberRoleEnum.MEMBER.getCode()
                    : member.getRoleLevel().getCode());
            item.setMuteEndTime(member.getMuteEndTime());
            item.setJoinTime(member.getJoinTime());
            responses.add(item);
        }
        return responses;
    }

    /** 邀请成员入群并为其建立群会话。 */
    public GroupMembershipChangeResult inviteMembers(SessionPrincipal session, String groupId, List<String> userIds) {
        String operatorUserId = requireUserId(session);
        List<String> cleaned = sanitizeUserIds(userIds);
        if (cleaned.isEmpty() || cleaned.size() > MAX_BATCH_MEMBERS) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "邀请成员列表为空或超出上限");
        }
        long now = System.currentTimeMillis();
        List<GroupMember> members = new ArrayList<>(cleaned.size());
        for (String targetId : cleaned) {
            GroupMember member = new GroupMember();
            member.setGroupId(groupId);
            member.setUserId(targetId);
            member.setJoinTime(now);
            member.setRoleLevel(GroupMemberRoleEnum.MEMBER);
            members.add(member);
        }
        GroupMembershipChangeResult result = groupMembershipCommandService.inviteMembers(groupId, operatorUserId, members);
        if (result != null && result.getChangedUserIds() != null && !result.getChangedUserIds().isEmpty()) {
            conversationService.createGroupChatConversations(
                    groupId,
                    ConversationIdUtil.group(groupId),
                    result.getChangedUserIds());
        }
        return result;
    }

    /** 按权限层级批量或单个移除群成员。 */
    public GroupMembershipChangeResult kickMembers(SessionPrincipal session, String groupId, List<String> userIds) {
        String operatorUserId = requireUserId(session);
        List<String> cleaned = sanitizeUserIds(userIds);
        if (cleaned.isEmpty() || cleaned.size() > MAX_BATCH_MEMBERS) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "移除成员列表为空或超出上限");
        }
        return groupMembershipCommandService.kickMembers(groupId, operatorUserId, cleaned);
    }

    /** 成员主动退群（群主不可直接退群）。 */
    public GroupMembershipChangeResult leaveGroup(SessionPrincipal session, String groupId) {
        String userId = requireUserId(session);
        return groupMembershipCommandService.leaveGroup(groupId, userId);
    }

    /** 群主解散群聊（非群主被拒绝）。 */
    public void dismissGroup(SessionPrincipal session, String groupId) {
        String operatorUserId = requireUserId(session);
        groupMembershipCommandService.dismissGroup(groupId, operatorUserId);
    }

    /** 群主设置或取消管理员。 */
    public void updateMemberRole(SessionPrincipal session, String groupId, String targetUserId, int roleLevel) {
        String operatorUserId = requireUserId(session);
        GroupMemberRoleEnum role;
        try {
            role = GroupMemberRoleEnum.fromCode(roleLevel);
        } catch (IllegalArgumentException ex) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "非法群成员角色");
        }
        groupMembershipCommandService.updateMemberRole(groupId, operatorUserId, targetUserId, role);
    }

    /** 群主转让群所有权。 */
    public void transferOwnership(SessionPrincipal session, String groupId, String newOwnerUserId) {
        String operatorUserId = requireUserId(session);
        groupMembershipCommandService.transferOwnership(groupId, operatorUserId, newOwnerUserId);
    }

    /** 禁言或解除禁言群成员。 */
    public long muteMember(
            SessionPrincipal session,
            String groupId,
            String targetUserId,
            MuteGroupMemberRequest request) {
        String operatorUserId = requireUserId(session);
        long muteEndTime = 0L;
        if (request != null) {
            if (request.getMuteEndTime() != null) {
                muteEndTime = Math.max(0L, request.getMuteEndTime());
            } else if (request.getMuteSeconds() != null && request.getMuteSeconds() > 0L) {
                muteEndTime = System.currentTimeMillis() + request.getMuteSeconds() * 1000L;
            }
        }
        groupMembershipCommandService.muteMember(groupId, operatorUserId, targetUserId, muteEndTime);
        return muteEndTime;
    }

    /** 修改本人在群内的群昵称。 */
    public void updateMyGroupNickname(SessionPrincipal session, String groupId, String nickname) {
        String userId = requireUserId(session);
        groupMembershipCommandService.updateMyGroupNickname(groupId, userId, nickname);
    }

    private Map<String, User> loadUsersInBatches(List<String> userIds) {
        Map<String, User> byId = new HashMap<>(userIds.size());
        for (int offset = 0; offset < userIds.size(); offset += 100) {
            List<String> chunk = userIds.subList(offset, Math.min(offset + 100, userIds.size()));
            List<User> users = userInfoService.getUsersInfo(new ArrayList<>(chunk));
            if (users == null) {
                continue;
            }
            for (User user : users) {
                if (user != null && user.getUserId() != null) {
                    byId.put(user.getUserId(), user);
                }
            }
        }
        return byId;
    }

    private static GroupDetailResponse toDetailResponse(
            Group group,
            GroupMember self,
            String ownerUserId,
            long memberCount) {
        GroupDetailResponse resp = new GroupDetailResponse();
        resp.setGroupId(group.getGroupId());
        resp.setGroupName(group.getGroupName());
        resp.setAvatarUrl(group.getAvatarUrl() == null ? "" : group.getAvatarUrl());
        resp.setNotification(group.getNotification() == null ? "" : group.getNotification());
        resp.setIntroduction(group.getIntroduction() == null ? "" : group.getIntroduction());
        resp.setCreatorUserId(group.getCreatorUserId() == null ? "" : group.getCreatorUserId());
        resp.setOwnerUserId(ownerUserId == null ? "" : ownerUserId);
        resp.setStatus(group.getStatus() == null ? 0 : group.getStatus().getCode());
        resp.setGroupType(group.getGroupType() == null ? 0 : group.getGroupType().getCode());
        resp.setMemberCount(memberCount);
        resp.setMyRoleLevel(self != null && self.getRoleLevel() != null
                ? self.getRoleLevel().getCode()
                : GroupMemberRoleEnum.MEMBER.getCode());
        resp.setMyMuteEndTime(self == null ? 0L : self.getMuteEndTime());
        resp.setNotificationUpdateTime(group.getNotificationUpdateTime());
        resp.setNotificationUserId(group.getNotificationUserId() == null ? "" : group.getNotificationUserId());
        resp.setCreateTime(group.getCreateTime());
        return resp;
    }

    private static String resolveOwnerUserId(Group group, List<GroupMember> members) {
        if (members != null) {
            for (GroupMember member : members) {
                if (member != null && member.getRoleLevel() != null && member.getRoleLevel().isOwner()) {
                    return member.getUserId();
                }
            }
        }
        return group.getCreatorUserId() == null ? "" : group.getCreatorUserId();
    }

    private static List<String> sanitizeUserIds(List<String> rawIds) {
        if (rawIds == null || rawIds.isEmpty()) {
            return List.of();
        }
        Set<String> unique = new LinkedHashSet<>();
        for (String id : rawIds) {
            if (id != null && !id.isBlank()) {
                unique.add(id.trim());
            }
        }
        return new ArrayList<>(unique);
    }

    private static String requireUserId(SessionPrincipal session) {
        if (session == null || session.getUserId() == null || session.getUserId().isBlank()) {
            throw new BusinessException(ErrorCode.AUTHENTICATION_FAILED, "未登录");
        }
        return session.getUserId().trim();
    }

    private static String trimToNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }
}
