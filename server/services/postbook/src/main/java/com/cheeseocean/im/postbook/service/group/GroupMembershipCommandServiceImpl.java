package com.cheeseocean.im.postbook.service.group;

import com.cheeseocean.im.common.api.business.domain.Group;
import com.cheeseocean.im.common.api.business.domain.GroupMember;
import com.cheeseocean.im.common.api.business.domain.GroupMemberEpoch;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.enums.GroupMemberRoleEnum;
import com.cheeseocean.im.common.api.enums.GroupStatusEnum;
import com.cheeseocean.im.common.api.enums.GroupTypeEnum;
import com.cheeseocean.im.common.api.enums.NeedVerificationEnum;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.api.group.GroupInfoUpdate;
import com.cheeseocean.im.common.api.group.GroupMembershipChangeResult;
import com.cheeseocean.im.common.api.group.GroupMembershipCommandService;
import com.cheeseocean.im.common.core.business.repository.GroupMemberEpochRepository;
import com.cheeseocean.im.common.core.business.repository.GroupMemberRepository;
import com.cheeseocean.im.common.core.business.repository.GroupRepository;
import com.cheeseocean.im.common.core.business.transaction.PersistenceTransactionExecutor;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 群成员关系统一写入口。
 *
 * <p>生产 cluster profile 在一个 Mongo 事务内更新当前态、历史 epoch 和群版本。
 * all-in-one 为降低本地环境门槛仍可无事务运行，但不得作为生产部署方式。</p>
 *
 * @author xxxcrel
 */
@Service
@DubboService
public class GroupMembershipCommandServiceImpl implements GroupMembershipCommandService {

    private final GroupRepository groupRepository;
    private final GroupMemberRepository groupMemberRepository;
    private final GroupMemberEpochRepository groupMemberEpochRepository;
    private final GroupMembershipSnapshotInitializer snapshotInitializer;
    private final PersistenceTransactionExecutor transactionExecutor;
    private final GroupPermissionMetadataCache permissionMetadataCache;
    private final GroupRealtimeNotifier groupRealtimeNotifier;
    private final int normalGroupMaxMembers;

    @Autowired
    public GroupMembershipCommandServiceImpl(
            GroupRepository groupRepository,
            GroupMemberRepository groupMemberRepository,
            GroupMemberEpochRepository groupMemberEpochRepository,
            GroupMembershipSnapshotInitializer snapshotInitializer,
            PersistenceTransactionExecutor transactionExecutor,
            GroupPermissionMetadataCache permissionMetadataCache,
            ObjectProvider<GroupRealtimeNotifier> groupRealtimeNotifierProvider,
            @Value("${cheeseim.business.group.normal-max-members:500}") int normalGroupMaxMembers) {
        this(
                groupRepository,
                groupMemberRepository,
                groupMemberEpochRepository,
                snapshotInitializer,
                transactionExecutor,
                permissionMetadataCache,
                groupRealtimeNotifierProvider == null ? null : groupRealtimeNotifierProvider.getIfAvailable(),
                normalGroupMaxMembers
        );
    }

    public GroupMembershipCommandServiceImpl(
            GroupRepository groupRepository,
            GroupMemberRepository groupMemberRepository,
            GroupMemberEpochRepository groupMemberEpochRepository,
            GroupMembershipSnapshotInitializer snapshotInitializer,
            PersistenceTransactionExecutor transactionExecutor,
            GroupPermissionMetadataCache permissionMetadataCache,
            GroupRealtimeNotifier groupRealtimeNotifier,
            int normalGroupMaxMembers) {
        this.groupRepository = groupRepository;
        this.groupMemberRepository = groupMemberRepository;
        this.groupMemberEpochRepository = groupMemberEpochRepository;
        this.snapshotInitializer = snapshotInitializer;
        this.transactionExecutor = transactionExecutor;
        this.permissionMetadataCache = permissionMetadataCache;
        this.groupRealtimeNotifier = groupRealtimeNotifier;
        this.normalGroupMaxMembers = Math.max(10, normalGroupMaxMembers);
    }

    public GroupMembershipCommandServiceImpl(
            GroupRepository groupRepository,
            GroupMemberRepository groupMemberRepository,
            GroupMemberEpochRepository groupMemberEpochRepository,
            GroupMembershipSnapshotInitializer snapshotInitializer,
            PersistenceTransactionExecutor transactionExecutor,
            GroupPermissionMetadataCache permissionMetadataCache,
            int normalGroupMaxMembers) {
        this(groupRepository, groupMemberRepository, groupMemberEpochRepository,
                snapshotInitializer, transactionExecutor, permissionMetadataCache,
                (GroupRealtimeNotifier) null, normalGroupMaxMembers);
    }

