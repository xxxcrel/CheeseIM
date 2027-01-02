package com.cheeseocean.im.postbook.service.group;

import com.cheeseocean.im.common.api.business.domain.Group;
import com.cheeseocean.im.common.api.business.domain.GroupMember;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.enums.GroupMemberRoleEnum;
import com.cheeseocean.im.common.api.enums.GroupStatusEnum;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.api.group.GroupInfoUpdate;
import com.cheeseocean.im.common.core.business.repository.GroupMemberEpochRepository;
import com.cheeseocean.im.common.core.business.repository.GroupMemberRepository;
import com.cheeseocean.im.common.core.business.repository.GroupRepository;
import com.cheeseocean.im.common.core.notification.NotificationSender;
import com.cheeseocean.im.postbook.postbox.ConversationSettingsMutationService;
import com.cheeseocean.im.postbook.postbox.ConversationViewCache;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 群解散命令与群成员实时通知单元测试。
 *
 * @author xxxcrel
 */
class GroupMembershipCommandServiceImplTest {

    @Test
    @SuppressWarnings("unchecked")
    void dismissGroupShouldUpdateStatusEvictCacheAndNotifyAllMembers() {
        GroupRepository groupRepo = mock(GroupRepository.class);
        GroupMemberRepository memberRepo = mock(GroupMemberRepository.class);
        GroupMemberEpochRepository epochRepo = mock(GroupMemberEpochRepository.class);
        GroupMembershipSnapshotInitializer initializer = mock(GroupMembershipSnapshotInitializer.class);
        GroupPermissionMetadataCache cache = mock(GroupPermissionMetadataCache.class);
        NotificationSender notificationSender = mock(NotificationSender.class);
        GroupRealtimeNotifier notifier = new GroupRealtimeNotifier(notificationSender);

        Group group = new Group();
        group.setGroupId("g_alpha");
        group.setGroupName("核心研发群");
        group.setStatus(GroupStatusEnum.NORMAL);
        when(groupRepo.findById("g_alpha")).thenReturn(Optional.of(group));
        when(memberRepo.findMemberUserIds("g_alpha")).thenReturn(List.of("u1", "u2", "u2", "u3"));

        GroupMembershipCommandServiceImpl service = new GroupMembershipCommandServiceImpl(
                groupRepo, memberRepo, epochRepo, initializer, Runnable::run, cache,
                mock(ConversationSettingsMutationService.class), mock(ConversationViewCache.class), notifier, 500);

        service.dismissGroup("g_alpha");

        verify(groupRepo).updateStatus("g_alpha", GroupStatusEnum.DISBANDED.getCode());
        verify(groupRepo).incrementMembershipVersion("g_alpha");
        verify(cache).evict("g_alpha");

        ArgumentCaptor<String> receiverCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Map<String, String>> attrCaptor = ArgumentCaptor.forClass(Map.class);
        verify(notificationSender, times(3)).sendToUser(
                eq("system"),
                receiverCaptor.capture(),
                eq(ContentType.GROUP_DISMISSED),
                any(),
                attrCaptor.capture());

        assertEquals(List.of("u1", "u2", "u3"), receiverCaptor.getAllValues());
        Map<String, String> attrs = attrCaptor.getValue();
        assertEquals("group_dismissed", attrs.get("notificationType"));
        assertEquals("g_alpha", attrs.get("groupId"));
        assertEquals("核心研发群", attrs.get("groupName"));
    }

