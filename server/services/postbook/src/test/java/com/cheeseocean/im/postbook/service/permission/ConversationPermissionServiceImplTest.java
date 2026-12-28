package com.cheeseocean.im.postbook.service.permission;

import com.cheeseocean.im.common.api.business.domain.GroupMember;
import com.cheeseocean.im.common.api.business.domain.GroupMemberEpoch;
import com.cheeseocean.im.common.api.dto.conversation.MemberVersionRange;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.permission.ConversationPermissionRequest;
import com.cheeseocean.im.common.api.permission.PermissionCheckResult;
import com.cheeseocean.im.common.core.business.repository.GroupMemberEpochRepository;
import com.cheeseocean.im.common.core.business.repository.GroupMemberRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * @author xxxcrel
 */
class ConversationPermissionServiceImplTest {

    @ParameterizedTest
    @CsvSource({"A,s:A:B,true", "B,s:A:B,true", "C,s:A:B,false", "A,n:A,true", "B,n:A,false",
            "A,s:B:A,false", "A,s:A:B:extra,false", "A,s:A:B:,false", "A,unknown:A,false",
            "A,s:A:,false", "A,g:,false", "A,ng:,false"})
    void shouldAuthorizeOnlyCanonicalOwnedConversations(String userId, String conversationId, boolean allowed) {
        GroupMemberRepository members = mock(GroupMemberRepository.class);
        ConversationPermissionServiceImpl service = ConversationPermissionServiceTestFactory.create(members);

        assertThat(service.check(request(userId, conversationId)).isAllowed()).isEqualTo(allowed);
        verifyNoInteractions(members);
    }

    @ParameterizedTest
    @CsvSource({"g:crew", "ng:crew"})
    void shouldRecheckMembershipAfterLeavingGroup(String conversationId) {
        GroupMemberRepository members = mock(GroupMemberRepository.class);
        when(members.existsByGroupAndUser("crew", "A")).thenReturn(true, false);
        ConversationPermissionServiceImpl service = ConversationPermissionServiceTestFactory.create(members);

        assertThat(service.check(request("A", conversationId)).isAllowed()).isTrue();
        assertThat(service.check(request("A", conversationId)).isAllowed()).isFalse();
        verify(members, times(2)).existsByGroupAndUser("crew", "A");
    }

    @Test
    void shouldNotReusePreviousAllowWhenMembershipStorageFails() {
        GroupMemberRepository members = mock(GroupMemberRepository.class);
        when(members.existsByGroupAndUser("crew", "A")).thenReturn(true)
                .thenThrow(new IllegalStateException("storage unavailable"));
        ConversationPermissionServiceImpl service = ConversationPermissionServiceTestFactory.create(members);

        assertThat(service.check(request("A", "g:crew")).isAllowed()).isTrue();
        PermissionCheckResult failed = service.check(request("A", "g:crew"));
        assertThat(failed.isAllowed()).isFalse();
        assertThat(failed.getCode()).isEqualTo(Integer.toString(ErrorCode.INTERNAL_ERROR.getCode()));
    }

    @Test
    void shouldDenyMissingRequestOrIdentity() {
        ConversationPermissionServiceImpl service =
                ConversationPermissionServiceTestFactory.create(mock(GroupMemberRepository.class));

        assertThat(service.check(null).isAllowed()).isFalse();
        assertThat(service.check(request(null, "s:A:B")).isAllowed()).isFalse();
        assertThat(service.check(request(" ", "s:A:B")).isAllowed()).isFalse();
        assertThat(service.check(request("A", null)).isAllowed()).isFalse();
    }

    @Test
    void filterAccessibleShouldBatchFiftyGroupsIntoSingleInQueryAndKeepFailClosed() {
        GroupMemberRepository members = mock(GroupMemberRepository.class);
        List<String> conversations = new ArrayList<>();
        conversations.add("s:A:B");
        conversations.add("s:C:D");
        conversations.add("n:A");
        conversations.add("n:B");
        for (int i = 1; i <= 50; i++) {
            conversations.add("g:group-" + i);
        }
        GroupMember m1 = new GroupMember();
        m1.setGroupId("group-1");
        m1.setUserId("A");
        GroupMember m50 = new GroupMember();
        m50.setGroupId("group-50");
        m50.setUserId("A");
        when(members.findInGroups(eq("A"), anyList())).thenReturn(List.of(m1, m50));

        ConversationPermissionServiceImpl service = ConversationPermissionServiceTestFactory.create(members);
        Set<String> allowed = service.filterAccessible("A", conversations);

        assertThat(allowed).containsExactlyInAnyOrder("s:A:B", "n:A", "g:group-1", "g:group-50");
        verify(members, times(1)).findInGroups(eq("A"), argThat(ids -> ids.size() == 50));
        verify(members, never()).existsByGroupAndUser(anyString(), anyString());

        when(members.findInGroups(eq("A"), anyList())).thenThrow(new IllegalStateException("mongo unavailable"));
        Set<String> failedClosed = service.filterAccessible("A", conversations);
        assertThat(failedClosed).containsExactlyInAnyOrder("s:A:B", "n:A");
    }

