package com.cheeseocean.im.postdesk.controller;

import com.cheeseocean.im.common.api.business.domain.Group;
import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.enums.GroupStatusEnum;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.api.group.GroupMembershipChangeResult;
import com.cheeseocean.im.common.api.group.GroupMembershipQueryService;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import com.cheeseocean.im.postdesk.facade.GroupFacade;
import com.cheeseocean.im.postdesk.model.request.CreateGroupRequest;
import com.cheeseocean.im.postdesk.model.request.GroupMembersRequest;
import com.cheeseocean.im.postdesk.model.request.MuteGroupMemberRequest;
import com.cheeseocean.im.postdesk.model.request.TransferGroupOwnerRequest;
import com.cheeseocean.im.postdesk.model.request.UpdateGroupMemberRoleRequest;
import com.cheeseocean.im.postdesk.model.request.UpdateGroupNicknameRequest;
import com.cheeseocean.im.postdesk.model.request.UpdateGroupRequest;
import com.cheeseocean.im.postdesk.model.response.GroupDetailResponse;
import com.cheeseocean.im.postdesk.model.response.GroupMemberResponse;
import com.cheeseocean.im.postdesk.model.response.GroupSummaryResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 群组与群成员管理 HTTP 接口控制器。
 *
 * @author xxxcrel
 */
@RestController
@RequestMapping("/api/im/groups")
@RequiredArgsConstructor
public class GroupController {

    private final GroupMembershipQueryService groupMembershipQueryService;
    private final ConversationService conversationService;
    private final GroupFacade groupFacade;

    @GetMapping
    public List<GroupSummaryResponse> list(SessionPrincipal session) {
        List<UserConversation> conversations = conversationService.getAllConversations(session.getUserId());
        if (conversations == null || conversations.isEmpty()) {
            return List.of();
        }
        Set<String> groupIds = new LinkedHashSet<>();
        for (UserConversation conversation : conversations) {
            String groupId = resolveGroupId(conversation);
            if (groupId != null && !groupId.isBlank()) {
                groupIds.add(groupId);
            }
        }
        if (groupIds.isEmpty()) {
            return List.of();
        }
        List<String> groupIdList = new ArrayList<>(groupIds);
        List<GroupSummaryResponse> responses = new ArrayList<>(groupIdList.size());
        for (int offset = 0; offset < groupIdList.size(); offset += 200) {
            List<String> chunk = groupIdList.subList(offset, Math.min(offset + 200, groupIdList.size()));
            List<Group> groups = groupMembershipQueryService.queryMemberGroups(
                    session.getUserId(), new ArrayList<>(chunk));
            if (groups == null || groups.isEmpty()) {
                continue;
            }
            for (Group group : groups) {
                if (group == null || group.getStatus() == GroupStatusEnum.DISBANDED) {
                    continue;
                }
                GroupSummaryResponse response = new GroupSummaryResponse();
                response.setGroupId(group.getGroupId());
                response.setGroupName(group.getGroupName());
                response.setAvatarUrl(group.getAvatarUrl());
                responses.add(response);
            }
        }
        return responses;
    }

    /** 客户端自助建群（创建者自动成为群主）。 */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public GroupDetailResponse create(
            SessionPrincipal session,
            @Valid @RequestBody CreateGroupRequest request) {
        return requireFacade().createGroup(session, request);
    }

    /** 查询群详细资料与当前用户角色。 */
    @GetMapping("/{groupId}")
    public GroupDetailResponse getDetail(
            SessionPrincipal session,
            @PathVariable String groupId) {
        return requireFacade().getGroupDetail(session, groupId);
    }

    /** 更新群名称、公告、简介或头像（仅群主/管理员可操作）。 */
    @PutMapping("/{groupId}")
    public GroupDetailResponse update(
            SessionPrincipal session,
            @PathVariable String groupId,
            @Valid @RequestBody UpdateGroupRequest request) {
        return requireFacade().updateGroup(session, groupId, request);
    }

    /** 群主解散群聊（非群主返回 403）。 */
    @PostMapping("/{groupId}/dismiss")
    public Map<String, Object> dismiss(
            SessionPrincipal session,
            @PathVariable String groupId) {
        requireFacade().dismissGroup(session, groupId);
        return Map.of("groupId", groupId, "dismissed", true);
    }

    /** 成员主动退群（群主须先转让群主或解散）。 */
    @PostMapping("/{groupId}/leave")
    public GroupMembershipChangeResult leave(
            SessionPrincipal session,
            @PathVariable String groupId) {
        return requireFacade().leaveGroup(session, groupId);
    }