    @Test
    void dismissGroupShouldNoOpWhenAlreadyDisbanded() {
        GroupRepository groupRepo = mock(GroupRepository.class);
        GroupMemberRepository memberRepo = mock(GroupMemberRepository.class);
        GroupMemberEpochRepository epochRepo = mock(GroupMemberEpochRepository.class);
        GroupMembershipSnapshotInitializer initializer = mock(GroupMembershipSnapshotInitializer.class);
        GroupPermissionMetadataCache cache = mock(GroupPermissionMetadataCache.class);
        NotificationSender notificationSender = mock(NotificationSender.class);
        GroupRealtimeNotifier notifier = new GroupRealtimeNotifier(notificationSender);

        Group group = new Group();
        group.setGroupId("g_done");
        group.setGroupName("旧群");
        group.setStatus(GroupStatusEnum.DISBANDED);
        when(groupRepo.findById("g_done")).thenReturn(Optional.of(group));

        GroupMembershipCommandServiceImpl service = new GroupMembershipCommandServiceImpl(
                groupRepo, memberRepo, epochRepo, initializer, Runnable::run, cache,
                mock(ConversationSettingsMutationService.class), mock(ConversationViewCache.class), notifier, 500);

        service.dismissGroup("g_done");

        verify(groupRepo, never()).updateStatus(any(), eq(GroupStatusEnum.DISBANDED.getCode()));
        verify(cache, never()).evict(any());
        verify(notificationSender, never()).sendToUser(any(), any(), any(), any(), anyMap());
    }

    @Test
    void groupRealtimeNotifierShouldIsolateSingleMemberDeliveryFailure() {
        NotificationSender notificationSender = mock(NotificationSender.class);
        doThrow(new RuntimeException("rpc timeout"))
                .when(notificationSender)
                .sendToUser(eq("system"), eq("u1"), eq(ContentType.GROUP_DISMISSED), any(), anyMap());

        GroupRealtimeNotifier notifier = new GroupRealtimeNotifier(notificationSender);
        notifier.groupDismissed("g_alpha", "测试群", List.of("u1", "u2"));

        verify(notificationSender).sendToUser(eq("system"), eq("u1"), eq(ContentType.GROUP_DISMISSED), any(), anyMap());
        verify(notificationSender).sendToUser(eq("system"), eq("u2"), eq(ContentType.GROUP_DISMISSED), any(), anyMap());
    }

