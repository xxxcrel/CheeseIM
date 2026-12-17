package com.cheeseocean.im.postbook.service.group;

import com.cheeseocean.im.common.api.business.domain.Group;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.GroupStatusEnum;
import com.cheeseocean.im.common.core.business.repository.GroupMemberEpochRepository;
import com.cheeseocean.im.common.core.business.repository.GroupMemberRepository;
import com.cheeseocean.im.common.core.business.repository.GroupRepository;
import com.cheeseocean.im.common.core.notification.NotificationSender;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
                groupRepo, memberRepo, epochRepo, initializer, Runnable::run, cache, notifier, 500);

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
                groupRepo, memberRepo, epochRepo, initializer, Runnable::run, cache, notifier, 500);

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
}