    /** 群主转让群所有权。 */
    @PostMapping("/{groupId}/transfer-owner")
    public Map<String, Object> transferOwner(
            SessionPrincipal session,
            @PathVariable String groupId,
            @Valid @RequestBody TransferGroupOwnerRequest request) {
        requireFacade().transferOwnership(session, groupId, request.getNewOwnerUserId());
        return Map.of("groupId", groupId, "newOwnerUserId", request.getNewOwnerUserId().trim());
    }

    /** 查询群成员列表（含角色、头像、群昵称与禁言状态）。 */
    @GetMapping("/{groupId}/members")
    public List<GroupMemberResponse> listMembers(
            SessionPrincipal session,
            @PathVariable String groupId) {
        return requireFacade().listMembers(session, groupId);
    }

    /** 邀请成员入群。 */
    @PostMapping("/{groupId}/members")
    public GroupMembershipChangeResult inviteMembers(
            SessionPrincipal session,
            @PathVariable String groupId,
            @Valid @RequestBody GroupMembersRequest request) {
        return requireFacade().inviteMembers(session, groupId, request.getUserIds());
    }

    /** 批量按角色层级移除群成员。 */
    @PostMapping("/{groupId}/members/remove")
    public GroupMembershipChangeResult removeMembers(
            SessionPrincipal session,
            @PathVariable String groupId,
            @Valid @RequestBody GroupMembersRequest request) {
        return requireFacade().kickMembers(session, groupId, request.getUserIds());
    }

    /** 按角色层级移除单个群成员。 */
    @DeleteMapping("/{groupId}/members/{userId}")
    public GroupMembershipChangeResult removeMember(
            SessionPrincipal session,
            @PathVariable String groupId,
            @PathVariable String userId) {
        return requireFacade().kickMembers(session, groupId, List.of(userId));
    }

    /** 群主设置或取消管理员。 */
    @PutMapping("/{groupId}/members/{userId}/role")
    public Map<String, Object> updateMemberRole(
            SessionPrincipal session,
            @PathVariable String groupId,
            @PathVariable String userId,
            @Valid @RequestBody UpdateGroupMemberRoleRequest request) {
        requireFacade().updateMemberRole(session, groupId, userId, request.getRoleLevel());
        return Map.of("groupId", groupId, "userId", userId, "roleLevel", request.getRoleLevel());
    }

    /** 禁言或解除禁言群成员（群主可禁言管理员/普通成员，管理员仅可禁言普通成员）。 */
    @PutMapping("/{groupId}/members/{userId}/mute")
    public Map<String, Object> muteMember(
            SessionPrincipal session,
            @PathVariable String groupId,
            @PathVariable String userId,
            @RequestBody(required = false) MuteGroupMemberRequest request) {
        long muteEndTime = requireFacade().muteMember(session, groupId, userId, request);
        return Map.of("groupId", groupId, "userId", userId, "muteEndTime", muteEndTime);
    }

    /** 修改当前用户在群内的群昵称。 */
    @PutMapping("/{groupId}/me/nickname")
    public Map<String, Object> updateMyNickname(
            SessionPrincipal session,
            @PathVariable String groupId,
            @Valid @RequestBody UpdateGroupNicknameRequest request) {
        requireFacade().updateMyGroupNickname(session, groupId, request.getNickname());
        return Map.of("groupId", groupId, "nickname", request.getNickname() == null ? "" : request.getNickname().trim());
    }

    /** 修改群内指定成员（含 Bot/Agent）的群昵称（需群主/管理员权限或本人）。 */
    @PutMapping("/{groupId}/members/{userId}/nickname")
    public Map<String, Object> updateMemberNickname(
            SessionPrincipal session,
            @PathVariable String groupId,
            @PathVariable String userId,
            @Valid @RequestBody UpdateGroupNicknameRequest request) {
        requireFacade().updateGroupMemberNickname(session, groupId, userId, request.getNickname());
        return Map.of(
                "groupId", groupId,
                "userId", userId,
                "nickname", request.getNickname() == null ? "" : request.getNickname().trim());
    }

    private GroupFacade requireFacade() {
        if (groupFacade == null) {
            throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE);
        }
        return groupFacade;
    }

    private String resolveGroupId(UserConversation conversation) {
        if (conversation == null) {
            return null;
        }
        if (conversation.getTargetId() != null && !conversation.getTargetId().isBlank()
                && conversation.getChatType() == ChatType.GROUP.getCode()) {
            return conversation.getTargetId();
        }
        String conversationId = conversation.getConversationId();
        if (conversationId == null) {
            return null;
        }
        if (conversationId.startsWith("g:")) {
            return conversationId.substring("g:".length());
        }
        return null;
    }
}
