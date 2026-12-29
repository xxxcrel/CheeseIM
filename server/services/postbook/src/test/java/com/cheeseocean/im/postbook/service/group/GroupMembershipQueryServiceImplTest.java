package com.cheeseocean.im.postbook.service.group;

import com.cheeseocean.im.common.api.business.domain.Group;
import com.cheeseocean.im.common.api.business.domain.GroupMember;
import com.cheeseocean.im.common.api.enums.GroupStatusEnum;
import com.cheeseocean.im.common.api.enums.GroupTypeEnum;
import com.cheeseocean.im.common.api.group.GroupFanoutReceivePermissionResult;
import com.cheeseocean.im.common.core.business.repository.GroupMemberEpochRepository;
import com.cheeseocean.im.common.core.business.repository.GroupMemberRepository;
import com.cheeseocean.im.common.core.business.repository.GroupRepository;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * 群成员查询和群写扩散接收授权测试。
 *
 * @author xxxcrel
 */
class GroupMembershipQueryServiceImplTest {

    @Test
    void fanoutTrustsMatchingPageAfterOneGroupReadAndRechecksTheNextPage() {
        GroupMemberRepository memberRepo = mock(GroupMemberRepository.class);
        GroupRepository groupRepo = mock(GroupRepository.class);
        when(groupRepo.findById("crew"))
                .thenReturn(Optional.of(group(GroupStatusEnum.NORMAL, 10L)))
                .thenReturn(Optional.of(group(GroupStatusEnum.DISBANDED, 10L)));
        GroupMembershipQueryServiceImpl service = service(memberRepo, groupRepo);

        GroupFanoutReceivePermissionResult allowed =
                service.checkFanoutReceivePermissions("crew", 10L, List.of("u1", "u2"));
        assertEquals(10L, allowed.getCurrentMembershipVersion());
        assertEquals(List.of("u1", "u2"), allowed.getAuthorizedMemberIds());

        GroupFanoutReceivePermissionResult disbanded =
                service.checkFanoutReceivePermissions("crew", 10L, List.of("u3"));
        assertEquals(0L, disbanded.getCurrentMembershipVersion());
        assertEquals(List.of(), disbanded.getAuthorizedMemberIds());
        verify(groupRepo, times(2)).findById("crew");
        verifyNoInteractions(memberRepo);
    }

    @Test
    void fanoutForOlderPageIntersectsWithCurrentMembersIncludingMutedMembers() {
        GroupMemberRepository memberRepo = mock(GroupMemberRepository.class);
        GroupRepository groupRepo = mock(GroupRepository.class);
        when(groupRepo.findById("crew")).thenReturn(Optional.of(group(GroupStatusEnum.NORMAL, 11L)));
        GroupMember muted = new GroupMember();
        muted.setUserId("u2");
        muted.setMuteEndTime(Long.MAX_VALUE);
        GroupMember newcomer = new GroupMember();
        newcomer.setUserId("u3");
        when(memberRepo.find("crew", List.of("u1", "u2"))).thenReturn(List.of(muted, newcomer));
        GroupMembershipQueryServiceImpl service = service(memberRepo, groupRepo);

        GroupFanoutReceivePermissionResult result =
                service.checkFanoutReceivePermissions("crew", 10L, List.of("u1", "u2"));

        assertEquals(11L, result.getCurrentMembershipVersion());
        assertEquals(List.of("u2"), result.getAuthorizedMemberIds());
        verify(groupRepo).findById("crew");
        verify(memberRepo).find("crew", List.of("u1", "u2"));
        verifyNoMoreInteractions(groupRepo, memberRepo);
    }

    @Test
    void fanoutDeniesMissingBannedAndUnversionedGroups() {
        GroupMemberRepository memberRepo = mock(GroupMemberRepository.class);
        GroupRepository groupRepo = mock(GroupRepository.class);
        when(groupRepo.findById("missing")).thenReturn(Optional.empty());
        when(groupRepo.findById("banned")).thenReturn(Optional.of(group(GroupStatusEnum.BANNED, 10L)));
        when(groupRepo.findById("unversioned")).thenReturn(Optional.of(group(GroupStatusEnum.NORMAL, 0L)));
        GroupMembershipQueryServiceImpl service = service(memberRepo, groupRepo);

        for (String groupId : List.of("missing", "banned", "unversioned")) {
            GroupFanoutReceivePermissionResult denied =
                    service.checkFanoutReceivePermissions(groupId, 10L, List.of("u1"));
            assertEquals(0L, denied.getCurrentMembershipVersion());
            assertEquals(List.of(), denied.getAuthorizedMemberIds());
            verify(groupRepo).findById(groupId);
        }
        verifyNoInteractions(memberRepo);
    }

