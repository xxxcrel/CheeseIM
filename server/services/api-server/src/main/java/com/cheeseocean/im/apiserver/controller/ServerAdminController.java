package com.cheeseocean.im.apiserver.controller;

import com.cheeseocean.im.common.api.business.domain.Group;
import com.cheeseocean.im.common.api.business.domain.GroupMember;
import com.cheeseocean.im.common.api.connection.KickoffCommandService;
import com.cheeseocean.im.common.api.conversation.ConversationService;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.SendMessageReq;
import com.cheeseocean.im.common.api.dto.message.SendMessageResp;
import com.cheeseocean.im.common.api.dto.user.KickoffCommand;
import com.cheeseocean.im.common.api.dto.user.RegisterUserRequest;
import com.cheeseocean.im.common.api.dto.user.UpdateUserInfoRequest;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.enums.GroupMemberRoleEnum;
import com.cheeseocean.im.common.api.enums.GroupTypeEnum;
import com.cheeseocean.im.common.api.enums.PlatformType;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.api.group.GroupMembershipChangeResult;
import com.cheeseocean.im.common.api.group.GroupMembershipCommandService;
import com.cheeseocean.im.common.api.rpc.MessageSender;
import com.cheeseocean.im.common.api.session.UserSecurityState;
import com.cheeseocean.im.common.api.user.UserInfoService;
import com.cheeseocean.im.common.api.user.UserSecurityService;
import com.cheeseocean.im.common.core.auth.ImTokenService;
import com.cheeseocean.im.common.core.store.auth.TokenRevocationStore;
import com.cheeseocean.im.common.core.util.ConversationIdUtil;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 面向外部业务后端的 Server-to-Server（S2S）管理入口。
 *
 * <p>仅受 {@link com.cheeseocean.im.apiserver.auth.ServerApiAuthInterceptor} 保护，
 * 供任意语言业务后端执行代签 IM Token、用户资料同步、封禁/踢线、建群/成员管理与系统通知代发。</p>
 *
 * @author xxxcrel
 */
@RestController
@RequestMapping("/api/server")
public class ServerAdminController {

    private final ImTokenService imTokenService;
    private final TokenRevocationStore tokenRevocationStore;
    private final UserInfoService userInfoService;
    private final UserSecurityService userSecurityService;
    private final GroupMembershipCommandService groupMembershipCommandService;
    private final ConversationService conversationService;
    private final MessageSender messageSender;
    private final KickoffCommandService kickoffCommandService;

    public ServerAdminController(
            ImTokenService imTokenService,
            ObjectProvider<TokenRevocationStore> tokenRevocationStoreProvider,
            UserInfoService userInfoService,
            UserSecurityService userSecurityService,
            GroupMembershipCommandService groupMembershipCommandService,
            ConversationService conversationService,
            MessageSender messageSender,
            KickoffCommandService kickoffCommandService) {
        this.imTokenService = imTokenService;
        this.tokenRevocationStore = tokenRevocationStoreProvider.getIfAvailable();
        this.userInfoService = userInfoService;
        this.userSecurityService = userSecurityService;
        this.groupMembershipCommandService = groupMembershipCommandService;
        this.conversationService = conversationService;
        this.messageSender = messageSender;
        this.kickoffCommandService = kickoffCommandService;
    }