    public GroupMembershipCommandServiceImpl(
            GroupRepository groupRepository,
            GroupMemberRepository groupMemberRepository,
            GroupMemberEpochRepository groupMemberEpochRepository,
            GroupMembershipSnapshotInitializer snapshotInitializer,
            PersistenceTransactionExecutor transactionExecutor,
            GroupPermissionMetadataCache permissionMetadataCache) {
        this(groupRepository, groupMemberRepository, groupMemberEpochRepository,
                snapshotInitializer, transactionExecutor, permissionMetadataCache,
                (GroupRealtimeNotifier) null, 500);
    }

    @Override
    public Group createGroup(Group group, List<GroupMember> initialMembers) {
        if (group == null || group.getGroupName() == null || group.getGroupName().isBlank()) {
            throw new BusinessException(ErrorCode.INVALID_PARAM);
        }
        String groupId = (group.getGroupId() == null || group.getGroupId().isBlank())
                ? "g_" + UUID.randomUUID().toString().replace("-", "")
                : group.getGroupId().trim();
        if (groupRepository.exists(groupId)) {
            throw new BusinessException(ErrorCode.INVALID_PARAM);
        }
        long now = System.currentTimeMillis();
        group.setGroupId(groupId);
        if (group.getStatus() == null) {
            group.setStatus(GroupStatusEnum.NORMAL);
        }
        if (group.getGroupType() == null) {
            group.setGroupType(GroupTypeEnum.NORMAL_GROUP);
        }
        if (group.getNeedVerification() == null) {
            group.setNeedVerification(NeedVerificationEnum.NONE);
        }
        if (group.getCreateTime() <= 0L) {
            group.setCreateTime(now);
        }
        group.setMembershipVersion(1L);
        Map<String, GroupMember> normalizedMembers = normalizeMembers(groupId, initialMembers);
        List<GroupMember> memberList = normalizedMembers.values().stream().toList();
        // 普通群成员数超过写扩散阈值时自动升级为读扩散超级群，防止单分区 fanout 打满。
        if (group.getGroupType() == GroupTypeEnum.NORMAL_GROUP && memberList.size() > normalGroupMaxMembers) {
            group.setGroupType(GroupTypeEnum.SUPER_GROUP);
        }
        transactionExecutor.execute(() -> {
            groupRepository.saveAll(List.of(group));
            if (!memberList.isEmpty()) {
                List<GroupMemberEpoch> epochs = memberList.stream()
                        .map(member -> openEpoch(member, 1L))
                        .toList();
                groupMemberEpochRepository.openAll(epochs);
                groupMemberRepository.saveAll(memberList);
            }
        });
        permissionMetadataCache.evict(groupId);
        return group;
    }

    @Override
    public void dismissGroup(String groupId) {
        requireGroupId(groupId);
        Group group = groupRepository.findById(groupId)
                .orElseThrow(() -> new BusinessException(ErrorCode.GROUP_NOT_FOUND));
        if (group.getStatus() == GroupStatusEnum.DISBANDED) {
            return;
        }
        List<String> memberUserIds = groupMemberRepository.findMemberUserIds(groupId);
        transactionExecutor.execute(() -> {
            groupRepository.updateStatus(groupId, GroupStatusEnum.DISBANDED.getCode());
            // 同步递增成员版本，确保旧版本 sender 权限缓存键自然失效。
            groupRepository.incrementMembershipVersion(groupId);
        });
        permissionMetadataCache.evict(groupId);
        if (groupRealtimeNotifier != null) {
            groupRealtimeNotifier.groupDismissed(groupId, group.getGroupName(), memberUserIds);
        }
    }

    @Override
    public void dismissGroup(String groupId, String operatorUserId) {
        requireGroupId(groupId);
        requireOperatorId(operatorUserId);
        Group group = requireActiveGroup(groupId);
        GroupMember operator = requireGroupMember(group.getGroupId(), operatorUserId);
        if (operator.getRoleLevel() == null || !operator.getRoleLevel().isOwner()) {
            throw new BusinessException(ErrorCode.GROUP_PERMISSION_DENIED, "仅群主可解散群聊");
        }
        dismissGroup(group.getGroupId());
    }

