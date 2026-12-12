package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.business.domain.Blacklist;
import com.cheeseocean.im.common.api.business.domain.ConversationSequence;
import com.cheeseocean.im.common.api.business.domain.FriendRequest;
import com.cheeseocean.im.common.api.business.domain.Friendship;
import com.cheeseocean.im.common.api.business.domain.Group;
import com.cheeseocean.im.common.api.business.domain.GroupRequest;
import com.cheeseocean.im.common.api.business.domain.User;
import com.cheeseocean.im.common.api.enums.GroupStatusEnum;
import com.cheeseocean.im.common.api.enums.GroupTypeEnum;
import com.cheeseocean.im.common.api.enums.HandleResultEnum;
import com.cheeseocean.im.common.api.enums.NeedVerificationEnum;
import com.cheeseocean.im.common.api.session.UserSecurityState;
import com.cheeseocean.im.common.core.business.repository.BlacklistRepository;
import com.cheeseocean.im.common.core.business.repository.ConversationSequenceRepository;
import com.cheeseocean.im.common.core.business.repository.FriendRequestRepository;
import com.cheeseocean.im.common.core.business.repository.FriendshipRepository;
import com.cheeseocean.im.common.core.business.repository.GroupRepository;
import com.cheeseocean.im.common.core.business.repository.GroupRequestRepository;
import com.cheeseocean.im.common.core.business.repository.UserRepository;
import com.cheeseocean.im.common.core.business.repository.UserSecurityStateRepository;
import com.cheeseocean.im.common.core.queue.dlt.DltRedriveAuditStore;
import com.cheeseocean.im.common.core.queue.dlt.DltRedriveCommand;
import com.cheeseocean.im.storage.jdbc.dialect.SqlDialect;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * P2 业务存储 9 张表共享契约测试基类（TCK），供 PostgreSQL / MySQL 方言模块继承复用。
 *
 * @author xxxcrel
 */
public abstract class AbstractBusinessP2ContractTest {

    protected abstract JdbcTemplate jdbcTemplate();

    protected abstract TransactionTemplate transactionTemplate();

    protected abstract SqlDialect dialect();

