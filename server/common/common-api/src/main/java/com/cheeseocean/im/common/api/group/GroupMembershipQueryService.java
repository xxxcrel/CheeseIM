package com.cheeseocean.im.common.api.group;

import com.cheeseocean.im.common.api.business.domain.Group;
import com.cheeseocean.im.common.api.business.domain.GroupMember;
import com.cheeseocean.im.common.api.enums.GroupTypeEnum;

import java.util.List;

/**
 * 群成员/群资料查询 Dubbo 契约。
 *
 * <p>所有方法面向读路径；写路径见 {@code business} 群业务服务。
 *
 * @author xxxcrel
 */
public interface GroupMembershipQueryService {

    /**
     * 按会话 id 查询群成员列表。
     *
     * <p>会话 id 形如 {@code g:{groupId}}（见 {@code ConversationIdUtil.group}）。
     */
    List<String> queryConversationMembers(String conversationId);

    /**
     * 按群 id 查询群成员列表。
     */
    List<String> queryGroupMembers(String groupId);

    /**
     * 按成员关系版本和稳定 keyset 游标分页读取历史成员快照。
     *
     * <p>只读取满足 {@code joinedVersion <= snapshotVersion < leftVersionExclusive} 的 epoch。
     * {@code snapshotVersion <= 0} 属于未迁移数据，必须失败，禁止静默回退到当前成员集合。</p>
     */
    GroupMemberPage queryGroupMembersPage(String groupId,
            long snapshotVersion,
            long afterJoinedVersion,
            String afterUserId,
            String afterEpochId,
            int limit);

    /**
     * 按当前群状态与成员关系校验写扩散接收者，仅从指定版本的成员页选择目标。
     */
    GroupFanoutReceivePermissionResult checkFanoutReceivePermissions(
            String groupId, long pageMembershipVersion, List<String> pageMemberIds);

    /**
     * 判断指定用户是否为群成员。
     */
    boolean isGroupMember(String groupId, String userId);

    /**
     * 按群 id 查询群资料；不存在时返回 {@code null}。
     *
     * <p>HTTP 层只能经此契约读取群资料，禁止直接依赖存储 Repository；
     * 返回值不使用 {@code Optional} 以满足 Dubbo 严格序列化检查。</p>
     */
    Group queryGroup(String groupId);

    /**
     * 批量校验成员资格并返回用户仍在群内的群资料列表，结果保持入参顺序。
     */
    List<Group> queryMemberGroups(String userId, List<String> groupIds);

    /**
     * 查询群类型（{@link GroupTypeEnum#NORMAL_GROUP} 写扩散 / {@link GroupTypeEnum#SUPER_GROUP} 读扩散）。
     *
     * <p>用于 postmaster 决定群消息扩散模式：
     * <ul>
     *   <li>NORMAL_GROUP：发布 {@code GROUP_FANOUT} 任务，由独立扩散 worker 按成员切片写入 {@code DELIVERY}</li>
     *   <li>SUPER_GROUP：仅持久化历史，不投递；客户端按 seq 同步拉取</li>
     *   <li>null：群不存在或查询失败，发送链路按 fail-closed 拒绝</li>
     * </ul>
     * 由 {@code business} 通过 {@code CacheStore} 缓存群类型，避免高频回源持久化存储。
     */
    GroupTypeEnum queryGroupType(String groupId);

    /**
     * 查询群内所有成员详情（按群主 > 管理员 > 普通成员与入群时间排序）。
     */
    default List<GroupMember> queryGroupMemberDetails(String groupId) {
        return List.of();
    }

    /**
     * 查询群内单个成员记录（含角色与禁言信息）；非群成员时返回 {@code null}。
     */
    default GroupMember queryGroupMember(String groupId, String userId) {
        return null;
    }

    /**
     * 统计群内成员总数。
     */
    default long countGroupMembers(String groupId) {
        return 0L;
    }
}