    @Test
    void fanoutPropagatesGroupReadFailure() {
        GroupMemberRepository memberRepo = mock(GroupMemberRepository.class);
        GroupRepository groupRepo = mock(GroupRepository.class);
        when(groupRepo.findById("crew")).thenThrow(new IllegalStateException("storage unavailable"));
        GroupMembershipQueryServiceImpl service = service(memberRepo, groupRepo);

        assertThrows(IllegalStateException.class,
                () -> service.checkFanoutReceivePermissions("crew", 10L, List.of("u1")));
        verifyNoInteractions(memberRepo);
    }

    @Test
    void queryGroupTypeShouldReturnNormalGroupWhenGroupDocHasType() {
        GroupMemberRepository memberRepo = mock(GroupMemberRepository.class);
        GroupRepository groupRepo = mock(GroupRepository.class);
        Group group = new Group();
        group.setGroupId("crew");
        group.setGroupType(GroupTypeEnum.NORMAL_GROUP);
        when(groupRepo.findById("crew")).thenReturn(Optional.of(group));

        GroupMembershipQueryServiceImpl service = service(memberRepo, groupRepo);

        assertEquals(GroupTypeEnum.NORMAL_GROUP, service.queryGroupType("crew"));
    }

    @Test
    void queryGroupTypeShouldReturnSuperGroupForLargeGroup() {
        GroupMemberRepository memberRepo = mock(GroupMemberRepository.class);
        GroupRepository groupRepo = mock(GroupRepository.class);
        Group group = new Group();
        group.setGroupId("big");
        group.setGroupType(GroupTypeEnum.SUPER_GROUP);
        when(groupRepo.findById("big")).thenReturn(Optional.of(group));

        GroupMembershipQueryServiceImpl service = service(memberRepo, groupRepo);

        assertEquals(GroupTypeEnum.SUPER_GROUP, service.queryGroupType("big"));
    }

    @Test
    void queryGroupTypeShouldReturnNullWhenGroupMissing() {
        GroupMemberRepository memberRepo = mock(GroupMemberRepository.class);
        GroupRepository groupRepo = mock(GroupRepository.class);
        when(groupRepo.findById("ghost")).thenReturn(Optional.empty());

        GroupMembershipQueryServiceImpl service = service(memberRepo, groupRepo);

        // null 表示群不存在或异常，postmaster 端按 NORMAL_GROUP 兜底
        assertNull(service.queryGroupType("ghost"));
    }

    @Test
    void queryGroupTypeShouldReturnNullForBlankGroupId() {
        GroupMemberRepository memberRepo = mock(GroupMemberRepository.class);
        GroupRepository groupRepo = mock(GroupRepository.class);

        GroupMembershipQueryServiceImpl service = service(memberRepo, groupRepo);

        assertNull(service.queryGroupType(null));
        assertNull(service.queryGroupType(""));
        assertNull(service.queryGroupType("   "));
    }

    @Test
    void queryConversationMembersShouldAcceptGroupConversationId() {
        GroupMemberRepository memberRepo = mock(GroupMemberRepository.class);
        GroupRepository groupRepo = mock(GroupRepository.class);
        GroupMember member = new GroupMember();
        member.setUserId("u1");
        when(memberRepo.findByGroupId("crew")).thenReturn(List.of(member));

        GroupMembershipQueryServiceImpl service = service(memberRepo, groupRepo);

        // 当前 ConversationIdUtil.group 产出 "g:{groupId}"，新前缀必须支持
        List<String> members = service.queryConversationMembers("g:crew");
        assertEquals(List.of("u1"), members);
    }

    @Test
    void queryConversationMembersShouldRejectUnknownPrefix() {
        GroupMemberRepository memberRepo = mock(GroupMemberRepository.class);
        GroupRepository groupRepo = mock(GroupRepository.class);
        GroupMembershipQueryServiceImpl service = service(memberRepo, groupRepo);

        assertEquals(List.of(), service.queryConversationMembers("unknown:legacy"));
    }

    private GroupMembershipQueryServiceImpl service(
            GroupMemberRepository memberRepo,
            GroupRepository groupRepo) {
        return new GroupMembershipQueryServiceImpl(
                memberRepo,
                mock(GroupMemberEpochRepository.class),
                groupRepo);
    }

    private static Group group(GroupStatusEnum status, long membershipVersion) {
        Group group = new Group();
        group.setStatus(status);
        group.setMembershipVersion(membershipVersion);
        return group;
    }
}
