package com.cheeseocean.im.postmaster.service;

import com.cheeseocean.im.common.api.business.domain.Group;
import com.cheeseocean.im.common.api.enums.GroupTypeEnum;
import com.cheeseocean.im.common.api.group.GroupFanoutReceivePermissionResult;
import com.cheeseocean.im.common.api.group.GroupMemberPage;
import com.cheeseocean.im.common.api.group.GroupMembershipQueryService;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionRequest;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionResult;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionService;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * postmaster 侧群成员与群发权限 RPC 门面。
 *
 * @author xxxcrel
 */
@Component
public class GroupMembershipFacade {

    @DubboReference(check = false, retries = 0)
    private GroupMembershipQueryService groupMembershipQueryService;

    @DubboReference(check = false, retries = 0)
    private GroupMessageSendPermissionService groupMessageSendPermissionService;

    public GroupMembershipFacade() {
    }

    /**
     * 批量校验同一群内的消息发送者，并同时返回群扩散类型。
     */
    public GroupMessageSendPermissionResult checkSendPermissions(
            String groupId,
            List<String> senderIds) {
        GroupMessageSendPermissionRequest request = new GroupMessageSendPermissionRequest();
        request.setGroupId(groupId);
        request.setSenderIds(senderIds);
        return requirePermissionService().check(request);
    }

    /**
     * 按实际读取的快照版本校验群写扩散成员页的接收授权。
     */
    public GroupFanoutReceivePermissionResult checkFanoutReceivePermissions(
            String groupId,
            long pageMembershipVersion,
            List<String> memberIds) {
        return requireQueryService().checkFanoutReceivePermissions(groupId, pageMembershipVersion, memberIds);
    }

    /** 查询群成员 userId 列表，供群扩散或成员校验按 groupId 读取。 */
    public List<String> loadGroupMembers(String groupId) {
        return requireQueryService().queryGroupMembers(groupId);
    }

    /** 查询群资料（含当前成员关系版本）。 */
    public Group loadGroup(String groupId) {
        return requireQueryService().queryGroup(groupId);
    }

    /** 供 fanout worker 使用的稳定 keyset 分页入口。 */
    public GroupMemberPage loadGroupMembersPage(
            String groupId,
            long snapshotVersion,
            long afterJoinedVersion,
            String afterUserId,
            String afterEpochId,
            int limit) {
        return requireQueryService().queryGroupMembersPage(
                groupId, snapshotVersion, afterJoinedVersion, afterUserId, afterEpochId, limit);
    }

    /** 判断用户是否仍为群成员，供历史与 mutation 读路径做权限校验。 */
    public boolean isGroupMember(String groupId, String userId) {
        return requireQueryService().isGroupMember(groupId, userId);
    }

    /**
     * 查询群类型，决定群消息扩散模式：
     * <ul>
     *   <li>{@link GroupTypeEnum#NORMAL_GROUP}：写扩散（postmaster 按成员 publish N 个 keyed DeliveryEvent）</li>
     *   <li>{@link GroupTypeEnum#SUPER_GROUP}：读扩散（postmaster 仅持久化，客户端按 seq 拉取）</li>
     *   <li>{@code null}：群不存在或查询异常，调用方按"默认写扩散"或"跳过"自降级</li>
     * </ul>
     */
    public GroupTypeEnum loadGroupType(String groupId) {
        return requireQueryService().queryGroupType(groupId);
    }

    private GroupMessageSendPermissionService requirePermissionService() {
        if (groupMessageSendPermissionService == null) {
            throw new IllegalStateException("GroupMessageSendPermissionService is not configured");
        }
        return groupMessageSendPermissionService;
    }

    private GroupMembershipQueryService requireQueryService() {
        if (groupMembershipQueryService == null) {
            throw new IllegalStateException("GroupMembershipQueryService is not configured");
        }
        return groupMembershipQueryService;
    }
}