    @Test
    void dismissGroupWithOperatorShouldRejectNonOwner() {
        GroupRepository groupRepo = mock(GroupRepository.class);
        GroupMemberRepository memberRepo = mock(GroupMemberRepository.class);
        GroupMemberEpochRepository epochRepo = mock(GroupMemberEpochRepository.class);
        GroupMembershipSnapshotInitializer initializer = mock(GroupMembershipSnapshotInitializer.class);
        GroupPermissionMetadataCache cache = mock(GroupPermissionMetadataCache.class);

        Group group = activeGroup("g_perm");
        when(groupRepo.findById("g_perm")).thenReturn(Optional.of(group));
        when(memberRepo.findByGroupAndUser("g_perm", "admin1"))
                .thenReturn(Optional.of(member("g_perm", "admin1", GroupMemberRoleEnum.ADMIN)));

        GroupMembershipCommandServiceImpl service = new GroupMembershipCommandServiceImpl(
                groupRepo, memberRepo, epochRepo, initializer, Runnable::run, cache,
                mock(ConversationSettingsMutationService.class), mock(ConversationViewCache.class),
                mock(GroupRealtimeNotifier.class), 500);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.dismissGroup("g_perm", "admin1"));
        assertEquals(ErrorCode.GROUP_PERMISSION_DENIED, ex.getErrorCode());
        verify(groupRepo, never()).updateStatus(any(), eq(GroupStatusEnum.DISBANDED.getCode()));
    }

    @Test
    void kickMembersShouldEnforceRoleHierarchy() {
        GroupRepository groupRepo = mock(GroupRepository.class);
        GroupMemberRepository memberRepo = mock(GroupMemberRepository.class);
        GroupMemberEpochRepository epochRepo = mock(GroupMemberEpochRepository.class);
        GroupMembershipSnapshotInitializer initializer = mock(GroupMembershipSnapshotInitializer.class);
        GroupPermissionMetadataCache cache = mock(GroupPermissionMetadataCache.class);

        Group group = activeGroup("g_kick");
        when(groupRepo.findById("g_kick")).thenReturn(Optional.of(group));
        when(memberRepo.findByGroupAndUser("g_kick", "admin1"))
                .thenReturn(Optional.of(member("g_kick", "admin1", GroupMemberRoleEnum.ADMIN)));
        when(memberRepo.find("g_kick", List.of("owner1")))
                .thenReturn(List.of(member("g_kick", "owner1", GroupMemberRoleEnum.OWNER)));

        GroupMembershipCommandServiceImpl service = new GroupMembershipCommandServiceImpl(
                groupRepo, memberRepo, epochRepo, initializer, Runnable::run, cache,
                mock(ConversationSettingsMutationService.class), mock(ConversationViewCache.class),
                mock(GroupRealtimeNotifier.class), 500);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.kickMembers("g_kick", "admin1", List.of("owner1")));
        assertEquals(ErrorCode.GROUP_PERMISSION_DENIED, ex.getErrorCode());
        verify(memberRepo, never()).removeAll(any(), any());
    }

    @Test
    void leaveGroupShouldBlockOwnerUntilTransferredOrDismissed() {
        GroupRepository groupRepo = mock(GroupRepository.class);
        GroupMemberRepository memberRepo = mock(GroupMemberRepository.class);
        GroupMemberEpochRepository epochRepo = mock(GroupMemberEpochRepository.class);
        GroupMembershipSnapshotInitializer initializer = mock(GroupMembershipSnapshotInitializer.class);
        GroupPermissionMetadataCache cache = mock(GroupPermissionMetadataCache.class);

        Group group = activeGroup("g_leave");
        when(groupRepo.findById("g_leave")).thenReturn(Optional.of(group));
        when(memberRepo.findByGroupAndUser("g_leave", "owner1"))
                .thenReturn(Optional.of(member("g_leave", "owner1", GroupMemberRoleEnum.OWNER)));

        GroupMembershipCommandServiceImpl service = new GroupMembershipCommandServiceImpl(
                groupRepo, memberRepo, epochRepo, initializer, Runnable::run, cache,
                mock(ConversationSettingsMutationService.class), mock(ConversationViewCache.class),
                mock(GroupRealtimeNotifier.class), 500);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.leaveGroup("g_leave", "owner1"));
        assertEquals(ErrorCode.GROUP_PERMISSION_DENIED, ex.getErrorCode());
    }

    @Test
    void updateGroupInfoShouldRejectRegularMemberAndAllowAdmin() {
        GroupRepository groupRepo = mock(GroupRepository.class);
        GroupMemberRepository memberRepo = mock(GroupMemberRepository.class);
        GroupMemberEpochRepository epochRepo = mock(GroupMemberEpochRepository.class);
        GroupMembershipSnapshotInitializer initializer = mock(GroupMembershipSnapshotInitializer.class);
        GroupPermissionMetadataCache cache = mock(GroupPermissionMetadataCache.class);

        Group group = activeGroup("g_info");
        when(groupRepo.findById("g_info")).thenReturn(Optional.of(group));
        when(memberRepo.findByGroupAndUser("g_info", "mem1"))
                .thenReturn(Optional.of(member("g_info", "mem1", GroupMemberRoleEnum.MEMBER)));
        when(memberRepo.findByGroupAndUser("g_info", "admin1"))
                .thenReturn(Optional.of(member("g_info", "admin1", GroupMemberRoleEnum.ADMIN)));

        GroupMembershipCommandServiceImpl service = new GroupMembershipCommandServiceImpl(
                groupRepo, memberRepo, epochRepo, initializer, Runnable::run, cache,
                mock(ConversationSettingsMutationService.class), mock(ConversationViewCache.class),
                mock(GroupRealtimeNotifier.class), 500);

        GroupInfoUpdate update = new GroupInfoUpdate();
        update.setGroupName("新群名");
        update.setNotification("本周五发版");

        BusinessException denied = assertThrows(BusinessException.class,
                () -> service.updateGroupInfo("g_info", "mem1", update));
        assertEquals(ErrorCode.GROUP_PERMISSION_DENIED, denied.getErrorCode());

        service.updateGroupInfo("g_info", "admin1", update);
        verify(groupRepo).updateFields(eq("g_info"), anyMap());
    }

    @Test
    void muteMemberShouldUpdateMuteEndTimeAdvanceVersionAndEvictCache() {
        GroupRepository groupRepo = mock(GroupRepository.class);
        GroupMemberRepository memberRepo = mock(GroupMemberRepository.class);
        GroupMemberEpochRepository epochRepo = mock(GroupMemberEpochRepository.class);
        GroupMembershipSnapshotInitializer initializer = mock(GroupMembershipSnapshotInitializer.class);
        GroupPermissionMetadataCache cache = mock(GroupPermissionMetadataCache.class);

        Group group = activeGroup("g_mute");
        when(groupRepo.findById("g_mute")).thenReturn(Optional.of(group));
        when(memberRepo.findByGroupAndUser("g_mute", "owner1"))
                .thenReturn(Optional.of(member("g_mute", "owner1", GroupMemberRoleEnum.OWNER)));
        when(memberRepo.findByGroupAndUser("g_mute", "admin1"))
                .thenReturn(Optional.of(member("g_mute", "admin1", GroupMemberRoleEnum.ADMIN)));

        GroupMembershipCommandServiceImpl service = new GroupMembershipCommandServiceImpl(
                groupRepo, memberRepo, epochRepo, initializer, Runnable::run, cache,
                mock(ConversationSettingsMutationService.class), mock(ConversationViewCache.class),
                mock(GroupRealtimeNotifier.class), 500);

        long muteUntil = System.currentTimeMillis() + 600_000L;
        service.muteMember("g_mute", "owner1", "admin1", muteUntil);

        verify(memberRepo).updateFields(eq("g_mute"), eq("admin1"), anyMap());
        verify(groupRepo).incrementMembershipVersion("g_mute");
        verify(cache).evict("g_mute");
    }

    @Test
    void transferOwnershipShouldSwapRolesAtomically() {
        GroupRepository groupRepo = mock(GroupRepository.class);
        GroupMemberRepository memberRepo = mock(GroupMemberRepository.class);
        GroupMemberEpochRepository epochRepo = mock(GroupMemberEpochRepository.class);
        GroupMembershipSnapshotInitializer initializer = mock(GroupMembershipSnapshotInitializer.class);
        GroupPermissionMetadataCache cache = mock(GroupPermissionMetadataCache.class);

        Group group = activeGroup("g_xfer");
        when(groupRepo.findById("g_xfer")).thenReturn(Optional.of(group));
        when(memberRepo.findByGroupAndUser("g_xfer", "owner1"))
                .thenReturn(Optional.of(member("g_xfer", "owner1", GroupMemberRoleEnum.OWNER)));
        when(memberRepo.findByGroupAndUser("g_xfer", "mem1"))
                .thenReturn(Optional.of(member("g_xfer", "mem1", GroupMemberRoleEnum.MEMBER)));

        GroupMembershipCommandServiceImpl service = new GroupMembershipCommandServiceImpl(
                groupRepo, memberRepo, epochRepo, initializer, Runnable::run, cache,
                mock(ConversationSettingsMutationService.class), mock(ConversationViewCache.class),
                mock(GroupRealtimeNotifier.class), 500);

        service.transferOwnership("g_xfer", "owner1", "mem1");

        verify(memberRepo).updateFields("g_xfer", "owner1",
                Map.of("roleLevel", GroupMemberRoleEnum.MEMBER.getCode(), "operatorUserId", "owner1"));
        verify(memberRepo).updateFields("g_xfer", "mem1",
                Map.of("roleLevel", GroupMemberRoleEnum.OWNER.getCode(), "operatorUserId", "owner1"));
    }

    @Test
    void updateGroupMemberNicknameShouldAllowManagerAndDenyNormalMember() {
        GroupRepository groupRepo = mock(GroupRepository.class);
        GroupMemberRepository memberRepo = mock(GroupMemberRepository.class);
        GroupMemberEpochRepository epochRepo = mock(GroupMemberEpochRepository.class);
        GroupMembershipSnapshotInitializer initializer = mock(GroupMembershipSnapshotInitializer.class);
        GroupPermissionMetadataCache cache = mock(GroupPermissionMetadataCache.class);

        Group group = activeGroup("g_nick");
        when(groupRepo.findById("g_nick")).thenReturn(Optional.of(group));
        when(memberRepo.findByGroupAndUser("g_nick", "owner1"))
                .thenReturn(Optional.of(member("g_nick", "owner1", GroupMemberRoleEnum.OWNER)));
        when(memberRepo.findByGroupAndUser("g_nick", "mem1"))
                .thenReturn(Optional.of(member("g_nick", "mem1", GroupMemberRoleEnum.MEMBER)));
        when(memberRepo.findByGroupAndUser("g_nick", "bot_ci_1"))
                .thenReturn(Optional.of(member("g_nick", "bot_ci_1", GroupMemberRoleEnum.MEMBER)));

        GroupMembershipCommandServiceImpl service = new GroupMembershipCommandServiceImpl(
                groupRepo, memberRepo, epochRepo, initializer, Runnable::run, cache,
                mock(ConversationSettingsMutationService.class), mock(ConversationViewCache.class),
                mock(GroupRealtimeNotifier.class), 500);

        BusinessException denied = assertThrows(BusinessException.class,
                () -> service.updateGroupMemberNickname("g_nick", "mem1", "bot_ci_1", "新机器人"));
        assertEquals(ErrorCode.GROUP_PERMISSION_DENIED, denied.getErrorCode());

        service.updateGroupMemberNickname("g_nick", "owner1", "bot_ci_1", "  发布助手  ");
        verify(memberRepo).updateFields("g_nick", "bot_ci_1", Map.of("nickname", "发布助手"));
    }

    @Test
    void missingGroupAndBlankGroupIdShouldThrowTypedBusinessException() {
        GroupRepository groupRepo = mock(GroupRepository.class);
        GroupMemberRepository memberRepo = mock(GroupMemberRepository.class);
        GroupMemberEpochRepository epochRepo = mock(GroupMemberEpochRepository.class);
        GroupMembershipSnapshotInitializer initializer = mock(GroupMembershipSnapshotInitializer.class);
        GroupPermissionMetadataCache cache = mock(GroupPermissionMetadataCache.class);

        when(groupRepo.findById("g_missing")).thenReturn(Optional.empty());

        GroupMembershipCommandServiceImpl service = new GroupMembershipCommandServiceImpl(
                groupRepo, memberRepo, epochRepo, initializer, Runnable::run, cache,
                mock(ConversationSettingsMutationService.class), mock(ConversationViewCache.class),
                mock(GroupRealtimeNotifier.class), 500);

        BusinessException missing = assertThrows(BusinessException.class,
                () -> service.addMembers("g_missing", List.of(member("g_missing", "u1", GroupMemberRoleEnum.MEMBER))));
        assertEquals(ErrorCode.GROUP_NOT_FOUND, missing.getErrorCode());

        BusinessException blank = assertThrows(BusinessException.class,
                () -> service.removeMembers(" ", List.of("u1")));
        assertEquals(ErrorCode.INVALID_PARAM, blank.getErrorCode());
    }

    private static Group activeGroup(String groupId) {
        Group group = new Group();
        group.setGroupId(groupId);
        group.setGroupName("测试群");
        group.setStatus(GroupStatusEnum.NORMAL);
        return group;
    }

    private static GroupMember member(String groupId, String userId, GroupMemberRoleEnum role) {
        GroupMember member = new GroupMember();
        member.setGroupId(groupId);
        member.setUserId(userId);
        member.setRoleLevel(role);
        return member;
    }
}