    @Test
    void userRepositoryShouldSupportUpsertSearchPaginationAndFieldWhitelist() {
        UserRepository repo = new JdbcUserRepository(jdbcTemplate(), dialect());
        User alice = user("u1", "Alice", 0, 1, 1_000L);
        User bob = user("u2", "Bob_Smith", 0, 0, 2_000L);
        User notifier = user("sys1", "SystemNotify", 2, 0, 3_000L);
        repo.saveAll(List.of(alice, bob, notifier));

        // 重复保存应覆盖昵称但保留原始 createTime。
        User aliceUpdated = user("u1", "AliceNew", 0, 2, 9_999L);
        repo.saveAll(List.of(aliceUpdated));

        assertThat(repo.exists("u1")).isTrue();
        assertThat(repo.exists("missing")).isFalse();
        assertThat(repo.findById("u1")).get().satisfies(u -> {
            assertThat(u.getNickname()).isEqualTo("AliceNew");
            assertThat(u.getReceiveOpt()).isEqualTo(2);
            assertThat(u.getCreateTime()).isEqualTo(1_000L);
        });
        assertThat(repo.findByIds(List.of("u1", "sys1", "none"))).hasSize(2);
        assertThat(repo.findByNickname("alicenew")).extracting(User::getUserId).containsExactly("u1");
        assertThat(repo.findByAppManagerLevelGte(2)).extracting(User::getUserId).containsExactly("sys1");
        assertThat(repo.countAll()).isEqualTo(2L);
        assertThat(repo.pageAll(10, 0)).extracting(User::getUserId).containsExactly("u2", "u1");
        assertThat(repo.pageByKeyword("bob", 10, 0)).extracting(User::getUserId).containsExactly("u2");
        assertThat(repo.countByKeyword("u1")).isEqualTo(1L);
        assertThat(repo.findAllUserIds(10, 0)).containsExactly("u1", "u2", "sys1");
        assertThat(repo.findExistingUserIds(List.of("u1", "missing", "u2"))).containsExactlyInAnyOrder("u1", "u2");
        assertThat(repo.pageNotificationAccounts("system", null, 10, 0))
                .extracting(User::getUserId).containsExactly("sys1");
        assertThat(repo.getGlobalReceiveOption("u1")).isEqualTo(2);
        assertThat(repo.getGlobalReceiveOption("missing")).isEqualTo(0);

        repo.updateFields("u1", Map.of("faceUrl", "https://cdn/a.png", "receiveOpt", 1));
        assertThat(repo.findById("u1")).get().satisfies(u -> {
            assertThat(u.getAvatarUrl()).isEqualTo("https://cdn/a.png");
            assertThat(u.getReceiveOpt()).isEqualTo(1);
        });
        assertThatThrownBy(() -> repo.updateFields("u1", Map.of("unknownCol", "x")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void userSecurityStateShouldAdvanceMonotonically() {
        UserSecurityStateRepository repo =
                new JdbcUserSecurityStateRepository(jdbcTemplate(), transactionTemplate(), dialect());
        assertThat(repo.findByUserId("u1")).isEmpty();

        UserSecurityState bumped = repo.bumpTokenVersion("u1");
        assertThat(bumped.getTokenVersion()).isEqualTo(2L);
        assertThat(bumped.isBanned()).isFalse();

        UserSecurityState banned = repo.setBanned("u1", true);
        assertThat(banned.isBanned()).isTrue();
        assertThat(banned.getTokenVersion()).isEqualTo(3L);
        assertThat(banned.getRevokedBeforeMs()).isGreaterThan(0L);

        long highWatermark = banned.getRevokedBeforeMs() + 60_000L;
        UserSecurityState advanced = repo.advanceRevokedBefore("u1", highWatermark);
        assertThat(advanced.getRevokedBeforeMs()).isEqualTo(highWatermark);

        // 更小的时间戳不得回退已推进水位。
        UserSecurityState noRegression = repo.advanceRevokedBefore("u1", 1_000L);
        assertThat(noRegression.getRevokedBeforeMs()).isEqualTo(highWatermark);

        UserSecurityState unbanned = repo.setBanned("u1", false);
        assertThat(unbanned.isBanned()).isFalse();
        assertThat(unbanned.getRevokedBeforeMs()).isEqualTo(highWatermark);
    }

    @Test
    void blacklistShouldRespectDirectionalCheckAndIdempotency() {
        BlacklistRepository repo = new JdbcBlacklistRepository(jdbcTemplate(), dialect());
        repo.blockUser("u2", "u1");
        repo.blockUser("u2", "u1");

        // isBlocked(sender, target) 检查 target 是否拉黑了 sender。
        assertThat(repo.isBlocked("u1", "u2")).isTrue();
        assertThat(repo.isBlocked("u2", "u1")).isFalse();
        assertThat(repo.listBlockedUserIds("u2")).containsExactly("u1");
        List<Blacklist> entries = repo.listBlacklist("u2");
        assertThat(entries).hasSize(1);
        assertThat(entries.get(0).getId()).isEqualTo("u2:u1");

        repo.unblockUser("u2", "u1");
        assertThat(repo.isBlocked("u1", "u2")).isFalse();
        assertThat(repo.listBlockedUserIds("u2")).isEmpty();
    }

    @Test
    void friendshipAndFriendRequestRepositoriesShouldSupportSortFilterAndUpdates() {
        FriendshipRepository friendships = new JdbcFriendshipRepository(jdbcTemplate(), dialect());
        Friendship f1 = friendship("u1", "u2", false, 1_000L);
        Friendship f2 = friendship("u1", "u3", true, 500L);
        Friendship f3 = friendship("u2", "u1", false, 1_000L);
        friendships.saveAll(List.of(f1, f2, f3));

        assertThat(friendships.findOwnerFriends("u1", 10, 0))
                .extracting(Friendship::getFriendId).containsExactly("u3", "u2");
        assertThat(friendships.findOwnerFriendUserIds("u1", 1)).containsExactly("u3");
        assertThat(friendships.findFriends("u1", List.of("u2", "u9")))
                .extracting(Friendship::getFriendId).containsExactly("u2");
        assertThat(friendships.findReverseFriends("u1", List.of("u2", "u3")))
                .extracting(Friendship::getUserId).containsExactly("u2");
        assertThat(friendships.findOwnersByFriendUserId("u1")).containsExactly("u2");

        friendships.updateFields("u1", "u2", Map.of("remark", "mate", "isPinned", true));
        assertThat(friendships.find("u1", "u2").getRemark()).isEqualTo("mate");
        assertThat(friendships.findOwnerFriends("u1", 10, 0))
                .extracting(Friendship::getFriendId).containsExactly("u2", "u3");

        friendships.updateBatchFields("u1", List.of("u2", "u3"), Map.of("ex", "batch"));
        assertThat(friendships.find("u1", "u3").getEx()).isEqualTo("batch");

        friendships.delete("u1", List.of("u3"));
        assertThat(friendships.find("u1", "u3")).isNull();

        FriendRequestRepository requests = new JdbcFriendRequestRepository(jdbcTemplate(), dialect());
        FriendRequest r1 = friendRequest("u1", "u2", HandleResultEnum.PENDING, 1_000L, 1_500L);
        FriendRequest r2 = friendRequest("u2", "u1", HandleResultEnum.ACCEPTED, 2_000L, 2_500L);
        requests.saveAll(List.of(r1, r2));

        assertThat(requests.findBothDirections("u1", "u2"))
                .extracting(FriendRequest::getId).containsExactly("u2:u1", "u1:u2");
        assertThat(requests.findIncoming("u2", List.of(HandleResultEnum.PENDING.getCode()), 10, 0)).hasSize(1);
        assertThat(requests.findOutgoing("u2", List.of(HandleResultEnum.ACCEPTED.getCode()), 10, 0)).hasSize(1);
        assertThat(requests.countUnhandled("u2", 1_000L)).isEqualTo(1L);

        requests.updateFields("u1", "u2", Map.of("handleResult", HandleResultEnum.REJECTED, "updatedAt", 3_000L));
        assertThat(requests.find("u1", "u2").getHandleResult()).isEqualTo(HandleResultEnum.REJECTED);
        assertThat(requests.countUnhandled("u2", 1_000L)).isEqualTo(0L);

        requests.delete("u1", "u2");
        assertThat(requests.find("u1", "u2")).isNull();
    }

    @Test
    void groupAndGroupRequestRepositoriesShouldSupportVersionTransitionsAndSearch() {
        GroupRepository groups = new JdbcGroupRepository(jdbcTemplate(), transactionTemplate(), dialect());
        Group g1 = group("g1", "Alpha", GroupStatusEnum.NORMAL, 0L, 1_000L);
        Group g2 = group("g2", "Beta", GroupStatusEnum.NORMAL, 1L, 2_000L);
        Group g3 = group("g3", "AlphaOld", GroupStatusEnum.DISBANDED, 1L, 3_000L);
        groups.saveAll(List.of(g1, g2, g3));

        assertThat(groups.incrementMembershipVersion("g1")).isEqualTo(0L);
        assertThat(groups.initializeMembershipVersion("g1")).isTrue();
        assertThat(groups.initializeMembershipVersion("g1")).isFalse();
        assertThat(groups.incrementMembershipVersion("g1")).isEqualTo(2L);
        assertThat(groups.incrementMembershipVersion("missing")).isEqualTo(0L);

        assertThat(groups.countByKeyword("alpha")).isEqualTo(1L);
        assertThat(groups.pageByKeyword("alpha", 10, 0)).extracting(Group::getGroupId).containsExactly("g1");
        assertThat(groups.findJoinSortedGroupIds(List.of("g2", "g1", "g3"))).containsExactly("g1", "g2");
        assertThat(groups.pageJoinedGroups(List.of("g2", "g1", "g3"), "b", 10, 0))
                .extracting(Group::getGroupId).containsExactly("g2");

        groups.updateStatus("g2", GroupStatusEnum.DISBANDED.getCode());
        assertThat(groups.findJoinSortedGroupIds(List.of("g2", "g1"))).containsExactly("g1");

        GroupRequestRepository groupRequests = new JdbcGroupRequestRepository(jdbcTemplate(), dialect());
        GroupRequest req1 = groupRequest("u1", "g1", HandleResultEnum.PENDING, 1_000L);
        GroupRequest req2 = groupRequest("u2", "g1", HandleResultEnum.ACCEPTED, 2_000L);
        groupRequests.saveAll(List.of(req1, req2));

        assertThat(groupRequests.findByUserAndGroup("u1", "g1")).isPresent();
        assertThat(groupRequests.findByGroup("g1", List.of("u1", "u2"))).hasSize(2);
        assertThat(groupRequests.pageByUser("u1", List.of("g1"), List.of(0), 10, 0)).hasSize(1);
        assertThat(groupRequests.pageByGroups(List.of("g1"), null, 10, 0))
                .extracting(GroupRequest::getUserId).containsExactly("u2", "u1");
        assertThat(groupRequests.countUnhandled(List.of("g1"), 500L)).isEqualTo(1L);

        groupRequests.updateFields("u1", "g1", Map.of("handleResult", HandleResultEnum.REJECTED.getCode()));
        assertThat(groupRequests.countUnhandled(List.of("g1"), 500L)).isEqualTo(0L);
        groupRequests.delete("u1", "g1");
        assertThat(groupRequests.findByUserAndGroup("u1", "g1")).isEmpty();
    }

    @Test
    void conversationSequenceShouldAllocateDisjointSegmentsUnderConcurrency() throws Exception {
        ConversationSequenceRepository repo =
                new JdbcConversationSequenceRepository(jdbcTemplate(), transactionTemplate(), dialect());

        assertThat(repo.allocate("s:u1:u2", 50L)).isEqualTo(0L);
        assertThat(repo.allocate("s:u1:u2", 50L)).isEqualTo(50L);
        assertThat(repo.getMaxSeq("s:u1:u2")).isEqualTo(100L);

        repo.setMinSeq("s:u1:u2", 10L);
        assertThat(repo.getMinSeq("s:u1:u2")).isEqualTo(10L);
        repo.setMaxSeq("g:crew", 250L);
        ConversationSequence seq = repo.find("g:crew");
        assertThat(seq).isNotNull();
        assertThat(seq.getMaxSeq()).isEqualTo(250L);
        assertThat(seq.getMinSeq()).isEqualTo(0L);
        assertThat(repo.getMaxSeqBatch(List.of("s:u1:u2", "g:crew", "missing")))
                .containsExactlyInAnyOrderEntriesOf(Map.of("s:u1:u2", 100L, "g:crew", 250L));

        int threads = 8;
        int roundsPerThread = 15;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Callable<List<Long>>> tasks = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                tasks.add(() -> {
                    List<Long> starts = new ArrayList<>(roundsPerThread);
                    for (int r = 0; r < roundsPerThread; r++) {
                        starts.add(repo.allocate("g:hot", 100L));
                    }
                    return starts;
                });
            }
            Set<Long> allStarts = new HashSet<>();
            for (Future<List<Long>> future : pool.invokeAll(tasks)) {
                allStarts.addAll(future.get());
            }
            assertThat(allStarts).hasSize(threads * roundsPerThread);
            assertThat(repo.getMaxSeq("g:hot")).isEqualTo((long) threads * roundsPerThread * 100L);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void dltRedriveAuditStoreShouldEnforceLeaseFencingIdentityAndTerminalCompletion() {
        DltRedriveAuditStore store =
                new JdbcDltRedriveAuditStore(jdbcTemplate(), transactionTemplate(), dialect());
        DltRedriveCommand cmd = new DltRedriveCommand("op-1", "ingress", 2, 100L, "sha-1", "admin", "replay");

        DltRedriveAuditStore.Claim first = store.claim(cmd, "sha-1", "owner-A", 10_000L, 5_000L);
        assertThat(first.status()).isEqualTo(DltRedriveAuditStore.ClaimStatus.ACQUIRED);
        assertThat(first.generation()).isEqualTo(1L);

        // 租约未过期时返回 BUSY。
        DltRedriveAuditStore.Claim busy = store.claim(cmd, "sha-1", "owner-B", 12_000L, 5_000L);
        assertThat(busy.status()).isEqualTo(DltRedriveAuditStore.ClaimStatus.BUSY);

        // 同 operationId 绑定不同载荷/偏移必须拒绝。
        DltRedriveCommand mismatched = new DltRedriveCommand("op-1", "ingress", 2, 999L, "sha-1", "admin", "replay");
        assertThatThrownBy(() -> store.claim(mismatched, "sha-1", "owner-B", 20_000L, 5_000L))
                .isInstanceOf(IllegalArgumentException.class);

        // 租约过期后允许接管，generation 递增。
        DltRedriveAuditStore.Claim takeover = store.claim(cmd, "sha-1", "owner-B", 20_000L, 5_000L);
        assertThat(takeover.status()).isEqualTo(DltRedriveAuditStore.ClaimStatus.ACQUIRED);
        assertThat(takeover.generation()).isEqualTo(2L);

        // 旧 owner/generation 完成被围栏拒绝。
        assertThat(store.complete("op-1", "owner-A", 1L, 21_000L)).isFalse();

        // 失败后释放租约，允许下一次重试。
        store.fail("op-1", "owner-B", 2L, 21_500L, "broker timeout");
        DltRedriveAuditStore.Claim retry = store.claim(cmd, "sha-1", "owner-C", 22_000L, 5_000L);
        assertThat(retry.status()).isEqualTo(DltRedriveAuditStore.ClaimStatus.ACQUIRED);
        assertThat(retry.generation()).isEqualTo(3L);

        assertThat(store.complete("op-1", "owner-C", 3L, 23_000L)).isTrue();
        DltRedriveAuditStore.Claim completed = store.claim(cmd, "sha-1", "owner-D", 30_000L, 5_000L);
        assertThat(completed.status()).isEqualTo(DltRedriveAuditStore.ClaimStatus.COMPLETED);
        assertThat(completed.generation()).isEqualTo(3L);
    }

    private static User user(String userId, String nickname, int level, int receiveOpt, long createTime) {
        User user = new User();
        user.setUserId(userId);
        user.setNickname(nickname);
        user.setAvatarUrl("https://cdn/" + userId + ".png");
        user.setAppManagerLevel(level);
        user.setReceiveOpt(receiveOpt);
        user.setCreateTime(createTime);
        return user;
    }

    private static Friendship friendship(String ownerId, String friendId, boolean pinned, long createdAt) {
        Friendship friendship = new Friendship();
        friendship.setUserId(ownerId);
        friendship.setFriendId(friendId);
        friendship.setPinned(pinned);
        friendship.setCreatedAt(createdAt);
        return friendship;
    }

    private static FriendRequest friendRequest(
            String from,
            String to,
            HandleResultEnum result,
            long createTime,
            long updatedAt) {
        FriendRequest request = new FriendRequest();
        request.setFromUserId(from);
        request.setToUserId(to);
        request.setHandleResult(result);
        request.setReqMsg("hi");
        request.setCreateTime(createTime);
        request.setUpdatedAt(updatedAt);
        return request;
    }

    private static Group group(
            String groupId,
            String name,
            GroupStatusEnum status,
            long membershipVersion,
            long createTime) {
        Group group = new Group();
        group.setGroupId(groupId);
        group.setGroupName(name);
        group.setStatus(status);
        group.setGroupType(GroupTypeEnum.NORMAL_GROUP);
        group.setNeedVerification(NeedVerificationEnum.REQUIRED);
        group.setMembershipVersion(membershipVersion);
        group.setCreateTime(createTime);
        return group;
    }

    private static GroupRequest groupRequest(
            String userId,
            String groupId,
            HandleResultEnum result,
            long reqTime) {
        GroupRequest request = new GroupRequest();
        request.setUserId(userId);
        request.setGroupId(groupId);
        request.setHandleResult(result);
        request.setReqMsg("join");
        request.setReqTime(reqTime);
        return request;
    }
}