    /** 代签 IM Token，可选同步更新/按需创建用户基础资料。 */
    @PostMapping("/tokens")
    public Map<String, Object> issueToken(@RequestBody Map<String, Object> body) {
        String userId = requireText(body, "userId");
        String deviceId = stringValue(body.get("deviceId"));
        if (!StringUtils.hasText(deviceId)) {
            deviceId = "default-" + userId;
        }
        int platformId = resolvePlatformId(body);
        long ttlSeconds = longValue(body.get("ttlSeconds"), 0L);

        String nickname = stringValue(body.get("nickname"));
        String faceUrl = stringValue(body.get("faceUrl"));
        if (StringUtils.hasText(nickname) || StringUtils.hasText(faceUrl)) {
            upsertSingleUser(userId, nickname, faceUrl, stringValue(body.get("ex")));
        }

        ImTokenService.IssuedToken issued = imTokenService.issue(userId, deviceId, platformId, ttlSeconds);
        String resolvedNickname = nickname;
        // 请求已携带昵称或显式跳过资料查询时保持纯无状态签发，避免登录风暴下每次签发放大为同步 Dubbo RPC。
        if (!StringUtils.hasText(resolvedNickname) && !Boolean.TRUE.equals(body.get("skipProfileLookup"))) {
            try {
                var currentUser = userInfoService.getUserInfo(userId);
                if (currentUser != null && StringUtils.hasText(currentUser.getNickname())) {
                    resolvedNickname = currentUser.getNickname();
                }
            } catch (Exception ignored) {
                // 用户资料查询失败不影响 Token 签发主链路
            }
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("token", issued.token());
        resp.put("userId", userId);
        if (StringUtils.hasText(resolvedNickname)) {
            resp.put("nickname", resolvedNickname);
        }
        resp.put("deviceId", deviceId);
        resp.put("platformId", platformId);
        resp.put("jti", issued.jti());
        resp.put("issuedAt", issued.issuedAtMs());
        resp.put("expireAt", issued.expiresAtMs());
        return resp;
    }

    /** 批量同步/按需创建用户资料。 */
    @PostMapping("/users/sync")
    public Map<String, Object> syncUsers(@RequestBody List<Map<String, Object>> users) {
        if (users == null || users.isEmpty()) {
            return Map.of("synced", 0, "created", 0, "updated", 0);
        }
        if (users.size() > 500) {
            throw new BusinessException(ErrorCode.INVALID_PARAM);
        }
        List<String> requestedIds = new ArrayList<>();
        for (Map<String, Object> item : users) {
            String uid = requireText(item, "userId");
            requestedIds.add(uid);
        }
        List<String> existing = userInfoService.filterExistingUserIds(requestedIds);
        Set<String> existingSet = existing == null ? Set.of() : new HashSet<>(existing);

        List<RegisterUserRequest> toCreate = new ArrayList<>();
        int updated = 0;
        for (Map<String, Object> item : users) {
            String uid = requireText(item, "userId");
            String nickname = stringValue(item.get("nickname"));
            String faceUrl = stringValue(item.get("faceUrl"));
            String ex = stringValue(item.get("ex"));
            boolean createOnly = Boolean.TRUE.equals(item.get("createOnly"));
            if (existingSet.contains(uid)) {
                if (createOnly) {
                    continue;
                }
                UpdateUserInfoRequest update = new UpdateUserInfoRequest();
                update.setNickname(nickname);
                update.setFaceUrl(faceUrl);
                update.setEx(ex);
                userInfoService.updateUserInfo(uid, update);
                updated++;
            } else {
                RegisterUserRequest reg = new RegisterUserRequest();
                reg.setUserId(uid);
                reg.setNickname(StringUtils.hasText(nickname) ? nickname : uid);
                reg.setFaceUrl(faceUrl);
                reg.setEx(ex);
                reg.setAppManagerLevel((int) longValue(item.get("appManagerLevel"), 0L));
                toCreate.add(reg);
            }
        }
        if (!toCreate.isEmpty()) {
            userInfoService.registerUsers(toCreate);
        }
        return Map.of("synced", users.size(), "created", toCreate.size(), "updated", updated);
    }

    /** 封禁用户并立即跨节点踢下线。 */
    @PostMapping("/users/{userId}/ban")
    public Map<String, Object> banUser(@PathVariable String userId) {
        UserSecurityState state = userSecurityService.setBanned(userId, true);
        if (tokenRevocationStore != null) {
            tokenRevocationStore.setBanned(userId, true, state.getRevokedBeforeMs());
        }
        kickoffCommandService.kickoffByUser(KickoffCommand.forUser(userId, "USER_BANNED"));
        return Map.of("userId", userId, "banned", true, "revokedBeforeMs", state.getRevokedBeforeMs());
    }

    /** 解封用户。 */
    @PostMapping("/users/{userId}/unban")
    public Map<String, Object> unbanUser(@PathVariable String userId) {
        UserSecurityState state = userSecurityService.setBanned(userId, false);
        if (tokenRevocationStore != null) {
            tokenRevocationStore.setBanned(userId, false, System.currentTimeMillis());
        }
        return Map.of("userId", userId, "banned", false, "revokedBeforeMs", state.getRevokedBeforeMs());
    }

    /** 强制踢用户全端或指定设备下线。 */
    @PostMapping("/users/{userId}/kickoff")
    public Map<String, Object> kickoffUser(
            @PathVariable String userId,
            @RequestBody(required = false) Map<String, Object> body) {
        long now = System.currentTimeMillis();
        String deviceId = body == null ? null : stringValue(body.get("deviceId"));
        String reason = body == null ? null : stringValue(body.get("reason"));
        if (!StringUtils.hasText(reason)) {
            reason = "ADMIN_KICKOFF";
        }
        if (StringUtils.hasText(deviceId)) {
            if (tokenRevocationStore != null) {
                tokenRevocationStore.revokeDeviceBefore(userId, deviceId, now);
            }
            kickoffCommandService.kickoffByDevice(KickoffCommand.forDevice(userId, deviceId, reason));
            return Map.of("userId", userId, "deviceId", deviceId, "revokedBeforeMs", now);
        }
        UserSecurityState state = userSecurityService.revokeAllBefore(userId, now);
        if (tokenRevocationStore != null) {
            tokenRevocationStore.revokeAllBefore(userId, state.getRevokedBeforeMs());
        }
        kickoffCommandService.kickoffByUser(KickoffCommand.forUser(userId, reason));
        return Map.of("userId", userId, "revokedBeforeMs", state.getRevokedBeforeMs());
    }

    /** 业务建群并写入初始成员与群会话。 */
    @PostMapping("/groups")
    public Map<String, Object> createGroup(@RequestBody Map<String, Object> body) {
        String groupName = requireText(body, "groupName");
        Group group = new Group();
        group.setGroupId(stringValue(body.get("groupId")));
        group.setGroupName(groupName);
        group.setAvatarUrl(stringValue(body.get("avatarUrl")));
        group.setIntroduction(stringValue(body.get("introduction")));
        group.setCreatorUserId(stringValue(body.get("creatorUserId")));
        group.setEx(stringValue(body.get("ex")));
        int groupTypeCode = (int) longValue(body.get("groupType"), GroupTypeEnum.NORMAL_GROUP.getCode());
        group.setGroupType(GroupTypeEnum.fromCode(groupTypeCode));

        List<String> memberUserIds = stringList(body.get("memberUserIds"));
        if (memberUserIds.size() > 2000) {
            throw new BusinessException(ErrorCode.INVALID_PARAM);
        }
        List<GroupMember> members = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (String memberId : memberUserIds) {
            GroupMember member = new GroupMember();
            member.setUserId(memberId);
            member.setJoinTime(now);
            member.setRoleLevel(memberId.equals(group.getCreatorUserId())
                    ? GroupMemberRoleEnum.OWNER
                    : GroupMemberRoleEnum.MEMBER);
            members.add(member);
        }
        Group created = groupMembershipCommandService.createGroup(group, members);
        if (!memberUserIds.isEmpty()) {
            conversationService.createGroupChatConversations(
                    created.getGroupId(),
                    ConversationIdUtil.group(created.getGroupId()),
                    memberUserIds);
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("groupId", created.getGroupId());
        resp.put("groupName", created.getGroupName());
        resp.put("membershipVersion", created.getMembershipVersion());
        resp.put("memberCount", memberUserIds.size());
        return resp;
    }

    /** 业务批量加群成员。 */
    @PostMapping("/groups/{groupId}/members")
    public GroupMembershipChangeResult addGroupMembers(
            @PathVariable String groupId,
            @RequestBody Map<String, Object> body) {
        List<String> userIds = stringList(body.get("userIds"));
        if (userIds.size() > 500) {
            throw new BusinessException(ErrorCode.INVALID_PARAM);
        }
        long now = System.currentTimeMillis();
        List<GroupMember> members = new ArrayList<>();
        for (String userId : userIds) {
            GroupMember member = new GroupMember();
            member.setGroupId(groupId);
            member.setUserId(userId);
            member.setJoinTime(now);
            member.setRoleLevel(GroupMemberRoleEnum.MEMBER);
            members.add(member);
        }
        GroupMembershipChangeResult result = groupMembershipCommandService.addMembers(groupId, members);
        if (result != null && result.getChangedUserIds() != null && !result.getChangedUserIds().isEmpty()) {
            conversationService.createGroupChatConversations(
                    groupId,
                    ConversationIdUtil.group(groupId),
                    result.getChangedUserIds());
        }
        return result;
    }

    /** 业务批量移除群成员。 */
    @PostMapping("/groups/{groupId}/members/remove")
    public GroupMembershipChangeResult removeGroupMembers(
            @PathVariable String groupId,
            @RequestBody Map<String, Object> body) {
        List<String> userIds = stringList(body.get("userIds"));
        if (userIds.size() > 500) {
            throw new BusinessException(ErrorCode.INVALID_PARAM);
        }
        return groupMembershipCommandService.removeMembers(groupId, userIds);
    }

    /** 业务解散群。 */
    @PostMapping("/groups/{groupId}/dismiss")
    public Map<String, Object> dismissGroup(@PathVariable String groupId) {
        groupMembershipCommandService.dismissGroup(groupId);
        return Map.of("groupId", groupId, "dismissed", true);
    }

    /** 业务后端代发消息 / 系统通知 / 机器人消息。 */
    @PostMapping("/messages/send")
    public SendMessageResp sendServerMessage(@RequestBody Map<String, Object> body) {
        String senderId = requireText(body, "senderId");
        String receiverId = stringValue(body.get("receiverId"));
        String groupId = stringValue(body.get("groupId"));
        String content = requireText(body, "content");

        int sessionTypeCode = (int) longValue(body.get("sessionType"),
                StringUtils.hasText(groupId) ? ChatType.GROUP.getCode() : ChatType.PRIVATE.getCode());
        int contentTypeCode = (int) longValue(body.get("contentType"), ContentType.TEXT.getCode());

        Message message = new Message();
        String clientMsgId = stringValue(body.get("clientMsgId"));
        message.setClientMsgId(StringUtils.hasText(clientMsgId) ? clientMsgId : "srv-" + UUID.randomUUID());
        message.setSenderId(senderId);
        message.setReceiverId(receiverId);
        message.setGroupId(groupId);
        message.setChatType(ChatType.fromCode(sessionTypeCode));
        message.setContentType(ContentType.fromCode(contentTypeCode));
        message.setContent(content.getBytes(StandardCharsets.UTF_8));
        message.setSendTime(System.currentTimeMillis());
        message.setPlatformType(PlatformType.UNKNOWN);

        return messageSender.sendMessage(new SendMessageReq(message));
    }

    private void upsertSingleUser(String userId, String nickname, String faceUrl, String ex) {
        List<String> existing = userInfoService.filterExistingUserIds(List.of(userId));
        if (existing != null && existing.contains(userId)) {
            UpdateUserInfoRequest update = new UpdateUserInfoRequest();
            update.setNickname(nickname);
            update.setFaceUrl(faceUrl);
            update.setEx(ex);
            userInfoService.updateUserInfo(userId, update);
        } else {
            RegisterUserRequest reg = new RegisterUserRequest();
            reg.setUserId(userId);
            reg.setNickname(StringUtils.hasText(nickname) ? nickname : userId);
            reg.setFaceUrl(faceUrl);
            reg.setEx(ex);
            userInfoService.registerUsers(List.of(reg));
        }
    }

    private static int resolvePlatformId(Map<String, Object> body) {
        long pid = longValue(body.get("platformId"), 0L);
        if (pid > 0L) {
            return (int) pid;
        }
        String platform = stringValue(body.get("platform"));
        if (StringUtils.hasText(platform)) {
            return PlatformType.fromName(platform).getCode();
        }
        return PlatformType.UNKNOWN.getCode();
    }

    private static String requireText(Map<String, Object> body, String field) {
        if (body == null) {
            throw new IllegalArgumentException(field + " required");
        }
        String val = stringValue(body.get(field));
        if (!StringUtils.hasText(val)) {
            throw new IllegalArgumentException(field + " required");
        }
        return val.trim();
    }

    private static String stringValue(Object raw) {
        return raw == null ? null : String.valueOf(raw);
    }

    private static long longValue(Object raw, long fallback) {
        if (raw instanceof Number number) {
            return number.longValue();
        }
        if (raw instanceof String text && !text.isBlank()) {
            try {
                return Long.parseLong(text.trim());
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return fallback;
    }

    private static List<String> stringList(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (Object item : list) {
            if (item != null) {
                String text = String.valueOf(item).trim();
                if (!text.isEmpty()) {
                    out.add(text);
                }
            }
        }
        return out;
    }
}