    @Override
    public Group updateGroupInfo(String groupId, String operatorUserId, GroupInfoUpdate update) {
        requireGroupId(groupId);
        requireOperatorId(operatorUserId);
        if (update == null) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "群资料更新参数不能为空");
        }
        Group group = requireActiveGroup(groupId);
        GroupMember operator = requireGroupMember(group.getGroupId(), operatorUserId);
        if (operator.getRoleLevel() == null || !operator.getRoleLevel().isAdminOrOwner()) {
            throw new BusinessException(ErrorCode.GROUP_PERMISSION_DENIED, "仅群主或管理员可修改群资料");
        }

        Map<String, Object> fields = new LinkedHashMap<>();
        if (update.getGroupName() != null) {
            String name = update.getGroupName().trim();
            if (name.isEmpty()) {
                throw new BusinessException(ErrorCode.INVALID_PARAM, "群名称不能为空");
            }
            fields.put("groupName", name);
        }
        if (update.getNotification() != null) {
            fields.put("notification", update.getNotification().trim());
            fields.put("notificationUpdateTime", System.currentTimeMillis());
            fields.put("notificationUserId", operatorUserId.trim());
        }
        if (update.getIntroduction() != null) {
            fields.put("introduction", update.getIntroduction().trim());
        }
        if (update.getAvatarUrl() != null) {
            fields.put("avatarUrl", update.getAvatarUrl().trim());
        }
        if (!fields.isEmpty()) {
            groupRepository.updateFields(group.getGroupId(), fields);
        }
        return groupRepository.findById(group.getGroupId()).orElse(group);
    }

    @Override
    public GroupMembershipChangeResult inviteMembers(
            String groupId,
            String operatorUserId,
            List<GroupMember> members) {
        requireGroupId(groupId);
        requireOperatorId(operatorUserId);
        Group group = requireActiveGroup(groupId);
        requireGroupMember(group.getGroupId(), operatorUserId);

        long now = System.currentTimeMillis();
        String inviter = operatorUserId.trim();
        List<GroupMember> sanitized = members == null ? List.of() : members.stream()
                .filter(member -> member != null && member.getUserId() != null && !member.getUserId().isBlank())
                .map(member -> {
                    GroupMember copy = new GroupMember();
                    copy.setGroupId(group.getGroupId());
                    copy.setUserId(member.getUserId().trim());
                    copy.setNickname(member.getNickname());
                    copy.setAvatarUrl(member.getAvatarUrl());
                    copy.setRoleLevel(GroupMemberRoleEnum.MEMBER);
                    copy.setInviterUserId(inviter);
                    copy.setOperatorUserId(inviter);
                    copy.setJoinTime(member.getJoinTime() > 0L ? member.getJoinTime() : now);
                    return copy;
                })
                .toList();
        return addMembers(group.getGroupId(), sanitized);
    }

    @Override
    public GroupMembershipChangeResult kickMembers(
            String groupId,
            String operatorUserId,
            List<String> targetUserIds) {
        requireGroupId(groupId);
        requireOperatorId(operatorUserId);
        Group group = requireActiveGroup(groupId);
        GroupMember operator = requireGroupMember(group.getGroupId(), operatorUserId);
        GroupMemberRoleEnum operatorRole = operator.getRoleLevel();
        if (operatorRole == null || !operatorRole.isAdminOrOwner()) {
            throw new BusinessException(ErrorCode.GROUP_PERMISSION_DENIED, "仅群主或管理员可移除群成员");
        }
        List<String> normalized = normalizeUserIds(targetUserIds);
        if (normalized.isEmpty()) {
            return result(group.getGroupId(), group.getMembershipVersion(), List.of());
        }
        String cleanOperator = operatorUserId.trim();
        if (normalized.contains(cleanOperator)) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "不能移除自己，请使用退出群聊");
        }
        List<GroupMember> existingTargets = groupMemberRepository.find(group.getGroupId(), normalized);
        for (GroupMember target : existingTargets) {
            GroupMemberRoleEnum targetRole = target.getRoleLevel() == null
                    ? GroupMemberRoleEnum.MEMBER
                    : target.getRoleLevel();
            if (!operatorRole.canManage(targetRole)) {
                throw new BusinessException(ErrorCode.GROUP_PERMISSION_DENIED, "无权移除群主或同级及以上成员");
            }
        }
        return removeMembers(group.getGroupId(), normalized);
    }

    @Override
    public GroupMembershipChangeResult leaveGroup(String groupId, String userId) {
        requireGroupId(groupId);
        requireOperatorId(userId);
        Group group = groupRepository.findById(groupId)
                .orElseThrow(() -> new BusinessException(ErrorCode.GROUP_NOT_FOUND));
        GroupMember self = requireGroupMember(group.getGroupId(), userId);
        if (self.getRoleLevel() != null && self.getRoleLevel().isOwner()) {
            throw new BusinessException(ErrorCode.GROUP_PERMISSION_DENIED, "群主退群前请先转让群主或解散群聊");
        }
        return removeMembers(group.getGroupId(), List.of(userId.trim()));
    }

    @Override
    public void updateMemberRole(
            String groupId,
            String operatorUserId,
            String targetUserId,
            GroupMemberRoleEnum targetRole) {
        requireGroupId(groupId);
        requireOperatorId(operatorUserId);
        if (targetUserId == null || targetUserId.isBlank()
                || targetRole == null
                || targetRole == GroupMemberRoleEnum.OWNER) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "目标成员或角色非法");
        }
        String cleanOperator = operatorUserId.trim();
        String cleanTarget = targetUserId.trim();
        if (cleanOperator.equals(cleanTarget)) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "不能修改自己的群角色");
        }
        Group group = requireActiveGroup(groupId);
        GroupMember operator = requireGroupMember(group.getGroupId(), cleanOperator);
        if (operator.getRoleLevel() == null || !operator.getRoleLevel().isOwner()) {
            throw new BusinessException(ErrorCode.GROUP_PERMISSION_DENIED, "仅群主可设置或取消管理员");
        }
        GroupMember target = groupMemberRepository.findByGroupAndUser(group.getGroupId(), cleanTarget)
                .orElseThrow(() -> new BusinessException(ErrorCode.GROUP_NOT_MEMBER, "目标用户不在群聊中"));
        if (target.getRoleLevel() != null && target.getRoleLevel().isOwner()) {
            throw new BusinessException(ErrorCode.GROUP_PERMISSION_DENIED, "不能直接修改群主角色");
        }
        groupMemberRepository.updateFields(
                group.getGroupId(),
                cleanTarget,
                Map.of("roleLevel", targetRole.getCode(), "operatorUserId", cleanOperator));
    }

    @Override
    public void transferOwnership(String groupId, String operatorUserId, String newOwnerUserId) {
        requireGroupId(groupId);
        requireOperatorId(operatorUserId);
        if (newOwnerUserId == null || newOwnerUserId.isBlank()) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "新群主用户 ID 不能为空");
        }
        String cleanOperator = operatorUserId.trim();
        String cleanNewOwner = newOwnerUserId.trim();
        if (cleanOperator.equals(cleanNewOwner)) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "不能将群主转让给自己");
        }
        Group group = requireActiveGroup(groupId);
        GroupMember operator = requireGroupMember(group.getGroupId(), cleanOperator);
        if (operator.getRoleLevel() == null || !operator.getRoleLevel().isOwner()) {
            throw new BusinessException(ErrorCode.GROUP_PERMISSION_DENIED, "仅群主可转让群主");
        }
        groupMemberRepository.findByGroupAndUser(group.getGroupId(), cleanNewOwner)
                .orElseThrow(() -> new BusinessException(ErrorCode.GROUP_NOT_MEMBER, "新群主必须是群内成员"));
        transactionExecutor.execute(() -> {
            groupMemberRepository.updateFields(
                    group.getGroupId(),
                    cleanOperator,
                    Map.of("roleLevel", GroupMemberRoleEnum.MEMBER.getCode(), "operatorUserId", cleanOperator));
            groupMemberRepository.updateFields(
                    group.getGroupId(),
                    cleanNewOwner,
                    Map.of("roleLevel", GroupMemberRoleEnum.OWNER.getCode(), "operatorUserId", cleanOperator));
        });
    }

    @Override
    public void muteMember(String groupId, String operatorUserId, String targetUserId, long muteEndTime) {
        requireGroupId(groupId);
        requireOperatorId(operatorUserId);
        if (targetUserId == null || targetUserId.isBlank()) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "目标成员不能为空");
        }
        String cleanOperator = operatorUserId.trim();
        String cleanTarget = targetUserId.trim();
        if (cleanOperator.equals(cleanTarget)) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "不能禁言自己");
        }
        Group group = requireActiveGroup(groupId);
        GroupMember operator = requireGroupMember(group.getGroupId(), cleanOperator);
        GroupMemberRoleEnum operatorRole = operator.getRoleLevel();
        if (operatorRole == null || !operatorRole.isAdminOrOwner()) {
            throw new BusinessException(ErrorCode.GROUP_PERMISSION_DENIED, "仅群主或管理员可禁言成员");
        }
        GroupMember target = groupMemberRepository.findByGroupAndUser(group.getGroupId(), cleanTarget)
                .orElseThrow(() -> new BusinessException(ErrorCode.GROUP_NOT_MEMBER, "目标用户不在群聊中"));
        GroupMemberRoleEnum targetRole = target.getRoleLevel() == null
                ? GroupMemberRoleEnum.MEMBER
                : target.getRoleLevel();
        if (!operatorRole.canManage(targetRole)) {
            throw new BusinessException(ErrorCode.GROUP_PERMISSION_DENIED, "无权禁言群主或同级及以上成员");
        }
        long effectiveMuteEnd = Math.max(0L, muteEndTime);
        transactionExecutor.execute(() -> {
            groupMemberRepository.updateFields(
                    group.getGroupId(),
                    cleanTarget,
                    Map.of("muteEndTime", effectiveMuteEnd, "operatorUserId", cleanOperator));
            // 同步推进成员版本，确保发送权限缓存键中的禁言状态立即生效。
            groupRepository.incrementMembershipVersion(group.getGroupId());
        });
        permissionMetadataCache.evict(group.getGroupId());
    }

    @Override
    public void updateMyGroupNickname(String groupId, String userId, String nickname) {
        requireGroupId(groupId);
        requireOperatorId(userId);
        Group group = requireActiveGroup(groupId);
        requireGroupMember(group.getGroupId(), userId);
        String sanitized = nickname == null ? "" : nickname.trim();
        groupMemberRepository.updateFields(group.getGroupId(), userId.trim(), Map.of("nickname", sanitized));
    }

    @Override
    public GroupMembershipChangeResult addMembers(String groupId, List<GroupMember> members) {
        requireGroupId(groupId);
        Group group = requireInitializedGroup(groupId);
        Map<String, GroupMember> requested = normalizeMembers(groupId, members);
        if (requested.isEmpty()) {
            return result(groupId, group.getMembershipVersion(), List.of());
        }
        List<GroupMember> candidates = requested.values().stream().toList();
        AtomicLong version = new AtomicLong();
        AtomicReference<List<GroupMember>> changed = new AtomicReference<>(List.of());
        transactionExecutor.execute(() -> {
            Map<String, GroupMember> pending = new LinkedHashMap<>();
            candidates.forEach(member -> pending.put(member.getUserId(), member));
            groupMemberRepository.find(groupId, pending.keySet().stream().toList())
                    .forEach(member -> pending.remove(member.getUserId()));
            List<GroupMember> additions = pending.values().stream().toList();
            if (additions.isEmpty()) {
                version.set(currentVersion(groupId));
                return;
            }
            long nextVersion = requireNextVersion(groupId);
            List<GroupMemberEpoch> epochs = additions.stream()
                    .map(member -> openEpoch(member, nextVersion))
                    .toList();
            groupMemberEpochRepository.openAll(epochs);
            groupMemberRepository.saveAll(additions);
            if (group.getGroupType() == GroupTypeEnum.NORMAL_GROUP
                    && groupMemberRepository.countByGroupId(groupId) > normalGroupMaxMembers) {
                groupRepository.updateFields(groupId, Map.of("groupType", GroupTypeEnum.SUPER_GROUP.getCode()));
            }
            changed.set(additions);
            version.set(nextVersion);
        });
        GroupMembershipChangeResult result = result(
                groupId,
                version.get(),
                changed.get().stream().map(GroupMember::getUserId).toList());
        if (!result.getChangedUserIds().isEmpty()) {
            permissionMetadataCache.evict(groupId);
        }
        return result;
    }

    @Override
    public GroupMembershipChangeResult removeMembers(String groupId, List<String> userIds) {
        requireGroupId(groupId);
        Group group = requireInitializedGroup(groupId);
        List<String> normalized = normalizeUserIds(userIds);
        if (normalized.isEmpty()) {
            return result(groupId, group.getMembershipVersion(), List.of());
        }
        AtomicLong version = new AtomicLong();
        AtomicReference<List<String>> changed = new AtomicReference<>(List.of());
        transactionExecutor.execute(() -> {
            List<String> removals = groupMemberRepository.find(groupId, normalized)
                    .stream()
                    .map(GroupMember::getUserId)
                    .toList();
            if (removals.isEmpty()) {
                version.set(currentVersion(groupId));
                return;
            }
            long nextVersion = requireNextVersion(groupId);
            groupMemberEpochRepository.closeAll(groupId, removals, nextVersion);
            groupMemberRepository.removeAll(groupId, removals);
            changed.set(removals);
            version.set(nextVersion);
        });
        GroupMembershipChangeResult result = result(groupId, version.get(), changed.get());
        if (!result.getChangedUserIds().isEmpty()) {
            permissionMetadataCache.evict(groupId);
        }
        return result;
    }

    private Group requireInitializedGroup(String groupId) {
        Group group = groupRepository.findById(groupId)
                .orElseThrow(() -> new IllegalArgumentException("Group does not exist: " + groupId));
        long version = snapshotInitializer.ensureInitialized(group);
        group.setMembershipVersion(version);
        return group;
    }

    private long currentVersion(String groupId) {
        return groupRepository.findById(groupId).map(Group::getMembershipVersion).orElse(0L);
    }

    private long requireNextVersion(String groupId) {
        long version = groupRepository.incrementMembershipVersion(groupId);
        if (version <= 0L) {
            throw new IllegalStateException("Failed to allocate group membership version: " + groupId);
        }
        return version;
    }

    private Map<String, GroupMember> normalizeMembers(String groupId, List<GroupMember> members) {
        Map<String, GroupMember> normalized = new LinkedHashMap<>();
        if (members == null) {
            return normalized;
        }
        for (GroupMember member : members) {
            if (member == null || member.getUserId() == null || member.getUserId().isBlank()) {
                continue;
            }
            member.setGroupId(groupId);
            normalized.putIfAbsent(member.getUserId(), member);
        }
        return normalized;
    }

    private List<String> normalizeUserIds(List<String> userIds) {
        if (userIds == null) {
            return List.of();
        }
        return userIds.stream()
                .filter(userId -> userId != null && !userId.isBlank())
                .distinct()
                .toList();
    }

    private GroupMemberEpoch openEpoch(GroupMember member, long version) {
        GroupMemberEpoch epoch = new GroupMemberEpoch();
        epoch.setEpochId(UUID.nameUUIDFromBytes(
                ("group-member-epoch:" + member.getGroupId() + ":" + member.getUserId() + ":" + version)
                        .getBytes(StandardCharsets.UTF_8)).toString());
        epoch.setGroupId(member.getGroupId());
        epoch.setUserId(member.getUserId());
        epoch.setJoinedVersion(version);
        epoch.setLeftVersionExclusive(Long.MAX_VALUE);
        return epoch;
    }

    private GroupMembershipChangeResult result(
            String groupId,
            long membershipVersion,
            List<String> changedUserIds) {
        GroupMembershipChangeResult result = new GroupMembershipChangeResult();
        result.setGroupId(groupId);
        result.setMembershipVersion(membershipVersion);
        result.setChangedUserIds(changedUserIds);
        return result;
    }

    private Group requireActiveGroup(String groupId) {
        Group group = groupRepository.findById(groupId)
                .orElseThrow(() -> new BusinessException(ErrorCode.GROUP_NOT_FOUND));
        if (group.getStatus() != GroupStatusEnum.NORMAL) {
            throw new BusinessException(ErrorCode.GROUP_UNAVAILABLE, "群聊已解散或不可用");
        }
        return group;
    }

    private GroupMember requireGroupMember(String groupId, String userId) {
        return groupMemberRepository.findByGroupAndUser(groupId, userId.trim())
                .orElseThrow(() -> new BusinessException(ErrorCode.GROUP_NOT_MEMBER, "当前用户不是该群成员"));
    }

    private void requireOperatorId(String operatorUserId) {
        if (operatorUserId == null || operatorUserId.isBlank()) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "操作人不能为空");
        }
    }

    private void requireGroupId(String groupId) {
        if (groupId == null || groupId.isBlank()) {
            throw new IllegalArgumentException("groupId is required");
        }
    }
}