    @Test
    void checkShouldAttachMinSeqAndVisibleVersionRangesAndFailClosedWithoutOpenEpoch() {
        GroupMemberRepository members = mock(GroupMemberRepository.class);
        GroupMemberEpochRepository epochRepo = mock(GroupMemberEpochRepository.class);
        UserConversationSyncPointRepository syncPointRepo = mock(UserConversationSyncPointRepository.class);
        when(members.existsByGroupAndUser("super", "u2")).thenReturn(true);

        GroupMemberEpoch e1 = new GroupMemberEpoch();
        e1.setGroupId("super");
        e1.setUserId("u2");
        e1.setJoinedVersion(1L);
        e1.setLeftVersionExclusive(2L);
        GroupMemberEpoch e2 = new GroupMemberEpoch();
        e2.setGroupId("super");
        e2.setUserId("u2");
        e2.setJoinedVersion(4L);
        e2.setLeftVersionExclusive(Long.MAX_VALUE);
        when(epochRepo.findForUser("u2", List.of("super"))).thenReturn(List.of(e1, e2));

        when(syncPointRepo.getMinSeq("u2", "g:super")).thenReturn(100L);

        ConversationPermissionServiceImpl service =
                new ConversationPermissionServiceImpl(members, epochRepo, syncPointRepo);
        PermissionCheckResult allowed = service.check(request("u2", "g:super"));
        assertThat(allowed.isAllowed()).isTrue();
        assertThat(allowed.getMinSeq()).isEqualTo(100L);
        assertThat(allowed.getVisibleVersionRanges()).containsExactly(
                new MemberVersionRange(1L, 2L),
                new MemberVersionRange(4L, Long.MAX_VALUE));

        // 全部区间已关闭（缺少有效 open epoch）必须 fail-closed
        when(epochRepo.findForUser("u2", List.of("super"))).thenReturn(List.of(e1));
        PermissionCheckResult denied = service.check(request("u2", "g:super"));
        assertThat(denied.isAllowed()).isFalse();
    }

    private ConversationPermissionRequest request(String userId, String conversationId) {
        ConversationPermissionRequest request = new ConversationPermissionRequest();
        request.setUserId(userId);
        request.setConversationId(conversationId);
        return request;
    }

    @ParameterizedTest
    @CsvSource({"A,s:A:B,true", "C,s:A:B,false", "A,n:A,true", "B,n:A,false", "A,g:,false", ",s:A:B,false"})
    void canAccessShouldSkipSyncPointForOwnedConversations(String userId, String conversationId, boolean allowed) {
        GroupMemberRepository members = mock(GroupMemberRepository.class);
        UserConversationSyncPointRepository syncPoints = mock(UserConversationSyncPointRepository.class);
        ConversationPermissionServiceImpl service =
                ConversationPermissionServiceTestFactory.create(members, null, syncPoints);

        assertThat(service.canAccess(userId, conversationId)).isEqualTo(allowed);
        verifyNoInteractions(members, syncPoints);
    }

    @Test
    void canAccessShouldFailClosedForGroupsWithoutSyncPointQueries() {
        GroupMemberRepository members = mock(GroupMemberRepository.class);
        GroupMemberEpochRepository epochs = mock(GroupMemberEpochRepository.class);
        UserConversationSyncPointRepository syncPoints = mock(UserConversationSyncPointRepository.class);
        GroupMemberEpoch open = new GroupMemberEpoch();
        open.setGroupId("crew");
        open.setUserId("A");
        open.setJoinedVersion(1L);
        open.setLeftVersionExclusive(Long.MAX_VALUE);
        GroupMemberEpoch closed = new GroupMemberEpoch();
        closed.setGroupId("gone");
        closed.setUserId("A");
        closed.setJoinedVersion(1L);
        closed.setLeftVersionExclusive(3L);
        when(members.existsByGroupAndUser("crew", "A")).thenReturn(true);
        when(members.existsByGroupAndUser("gone", "A")).thenReturn(true);
        when(members.existsByGroupAndUser("broken", "A")).thenThrow(new IllegalStateException("down"));
        when(epochs.findForUser("A", List.of("crew"))).thenReturn(List.of(open));
        when(epochs.findForUser("A", List.of("gone"))).thenReturn(List.of(closed));
        ConversationPermissionServiceImpl service =
                ConversationPermissionServiceTestFactory.create(members, epochs, syncPoints);

        assertThat(service.canAccess("A", "g:crew")).isTrue();
        assertThat(service.canAccess("A", "ng:crew")).isTrue();
        assertThat(service.canAccess("A", "g:gone")).isFalse();
        assertThat(service.canAccess("A", "g:stranger")).isFalse();
        assertThat(service.canAccess("A", "g:broken")).isFalse();
        verifyNoInteractions(syncPoints);
    }
}
