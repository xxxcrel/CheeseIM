package com.cheeseocean.im.common.api.group;

import com.cheeseocean.im.common.api.business.domain.Group;
import com.cheeseocean.im.common.api.business.domain.GroupMember;
import com.cheeseocean.im.common.api.enums.GroupMemberRoleEnum;

import java.util.List;

/**
 * 群与群成员关系写契约。
 *
 * <p>所有建群、解散、入群、退群、踢人、权限变更与禁言最终都必须收口到此契约，禁止业务层直接组合多个仓储写操作。</p>
 *
 * @author xxxcrel
 */
public interface GroupMembershipCommandService {

    /**
     * 创建群组并原子写入初始成员。
     */
    default Group createGroup(Group group, List<GroupMember> initialMembers) {
        throw new UnsupportedOperationException("createGroup not implemented");
    }

    /**
     * 解散群组（管理端 / S2S 入口）。
     */
    default void dismissGroup(String groupId) {
        throw new UnsupportedOperationException("dismissGroup not implemented");
    }

    /**
     * 由群主发起解散群组，非群主调用将被拒绝。
     */
    default void dismissGroup(String groupId, String operatorUserId) {
        throw new UnsupportedOperationException("dismissGroup with operator not implemented");
    }

    /**
     * 更新群名称、公告、简介或头像（仅群主与管理员可操作）。
     */
    default Group updateGroupInfo(String groupId, String operatorUserId, GroupInfoUpdate update) {
        throw new UnsupportedOperationException("updateGroupInfo not implemented");
    }

    /**
     * 群成员邀请新成员入群（校验群状态与操作者成员身份，强制新成员为普通成员角色）。
     */
    default GroupMembershipChangeResult inviteMembers(String groupId, String operatorUserId, List<GroupMember> members) {
        throw new UnsupportedOperationException("inviteMembers not implemented");
    }

    /**
     * 按角色权限层级移除群成员（群主可移除管理员/普通成员，管理员仅可移除普通成员）。
     */
    default GroupMembershipChangeResult kickMembers(String groupId, String operatorUserId, List<String> targetUserIds) {
        throw new UnsupportedOperationException("kickMembers not implemented");
    }

    /**
     * 成员主动退出群聊（群主需先转让群主或解散群聊）。
     */
    default GroupMembershipChangeResult leaveGroup(String groupId, String userId) {
        throw new UnsupportedOperationException("leaveGroup not implemented");
    }

    /**
     * 群主设置或取消管理员角色（仅允许在 ADMIN 与 MEMBER 之间切换）。
     */
    default void updateMemberRole(
            String groupId,
            String operatorUserId,
            String targetUserId,
            GroupMemberRoleEnum targetRole) {
        throw new UnsupportedOperationException("updateMemberRole not implemented");
    }

    /**
     * 群主转让群所有权给群内另一名成员。
     */
    default void transferOwnership(String groupId, String operatorUserId, String newOwnerUserId) {
        throw new UnsupportedOperationException("transferOwnership not implemented");
    }

    /**
     * 禁言或解除禁言群成员（muteEndTime <= 0 表示解除禁言），并立即失效发送权限缓存。
     */
    default void muteMember(String groupId, String operatorUserId, String targetUserId, long muteEndTime) {
        throw new UnsupportedOperationException("muteMember not implemented");
    }

    /**
     * 成员修改自己在群内的群昵称。
     */
    default void updateMyGroupNickname(String groupId, String userId, String nickname) {
        throw new UnsupportedOperationException("updateMyGroupNickname not implemented");
    }

    /**
     * 修改指定群成员（含群 Bot/Agent）在群内的显示昵称（仅本人或具备管理权限的群主/管理员可操作）。
     */
    default void updateGroupMemberNickname(
            String groupId,
            String operatorUserId,
            String targetUserId,
            String nickname) {
        throw new UnsupportedOperationException("updateGroupMemberNickname not implemented");
    }

    /**
     * 批量添加尚未在群内的成员；同一批共享一个成员版本。
     */
    GroupMembershipChangeResult addMembers(String groupId, List<GroupMember> members);

    /**
     * 批量移除当前群成员；同一批共享一个成员版本。
     */
    GroupMembershipChangeResult removeMembers(String groupId, List<String> userIds);
}
