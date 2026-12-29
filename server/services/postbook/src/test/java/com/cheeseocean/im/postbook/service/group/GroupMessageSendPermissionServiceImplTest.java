package com.cheeseocean.im.postbook.service.group;

import com.cheeseocean.im.common.api.business.domain.GroupMember;
import com.cheeseocean.im.common.api.enums.GroupSendPermissionCode;
import com.cheeseocean.im.common.api.enums.GroupStatusEnum;
import com.cheeseocean.im.common.api.enums.GroupTypeEnum;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionRequest;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionResult;
import com.cheeseocean.im.common.core.business.repository.GroupMemberRepository;
import com.cheeseocean.im.common.core.business.repository.GroupRepository;
import com.cheeseocean.im.common.core.cache.CacheRegion;
import com.cheeseocean.im.common.core.cache.CacheStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link GroupMessageSendPermissionServiceImpl} 单元测试：验证扇出快路径与发送侧校验隔离语义。
 *
 * @author xxxcrel
 */
class GroupMessageSendPermissionServiceImplTest {

    private GroupRepository groupRepository;
    private GroupMemberRepository groupMemberRepository;
    private GroupMembershipSnapshotInitializer snapshotInitializer;
    private GroupPermissionMetadataCache metadataCache;
    private CacheRegion<GroupSenderPermissionSnapshot> permissionCache;
    private GroupMessageSendPermissionServiceImpl service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        groupRepository = mock(GroupRepository.class);
        groupMemberRepository = mock(GroupMemberRepository.class);
        snapshotInitializer = mock(GroupMembershipSnapshotInitializer.class);
        metadataCache = mock(GroupPermissionMetadataCache.class);
        permissionCache = mock(CacheRegion.class);
        CacheStore cacheStore = mock(CacheStore.class);
        when(cacheStore.region(
                eq("group:send-permission:v2:"),
                eq(GroupSenderPermissionSnapshot.class),
                eq(Duration.ofSeconds(30))))
                .thenReturn(permissionCache);
        service = new GroupMessageSendPermissionServiceImpl(
                groupRepository,
                groupMemberRepository,
                snapshotInitializer,
                metadataCache,
                cacheStore);
    }

    @Test
    void checkReturnsAllowedWithoutCacheOrRepoLookupsWhenSnapshotVersionMatchesNormalGroup() {
        GroupPermissionMetadataSnapshot metadata = metadata(
                true, GroupTypeEnum.NORMAL_GROUP, GroupStatusEnum.NORMAL, 10L);
        when(metadataCache.getOrLoad(eq("crew"), any())).thenReturn(metadata);

        GroupMessageSendPermissionRequest request = new GroupMessageSendPermissionRequest();
        request.setGroupId("crew");
        request.setSnapshotMembershipVersion(10L);
        request.setSenderIds(List.of("u1", "u2", "u3"));

        GroupMessageSendPermissionResult result = service.check(request);

        assertEquals(GroupTypeEnum.NORMAL_GROUP, result.getGroupType());
        assertEquals(10L, result.getMembershipVersion());
        assertEquals(GroupSendPermissionCode.ALLOWED, result.decisionFor("u1").permission());
        assertEquals(GroupSendPermissionCode.ALLOWED, result.decisionFor("u2").permission());
        assertEquals(GroupSendPermissionCode.ALLOWED, result.decisionFor("u3").permission());
        verify(permissionCache, never()).getAll(anyCollection());
        verify(groupMemberRepository, never()).find(any(), anyList());
    }

    @Test
    void checkFallsBackToCacheAndRepositoryWhenSnapshotVersionMismatches() {
        GroupPermissionMetadataSnapshot metadata = metadata(
                true, GroupTypeEnum.NORMAL_GROUP, GroupStatusEnum.NORMAL, 11L);
        when(metadataCache.getOrLoad(eq("crew"), any())).thenReturn(metadata);
        when(permissionCache.getAll(anyCollection())).thenReturn(Map.of());
        GroupMember remaining = member("crew", "u1", 0L);
        when(groupMemberRepository.find("crew", List.of("u1", "u2"))).thenReturn(List.of(remaining));

        GroupMessageSendPermissionRequest request = new GroupMessageSendPermissionRequest();
        request.setGroupId("crew");
        request.setSnapshotMembershipVersion(10L);
        request.setSenderIds(List.of("u1", "u2"));

        GroupMessageSendPermissionResult result = service.check(request);

        assertEquals(11L, result.getMembershipVersion());
        assertEquals(GroupSendPermissionCode.ALLOWED, result.decisionFor("u1").permission());
        assertEquals(GroupSendPermissionCode.NOT_MEMBER, result.decisionFor("u2").permission());
        verify(permissionCache).getAll(anyCollection());
        verify(groupMemberRepository).find("crew", List.of("u1", "u2"));
    }

    @Test
    void checkRejectsDisbandedBannedOrMissingGroupEvenWhenSnapshotVersionMatches() {
        GroupPermissionMetadataSnapshot disbanded = metadata(
                true, GroupTypeEnum.NORMAL_GROUP, GroupStatusEnum.DISBANDED, 10L);
        GroupPermissionMetadataSnapshot banned = metadata(
                true, GroupTypeEnum.NORMAL_GROUP, GroupStatusEnum.BANNED, 10L);
        GroupPermissionMetadataSnapshot missing = metadata(
                false, null, GroupStatusEnum.NORMAL, 0L);

        GroupMessageSendPermissionRequest request = new GroupMessageSendPermissionRequest();
        request.setGroupId("crew");
        request.setSnapshotMembershipVersion(10L);
        request.setSenderIds(List.of("u1"));

        when(metadataCache.getOrLoad(eq("crew"), any())).thenReturn(disbanded);
        assertEquals(GroupSendPermissionCode.GROUP_DISBANDED,
                service.check(request).decisionFor("u1").permission());

        when(metadataCache.getOrLoad(eq("crew"), any())).thenReturn(banned);
        assertEquals(GroupSendPermissionCode.GROUP_BANNED,
                service.check(request).decisionFor("u1").permission());

        when(metadataCache.getOrLoad(eq("crew"), any())).thenReturn(missing);
        assertEquals(GroupSendPermissionCode.GROUP_NOT_FOUND,
                service.check(request).decisionFor("u1").permission());

        verify(permissionCache, never()).getAll(anyCollection());
        verify(groupMemberRepository, never()).find(any(), anyList());
    }

    @Test
    void checkNeverShortCircuitsSenderChecksWhenSnapshotVersionIsZero() {
        GroupPermissionMetadataSnapshot metadata = metadata(
                true, GroupTypeEnum.NORMAL_GROUP, GroupStatusEnum.NORMAL, 10L);
        when(metadataCache.getOrLoad(eq("crew"), any())).thenReturn(metadata);
        when(permissionCache.getAll(anyCollection())).thenReturn(Map.of());
        long futureMuteEnd = System.currentTimeMillis() + 60_000L;
        GroupMember mutedMember = member("crew", "u-muted", futureMuteEnd);
        when(groupMemberRepository.find("crew", List.of("u-muted", "u-non-member")))
                .thenReturn(List.of(mutedMember));

        GroupMessageSendPermissionRequest request = new GroupMessageSendPermissionRequest();
        request.setGroupId("crew");
        request.setSenderIds(List.of("u-muted", "u-non-member"));

        GroupMessageSendPermissionResult result = service.check(request);

        assertEquals(GroupSendPermissionCode.MEMBER_MUTED, result.decisionFor("u-muted").permission());
        assertEquals(futureMuteEnd, result.decisionFor("u-muted").getMuteEndTime());
        assertEquals(GroupSendPermissionCode.NOT_MEMBER, result.decisionFor("u-non-member").permission());
        verify(permissionCache).getAll(anyCollection());
        verify(groupMemberRepository).find("crew", List.of("u-muted", "u-non-member"));
    }

    private static GroupPermissionMetadataSnapshot metadata(
            boolean exists,
            GroupTypeEnum groupType,
            GroupStatusEnum status,
            long membershipVersion) {
        GroupPermissionMetadataSnapshot snapshot = new GroupPermissionMetadataSnapshot();
        snapshot.setExists(exists);
        snapshot.setGroupType(groupType);
        snapshot.setStatusCode(status.getCode());
        snapshot.setMembershipVersion(membershipVersion);
        return snapshot;
    }

    private static GroupMember member(String groupId, String userId, long muteEndTime) {
        GroupMember member = new GroupMember();
        member.setGroupId(groupId);
        member.setUserId(userId);
        member.setMuteEndTime(muteEndTime);
        return member;
    }
}
