package com.cheeseocean.im.apiserver.controller;

import com.cheeseocean.im.apiserver.model.response.GroupSummaryResponse;
import com.cheeseocean.im.common.api.business.domain.Group;
import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.GroupStatusEnum;
import com.cheeseocean.im.common.api.group.GroupMembershipQueryService;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 群组与群成员管理 HTTP 接口控制器。
 *
 * @author xxxcrel
 */
@RestController
@RequestMapping("/api/im/groups")
public class GroupController {

    private final GroupMembershipQueryService groupMembershipQueryService;
    private final ConversationService conversationService;

    /** 群查询与会话查询均由 consumer 装配，避免依赖同 JVM 的业务实现。 */
    public GroupController(
            GroupMembershipQueryService groupMembershipQueryService,
            ConversationService conversationService) {
        this.groupMembershipQueryService = groupMembershipQueryService;
        this.conversationService = conversationService;
    }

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
