package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.business.domain.ConversationControlEvent;
import com.cheeseocean.im.common.api.business.domain.ConversationVersionLog;
import com.cheeseocean.im.common.api.business.domain.GroupMember;
import com.cheeseocean.im.common.api.business.domain.GroupMemberEpoch;
import com.cheeseocean.im.common.api.business.domain.UserConversation;
import com.cheeseocean.im.common.api.business.domain.UserConversationSyncPoint;
import com.cheeseocean.im.common.api.enums.ControlEventDeliveryStateEnum;
import com.cheeseocean.im.common.api.enums.ControlEventTypeEnum;
import com.cheeseocean.im.common.api.enums.ConversationVersionOperation;
import com.cheeseocean.im.common.api.enums.GroupMemberRoleEnum;
import com.cheeseocean.im.common.api.enums.ReceiveOption;
import com.cheeseocean.im.common.core.business.repository.ConversationDeliveryPreferenceRepository;
import com.cheeseocean.im.common.core.business.repository.ConversationVersionLogRepository;
import com.cheeseocean.im.common.core.business.repository.DeviceConversationDeliveryRepository;
import com.cheeseocean.im.common.core.business.repository.GroupMemberEpochRepository;
import com.cheeseocean.im.common.core.business.repository.GroupMemberRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.common.core.business.transaction.PersistenceTransactionExecutor;
import com.cheeseocean.im.common.core.store.fanout.GroupFanoutJobStore;
import com.cheeseocean.im.storage.jdbc.transaction.JdbcPersistenceTransactionExecutor;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static com.cheeseocean.im.storage.jdbc.jooq.tables.ImDeviceConversationDelivery.IM_DEVICE_CONVERSATION_DELIVERY;
import static com.cheeseocean.im.storage.jdbc.jooq.Tables.IM_CONVERSATION_VIEW_REPAIR_CHECKPOINT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * P3 业务存储 9 个热路径与事务仓储 + 事务执行器 + 过期清理器的共享契约测试基类（TCK）。
 *
 * @author xxxcrel
 */
public abstract class AbstractBusinessP3ContractTest {

    protected abstract DSLContext dsl();

    protected abstract TransactionTemplate transactionTemplate();

    @Test
    void viewRepairPagesShouldSeekRawKeysAcrossBoundariesAndRevisitInsertedKeys() {
        UserConversationSyncPointRepository repo =
                new JdbcUserConversationSyncPointRepository(dsl(), transactionTemplate());
        for (int size : List.of(199, 200, 201, 601)) {
            String user = "repair_page_" + size;
            List<UserConversationSyncPointRepository.MaxSeqUpdate> entries = new ArrayList<>();
            for (int i = 0; i < size; i++) {
                entries.add(new UserConversationSyncPointRepository.MaxSeqUpdate(user, "g:" + String.format("%04d", i), 10L));
            }
            repo.updateMaxSeqBatch(entries);
            String after = null;
            List<String> scanned = new ArrayList<>();
            while (true) {
                List<UserConversationSyncPoint> page = repo.findViewRepairPage(user, after, 200);
                assertThat(page).hasSizeLessThanOrEqualTo(200);
                if (page.isEmpty()) {
                    break;
                }
                scanned.addAll(page.stream().map(UserConversationSyncPoint::getConversationId).toList());
                after = page.getLast().getConversationId();
            }
            assertThat(scanned).hasSize(size).doesNotHaveDuplicates().isSorted();
            assertThat(repo.findViewRepairPage(user, "g:0199", 200)).hasSize(Math.min(200, Math.max(0, size - 200)));
        }
        repo.updateDeletedSeq("repair_special", "g:deleted", 10L);
        repo.updateMaxSeq("repair_special", "g:deleted", 10L);
        repo.updateMaxSeq("repair_special", "s:present", 10L);
        UserConversationRepository views = new JdbcUserConversationRepository(dsl());
        views.createIfAbsent(conversation("repair_special", "s:present", 1, "present", ReceiveOption.RECEIVE.getCode(), 1L));
        assertThat(repo.findViewRepairPage("repair_special", null, 200))
                .extracting(UserConversationSyncPoint::getConversationId).containsExactly("g:deleted", "s:present");
        repo.updateMaxSeq("repair_special", "a:inserted_before", 11L);
        repo.updateMaxSeq("repair_special", "z:inserted_after", 11L);
        assertThat(repo.findViewRepairPage("repair_special", "s:present", 200))
                .extracting(UserConversationSyncPoint::getConversationId).containsExactly("z:inserted_after");
        assertThat(repo.findViewRepairPage("repair_special", null, 200))
                .extracting(UserConversationSyncPoint::getConversationId)
                .containsExactly("a:inserted_before", "g:deleted", "s:present", "z:inserted_after");
        assertThat(repo.findViewRepairPage("repair_empty", null, 200)).isEmpty();
        assertThat(repo.findViewRepairCheckpoint("repair_empty"))
                .isEqualTo(new UserConversationSyncPointRepository.ViewRepairCheckpoint(0L, null, 0L));
        assertThat(dsl().fetchCount(IM_CONVERSATION_VIEW_REPAIR_CHECKPOINT,
                IM_CONVERSATION_VIEW_REPAIR_CHECKPOINT.USER_ID.eq("repair_empty")))
                .isZero();
    }

    @Test
    void viewRepairShouldAdvanceAcrossEntirePagesWithExistingViews() {
        UserConversationSyncPointRepository repo =
                new JdbcUserConversationSyncPointRepository(dsl(), transactionTemplate());
        UserConversationRepository views = new JdbcUserConversationRepository(dsl());
        List<UserConversation> present = new ArrayList<>();
        List<UserConversationSyncPointRepository.MaxSeqUpdate> points = new ArrayList<>();
        for (int i = 0; i < 201; i++) {
            String id = "g:" + String.format("%04d", i);
            points.add(new UserConversationSyncPointRepository.MaxSeqUpdate("repair_all_views", id, 10L));
            present.add(conversation("repair_all_views", id, 2, "present", ReceiveOption.RECEIVE.getCode(), 1L));
        }
        repo.updateMaxSeqBatch(points);
        views.createIfAbsentBatch(present);
        var first = repo.findViewRepairPage("repair_all_views", null, 200);
        assertThat(first).hasSize(200);
        assertThat(views.findByIds("repair_all_views", first.stream()
                .map(UserConversationSyncPoint::getConversationId).toList())).hasSize(200);
        var initial = repo.findViewRepairCheckpoint("repair_all_views");
        assertThat(repo.compareAndSetViewRepairCheckpoint(
                "repair_all_views", initial, first.getLast().getConversationId(), false)).isTrue();
        var checkpoint = repo.findViewRepairCheckpoint("repair_all_views");
        assertThat(repo.findViewRepairPage("repair_all_views", checkpoint.afterConversationId(), 200))
                .extracting(UserConversationSyncPoint::getConversationId).containsExactly("g:0200");
    }

    @Test
    void viewRepairCheckpointShouldRejectStaleWritersAcrossWrapAndRollbackAtomically() throws Exception {
        UserConversationSyncPointRepository first =
                new JdbcUserConversationSyncPointRepository(dsl(), transactionTemplate());
        UserConversationSyncPointRepository second =
                new JdbcUserConversationSyncPointRepository(dsl(), transactionTemplate());
        var initial = first.findViewRepairCheckpoint("repair_cas");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            var results = pool.invokeAll(List.<Callable<Boolean>>of(
                    () -> first.compareAndSetViewRepairCheckpoint("repair_cas", initial, "g:1", false),
                    () -> second.compareAndSetViewRepairCheckpoint("repair_cas", initial, "g:2", false)));
            assertThat(List.of(results.get(0).get(), results.get(1).get())).containsExactlyInAnyOrder(true, false);
        } finally {
            pool.shutdownNow();
        }
        var advanced = first.findViewRepairCheckpoint("repair_cas");
        assertThat(advanced.revision()).isEqualTo(1L);
        assertThat(first.compareAndSetViewRepairCheckpoint("repair_cas", advanced, null, true)).isTrue();
        var wrapped = first.findViewRepairCheckpoint("repair_cas");
        assertThat(wrapped).isEqualTo(new UserConversationSyncPointRepository.ViewRepairCheckpoint(1L, null, 2L));
        assertThat(second.compareAndSetViewRepairCheckpoint("repair_cas", initial, "g:stale", false)).isFalse();
        assertThat(second.compareAndSetViewRepairCheckpoint("repair_cas", advanced, "g:stale", false)).isFalse();
        assertThatThrownBy(() -> transactionTemplate().executeWithoutResult(status -> {
            assertThat(first.compareAndSetViewRepairCheckpoint("repair_cas", wrapped, "g:rollback", false)).isTrue();
            first.updateMaxSeq("repair_cas", "g:rollback", 12L);
            throw new IllegalStateException("rollback");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(first.findViewRepairCheckpoint("repair_cas")).isEqualTo(wrapped);
        assertThat(first.findViewRepairPage("repair_cas", null, 200)).isEmpty();
        assertThatThrownBy(() -> transactionTemplate().executeWithoutResult(status -> {
            assertThat(first.compareAndSetViewRepairCheckpoint("repair_initial_rollback", initial, "g:1", false)).isTrue();
            throw new IllegalStateException("rollback");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(first.findViewRepairCheckpoint("repair_initial_rollback")).isEqualTo(initial);
        assertThat(first.compareAndSetViewRepairCheckpoint("repair_cas", wrapped, "g:replay", false)).isTrue();
    }

    @Test
    void groupMemberEpochsShouldLoadAllIntervalsForUserAndRequestedGroups() {
        GroupMemberEpochRepository epochRepo = new JdbcGroupMemberEpochRepository(dsl());
        GroupMemberEpoch first = epoch("e1", "g1", "u1", 1L, 2L);
        GroupMemberEpoch rejoined = epoch("e2", "g1", "u1", 3L, Long.MAX_VALUE);
        GroupMemberEpoch secondGroup = epoch("e3", "g2", "u1", 2L, Long.MAX_VALUE);
        epochRepo.openAll(List.of(secondGroup, rejoined, first,
                epoch("e4", "g1", "u2", 1L, Long.MAX_VALUE),
                epoch("e5", "g3", "u1", 1L, Long.MAX_VALUE)));

        assertThat(epochRepo.findForUser("u1", List.of("g2", "g1", "g1", " ", "missing")))
                .containsExactly(first, rejoined, secondGroup);
        assertThat(epochRepo.findForUser("u1", List.of())).isEmpty();
        assertThat(epochRepo.findForUser("u1", List.of(" "))).isEmpty();
        assertThat(epochRepo.findForUser("u1", null)).isEmpty();
        assertThat(epochRepo.findForUser(" ", List.of("g1"))).isEmpty();
    }

    @Test
    void groupMemberAndEpochRepositoriesShouldParticipateInAtomicTransactions() {
        GroupMemberRepository memberRepo = new JdbcGroupMemberRepository(dsl());
        GroupMemberEpochRepository epochRepo = new JdbcGroupMemberEpochRepository(dsl());
        PersistenceTransactionExecutor tx = new JdbcPersistenceTransactionExecutor(transactionTemplate());

        assertThat(tx.isTransactionsEnabled()).isTrue();

        // 事务成功提交：同时写入群成员和版本 1 基线 epoch。
        tx.execute(() -> {
            memberRepo.saveAll(List.of(
                    member("g1", "u1", "Owner", GroupMemberRoleEnum.OWNER, 1_000L),
                    member("g1", "u2", "Alice", GroupMemberRoleEnum.MEMBER, 2_000L),
                    member("g1", "u3", "Bob", GroupMemberRoleEnum.ADMIN, 3_000L)
            ));
            epochRepo.saveBaseline(List.of(
                    epoch("e1", "g1", "u1", 1L, Long.MAX_VALUE),
                    epoch("e2", "g1", "u2", 1L, Long.MAX_VALUE),
                    epoch("e3", "g1", "u3", 1L, Long.MAX_VALUE)
            ));
        });

        assertThat(memberRepo.countByGroupId("g1")).isEqualTo(3L);
        assertThat(memberRepo.findOwner("g1")).get().extracting(GroupMember::getUserId).isEqualTo("u1");
        assertThat(memberRepo.findByGroupIdAndRole("g1", GroupMemberRoleEnum.OWNER.getCode()))
                .extracting(GroupMember::getUserId).containsExactly("u1");
        assertThat(memberRepo.findRoleUserIds("g1", GroupMemberRoleEnum.ADMIN.getCode())).containsExactly("u3");
        assertThat(memberRepo.findMemberUserIds("g1")).containsExactlyInAnyOrder("u1", "u2", "u3");
        assertThat(memberRepo.findGroupIdsByUserId("u2")).containsExactly("g1");
        assertThat(memberRepo.findManagedGroupIds("u3")).containsExactly("g1");
        assertThat(memberRepo.findInGroups("u2", List.of("g1", "g9"))).hasSize(1);
        assertThat(memberRepo.find("g1", List.of("u1", "u3", "missing"))).hasSize(2);
        assertThat(memberRepo.findByGroupId("g1")).hasSize(3);
        assertThat(memberRepo.searchMembers("ali", "g1", 10, 0)).extracting(GroupMember::getUserId)
                .containsExactly("u2");

        // 白名单字段更新 + 角色枚举转换 + 非白名单拒绝。
        memberRepo.updateFields("g1", "u2", Map.of(
                "nickname", "AliceUpdated",
                "roleLevel", GroupMemberRoleEnum.ADMIN));
        assertThat(memberRepo.findByGroupAndUser("g1", "u2")).get().satisfies(m -> {
            assertThat(m.getNickname()).isEqualTo("AliceUpdated");
            assertThat(m.getRoleLevel()).isEqualTo(GroupMemberRoleEnum.ADMIN);
        });
        memberRepo.updateRoleLevel("g1", "u2", GroupMemberRoleEnum.MEMBER.getCode());
        assertThat(memberRepo.findByGroupAndUser("g1", "u2")).get()
                .extracting(GroupMember::getRoleLevel).isEqualTo(GroupMemberRoleEnum.MEMBER);
        assertThatThrownBy(() -> memberRepo.updateFields("g1", "u2", Map.of("badCol", "x")))
                .isInstanceOf(IllegalArgumentException.class);

        // 事务回滚原子性：异常抛出后成员与新 epoch 均不可见。
        assertThatThrownBy(() -> tx.execute(() -> {
            memberRepo.saveAll(List.of(member("g1", "u4", "Ghost", GroupMemberRoleEnum.MEMBER, 4_000L)));
            epochRepo.openAll(List.of(epoch("e4", "g1", "u4", 2L, Long.MAX_VALUE)));
            throw new IllegalStateException("force rollback");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(memberRepo.existsByGroupAndUser("g1", "u4")).isFalse();

        // epoch 关闭 + 再入群 + 版本快照三元 keyset 分页。
        epochRepo.closeAll("g1", List.of("u2"), 2L);
        epochRepo.openAll(List.of(epoch("e2_rejoin", "g1", "u2", 3L, Long.MAX_VALUE)));

        // 快照版本 1：u1, u2(e2), u3 全部活跃；limit=2 应返回 limit+1=3 条供判断 hasMore。
        List<GroupMemberEpoch> v1Page = epochRepo.findPage("g1", 1L, Long.MIN_VALUE, "", "", 2);
        assertThat(v1Page).extracting(GroupMemberEpoch::getEpochId).containsExactly("e1", "e2", "e3");

        // 快照版本 2：u2 已退群（leftVersionExclusive=2 不含 2），仅 u1 和 u3 可见。
        List<GroupMemberEpoch> v2Page = epochRepo.findPage("g1", 2L, Long.MIN_VALUE, "", "", 10);
        assertThat(v2Page).extracting(GroupMemberEpoch::getEpochId).containsExactly("e1", "e3");

        // 快照版本 3：u2 重新入群（e2_rejoin），三元 keyset 游标续翻。
        List<GroupMemberEpoch> v3First = epochRepo.findPage("g1", 3L, Long.MIN_VALUE, "", "", 2);
        assertThat(v3First).extracting(GroupMemberEpoch::getEpochId).containsExactly("e1", "e3", "e2_rejoin");
        GroupMemberEpoch cursor = v3First.get(1);
        List<GroupMemberEpoch> v3Next = epochRepo.findPage(
                "g1", 3L, cursor.getJoinedVersion(), cursor.getUserId(), cursor.getEpochId(), 2);
        assertThat(v3Next).extracting(GroupMemberEpoch::getEpochId).containsExactly("e2_rejoin");

        memberRepo.remove("g1", "u2");
        assertThat(memberRepo.countByGroupId("g1")).isEqualTo(2L);
        memberRepo.removeAll("g1", List.of("u1", "u3"));
        assertThat(memberRepo.countByGroupId("g1")).isZero();
    }

    @Test
    void userConversationAndDeliveryPreferenceRepositoriesShouldSupportLifecycleAndPreferences() {
        UserConversationRepository convRepo = new JdbcUserConversationRepository(dsl());
        ConversationDeliveryPreferenceRepository prefRepo =
                new JdbcConversationDeliveryPreferenceRepository(dsl());

        UserConversation c1 = conversation("u1", "s:u1:u2", 1, "u2", ReceiveOption.RECEIVE.getCode(), 1_000L);
        UserConversation c2 = conversation("u1", "g:g1", 2, "g1", ReceiveOption.DO_NOT_DISTURB.getCode(), 2_000L);
        convRepo.createIfAbsent(c1);
        convRepo.saveAll(List.of(c2));

        // 再次 createIfAbsent 不覆盖已有记录。
        convRepo.updateFields("u1", "s:u1:u2", Map.of("pinned", true, "unreadCount", 5));
        convRepo.createIfAbsent(conversation("u1", "s:u1:u2", 1, "u2", ReceiveOption.BLOCK.getCode(), 9_999L));
        assertThat(convRepo.findOne("u1", "s:u1:u2")).satisfies(c -> {
            assertThat(c.isPinned()).isTrue();
            assertThat(c.getUnreadCount()).isEqualTo(5);
            assertThat(c.getReceiveOpt()).isEqualTo(ReceiveOption.RECEIVE.getCode());
        });

        convRepo.updateBatchFields(List.of("u1", "u2"), "g:g1", Map.of("receiveOpt", ReceiveOption.DO_NOT_DISTURB.getCode()));
        assertThat(convRepo.findOne("u1", "g:g1").getReceiveOpt()).isEqualTo(ReceiveOption.DO_NOT_DISTURB.getCode());
        assertThat(convRepo.findAll("u1")).hasSize(2);
        assertThat(convRepo.findConversationIds("u1")).containsExactlyInAnyOrder("s:u1:u2", "g:g1");
        assertThat(convRepo.findByIds("u1", List.of("s:u1:u2", "missing"))).hasSize(1);
        assertThat(convRepo.findExistingOwnerUserIds(List.of("u1", "u9"), "g:g1")).containsExactly("u1");
        assertThat(convRepo.findNotNotifyConversationIds("u1")).containsExactly("g:g1");
        assertThat(convRepo.findPinnedConversationIds("u1")).containsExactly("s:u1:u2");

        // 批量归零未读计数。
        convRepo.resetUnreadCountBatch(List.of(new UserConversationRepository.ConversationKey("u1", "s:u1:u2")));
        assertThat(convRepo.findOne("u1", "s:u1:u2").getUnreadCount()).isZero();

        // 投递偏好读模型：非默认写入，RECEIVE 自动删除冗余行。
        prefRepo.setReceiveOptions(List.of("u1", "u2"), "g:g1", ReceiveOption.BLOCK.getCode());
        prefRepo.setReceiveOptions(List.of("u3"), "g:g1", ReceiveOption.DO_NOT_DISTURB.getCode());
        assertThat(prefRepo.findBlockedOwnerUserIds("g:g1")).containsExactlyInAnyOrder("u1", "u2");

        prefRepo.setReceiveOptions(List.of("u1"), "g:g1", ReceiveOption.RECEIVE.getCode());
        assertThat(prefRepo.findBlockedOwnerUserIds("g:g1")).containsExactly("u2");
        prefRepo.remove("u2", "g:g1");
        assertThat(prefRepo.findBlockedOwnerUserIds("g:g1")).isEmpty();

        convRepo.delete("u1", "g:g1");
        assertThat(convRepo.findOne("u1", "g:g1")).isNull();
    }

    @Test
    void userConversationConditionalInsertShouldReportExactCreatedKeysUnderConcurrency() throws Exception {
        UserConversationRepository convRepo = new JdbcUserConversationRepository(dsl());
        UserConversationSyncPointRepository syncRepo =
                new JdbcUserConversationSyncPointRepository(dsl(), transactionTemplate());
        ConversationVersionLogRepository versionRepo =
                new JdbcConversationVersionLogRepository(dsl(), transactionTemplate());

        UserConversation initial = conversation("u1", "s:u1:u2", 1, "u2", ReceiveOption.RECEIVE.getCode(), 1_000L);
        initial.setPinned(true);
        initial.setAttachedInfo("{\"draft\":\"hello\"}");
        assertThat(convRepo.createIfAbsent(initial)).isTrue();
        assertThat(convRepo.createIfAbsent(
                conversation("u1", "s:u1:u2", 1, "u2", ReceiveOption.BLOCK.getCode(), 2_000L))).isFalse();
        assertThat(convRepo.findOne("u1", "s:u1:u2")).satisfies(saved -> {
            assertThat(saved.isPinned()).isTrue();
            assertThat(saved.getAttachedInfo()).isEqualTo("{\"draft\":\"hello\"}");
            assertThat(saved.getReceiveOpt()).isEqualTo(ReceiveOption.RECEIVE.getCode());
        });

        List<UserConversationRepository.ConversationKey> batchInserted = convRepo.createIfAbsentBatch(List.of(
                conversation("u1", "s:u1:u2", 1, "u2", ReceiveOption.BLOCK.getCode(), 3_000L),
                conversation("u2", "s:u1:u2", 1, "u1", ReceiveOption.RECEIVE.getCode(), 3_000L),
                conversation("u3", "g:crew", 2, "crew", ReceiveOption.RECEIVE.getCode(), 3_000L)));
        assertThat(batchInserted).containsExactlyInAnyOrder(
                new UserConversationRepository.ConversationKey("u2", "s:u1:u2"),
                new UserConversationRepository.ConversationKey("u3", "g:crew"));

        Set<UserConversationRepository.ConversationKey> existingKeys = convRepo.findExistingKeys(List.of(
                new UserConversationRepository.ConversationKey("u1", "s:u1:u2"),
                new UserConversationRepository.ConversationKey("u2", "s:u1:u2"),
                new UserConversationRepository.ConversationKey("u9", "s:u1:u9")));
        assertThat(existingKeys).containsExactlyInAnyOrder(
                new UserConversationRepository.ConversationKey("u1", "s:u1:u2"),
                new UserConversationRepository.ConversationKey("u2", "s:u1:u2"));

        syncRepo.updateMaxSeq("u1", "s:u1:u2", 15L);
        syncRepo.updateMinSeq("u2", "s:u1:u2", 8L);
        syncRepo.updateDeletedSeq("u2", "s:u1:u2", 12L);
        syncRepo.updateDeletedSeq("u2", "s:u1:u2", 9L);
        syncRepo.updateMaxSeq("u2", "s:u1:u2", 20L);
        assertThat(syncRepo.getDeletedSeq("u2", "s:u1:u2")).isEqualTo(12L);
        assertThat(syncRepo.getMaxSeq("u2", "s:u1:u2")).isEqualTo(20L);
        assertThat(syncRepo.findByKeys(List.of(
                new UserConversationRepository.ConversationKey("u1", "s:u1:u2"),
                new UserConversationRepository.ConversationKey("u2", "s:u1:u2"),
                new UserConversationRepository.ConversationKey("u9", "s:u1:u9"))))
                .hasSize(2);

        // 同批同用户新增多条会话时，版本日志应连续单调递增。
        versionRepo.appendBatch(List.of(
                new ConversationVersionLogRepository.VersionLogEntry("u_batch", "s:u_batch:u1", ConversationVersionOperation.INSERT),
                new ConversationVersionLogRepository.VersionLogEntry("u_batch", "s:u_batch:u2", ConversationVersionOperation.INSERT),
                new ConversationVersionLogRepository.VersionLogEntry("u_other", "s:u_other:u1", ConversationVersionOperation.INSERT)));
        String batchVersionId = versionRepo.findAnchor("u_batch").orElseThrow().versionId();
        assertThat(versionRepo.findAfter("u_batch", batchVersionId, 0L, 10))
                .extracting(ConversationVersionLog::getVersion)
                .containsExactly(1L, 2L);
        assertThat(versionRepo.findAnchor("u_other")).get()
                .extracting(ConversationVersionLogRepository.ConversationVersionAnchor::version)
                .isEqualTo(1L);

        // 多线程并发竞争插入同一组主键，恰好有且仅有一次返回 true / 出现在 insertedKeys 中。
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Callable<Integer>> singleTasks = new ArrayList<>();
            for (int t = 0; t < 8; t++) {
                singleTasks.add(() -> convRepo.createIfAbsent(
                        conversation("race_u", "s:race_u:peer", 1, "peer", ReceiveOption.RECEIVE.getCode(), 5_000L))
                        ? 1 : 0);
            }
            int singleCreated = 0;
            for (Future<Integer> future : pool.invokeAll(singleTasks)) {
                singleCreated += future.get();
            }
            assertThat(singleCreated).isEqualTo(1);

            List<Callable<List<UserConversationRepository.ConversationKey>>> batchTasks = new ArrayList<>();
            for (int t = 0; t < 8; t++) {
                batchTasks.add(() -> convRepo.createIfAbsentBatch(List.of(
                        conversation("m1", "g:race_group", 2, "race_group", ReceiveOption.RECEIVE.getCode(), 6_000L),
                        conversation("m2", "g:race_group", 2, "race_group", ReceiveOption.RECEIVE.getCode(), 6_000L),
                        conversation("m3", "g:race_group", 2, "race_group", ReceiveOption.RECEIVE.getCode(), 6_000L))));
            }
            List<UserConversationRepository.ConversationKey> allInserted = new ArrayList<>();
            for (Future<List<UserConversationRepository.ConversationKey>> future : pool.invokeAll(batchTasks)) {
                allInserted.addAll(future.get());
            }
            assertThat(allInserted).containsExactlyInAnyOrder(
                    new UserConversationRepository.ConversationKey("m1", "g:race_group"),
                    new UserConversationRepository.ConversationKey("m2", "g:race_group"),
                    new UserConversationRepository.ConversationKey("m3", "g:race_group"));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void syncPointAndDeviceDeliveryShouldEnforceMonotonicMaxUnderConcurrency() throws Exception {
        UserConversationSyncPointRepository syncRepo =
                new JdbcUserConversationSyncPointRepository(dsl(), transactionTemplate());
        DeviceConversationDeliveryRepository deviceRepo =
                new JdbcDeviceConversationDeliveryRepository(dsl(), transactionTemplate());

        // 乱序批写应保留每条主键最大值且永不回退。
        syncRepo.updateMaxSeqBatch(List.of(
                new UserConversationSyncPointRepository.MaxSeqUpdate("u1", "s:u1:u2", 10L),
                new UserConversationSyncPointRepository.MaxSeqUpdate("u1", "s:u1:u2", 5L),
                new UserConversationSyncPointRepository.MaxSeqUpdate("u1", "s:u1:u2", 25L),
                new UserConversationSyncPointRepository.MaxSeqUpdate("u1", "g:g1", 7L)
        ));
        syncRepo.updateReadSeqBatch(List.of(
                new UserConversationSyncPointRepository.ReadSeqUpdate("u1", "s:u1:u2", 12L),
                new UserConversationSyncPointRepository.ReadSeqUpdate("u1", "s:u1:u2", 8L)
        ));
        syncRepo.updateMinSeq("u1", "s:u1:u2", 3L);
        assertThat(syncRepo.getMinSeq("u1", "s:u1:u2")).isEqualTo(3L);
        syncRepo.updateMinSeq("u1", "s:u1:u2", 5L);

        assertThat(syncRepo.getMaxSeq("u1", "s:u1:u2")).isEqualTo(25L);
        assertThat(syncRepo.getReadSeq("u1", "s:u1:u2")).isEqualTo(12L);
        assertThat(syncRepo.getMinSeq("u1", "s:u1:u2")).isEqualTo(5L);
        assertThat(syncRepo.getReadSeqMap("u1", List.of("s:u1:u2", "g:g1", "missing")))
                .containsEntry("s:u1:u2", 12L)
                .containsEntry("g:g1", 0L)
                .containsEntry("missing", 0L);
        assertThat(syncRepo.findByIds("u1", List.of("s:u1:u2", "missing"))).hasSize(1);
        assertThat(syncRepo.findByUserId("u1")).hasSize(2);

        // 并发竞态写入同一同步位点与设备送达水位，验证不抛唯一键异常且收敛至最大值。
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Callable<Void>> tasks = new ArrayList<>();
            for (int t = 1; t <= 4; t++) {
                final int worker = t;
                tasks.add(() -> {
                    for (int i = 1; i <= 15; i++) {
                        long seq = worker * 100L + i;
                        syncRepo.updateMaxSeq("u_race", "s:race", seq);
                        syncRepo.updateReadSeq("u_race", "s:race", seq - 10L);
                        deviceRepo.updateDeliveredSeqBatch(List.of(
                                new DeviceConversationDeliveryRepository.DeliveredSeqUpdate(
                                        "u_race", "dev-1", "s:race", seq),
                                new DeviceConversationDeliveryRepository.DeliveredSeqUpdate(
                                        "u_race", "dev-1", "s:race", seq - 5L)
                        ));
                    }
                    return null;
                });
            }
            for (Future<Void> future : pool.invokeAll(tasks)) {
                future.get();
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(syncRepo.getMaxSeq("u_race", "s:race")).isEqualTo(415L);
        assertThat(syncRepo.getReadSeq("u_race", "s:race")).isEqualTo(405L);
        Long deliveredSeq = dsl().select(IM_DEVICE_CONVERSATION_DELIVERY.DELIVERED_SEQ)
                .from(IM_DEVICE_CONVERSATION_DELIVERY)
                .where(IM_DEVICE_CONVERSATION_DELIVERY.USER_ID.eq("u_race"))
                .and(IM_DEVICE_CONVERSATION_DELIVERY.DEVICE_ID.eq("dev-1"))
                .and(IM_DEVICE_CONVERSATION_DELIVERY.CONVERSATION_ID.eq("s:race"))
                .fetchOne(IM_DEVICE_CONVERSATION_DELIVERY.DELIVERED_SEQ);
        assertThat(deliveredSeq).isEqualTo(415L);
    }

    @Test
    void findMaxDeliveredSeqByUserConversationsShouldAggregateDevicesAndIsolateUsersAndConversations() {
        DeviceConversationDeliveryRepository deviceRepo =
                new JdbcDeviceConversationDeliveryRepository(dsl(), transactionTemplate());

        deviceRepo.updateDeliveredSeqBatch(List.of(
                // 对端 u2 在单聊 s:u1:u2 多设备送达：ios=15, android=9 -> 聚合 15
                new DeviceConversationDeliveryRepository.DeliveredSeqUpdate("u2", "ios", "s:u1:u2", 15L),
                new DeviceConversationDeliveryRepository.DeliveredSeqUpdate("u2", "android", "s:u1:u2", 9L),
                // 同一会话中本端 u1 的送达水位更高（99），查询对端 u2 时必须严格按 userId 隔离不能混入
                new DeviceConversationDeliveryRepository.DeliveredSeqUpdate("u1", "ios", "s:u1:u2", 99L),
                // 对端 u2 在另一会话 s:u2:u9 的送达水位（88），不得串入 s:u1:u2
                new DeviceConversationDeliveryRepository.DeliveredSeqUpdate("u2", "ios", "s:u2:u9", 88L),
                // 另一对端 u3 在 s:u1:u3 的单设备送达水位（7）
                new DeviceConversationDeliveryRepository.DeliveredSeqUpdate("u3", "web", "s:u1:u3", 7L)));

        assertThat(deviceRepo.findDeliveredSeq("u2", "ios", "s:u1:u2")).isEqualTo(15L);
        assertThat(deviceRepo.findDeliveredSeq("u2", "android", "s:u1:u2")).isEqualTo(9L);
        assertThat(deviceRepo.findDeliveredSeq("u2", "web", "s:u1:u2")).isZero();

        List<DeviceConversationDeliveryRepository.UserConversationQuery> queries = new ArrayList<>();
        queries.add(new DeviceConversationDeliveryRepository.UserConversationQuery("u2", "s:u1:u2"));
        queries.add(new DeviceConversationDeliveryRepository.UserConversationQuery("u2", "s:u1:u2"));
        queries.add(new DeviceConversationDeliveryRepository.UserConversationQuery("u3", "s:u1:u3"));
        queries.add(new DeviceConversationDeliveryRepository.UserConversationQuery("u4", "s:u1:u4"));
        queries.add(new DeviceConversationDeliveryRepository.UserConversationQuery(" ", "s:u1:u5"));
        queries.add(new DeviceConversationDeliveryRepository.UserConversationQuery("u5", ""));
        queries.add(null);

        Map<String, Long> maxDelivered = deviceRepo.findMaxDeliveredSeqByUserConversations(queries);
        assertThat(maxDelivered)
                .containsOnly(
                        Map.entry("s:u1:u2", 15L),
                        Map.entry("s:u1:u3", 7L))
                .doesNotContainKey("s:u1:u4")
                .doesNotContainKey("s:u2:u9");

        assertThat(deviceRepo.findMaxDeliveredSeqByUserConversations(List.of())).isEmpty();
        assertThat(deviceRepo.findMaxDeliveredSeqByUserConversations(null)).isEmpty();
    }

    @Test
    void groupFanoutJobStoreShouldEnforceLeaseGenerationFencingAndCleanup() {
        JdbcGroupFanoutJobStore store = new JdbcGroupFanoutJobStore(
                dsl(), transactionTemplate(), 604_800L);

        // 首次领取成功，generation = 1。
        GroupFanoutJobStore.Claim c1 = store.claim("job-1", 10L, "owner-A", 1_000L, 5_000L);
        assertThat(c1.status()).isEqualTo(GroupFanoutJobStore.ClaimStatus.ACQUIRED);
        assertThat(c1.generation()).isEqualTo(1L);
        assertThat(c1.membershipVersion()).isEqualTo(10L);

        // 租约未过期时其他 owner 领取返回 BUSY。
        GroupFanoutJobStore.Claim busy = store.claim("job-1", 10L, "owner-B", 2_000L, 5_000L);
        assertThat(busy.status()).isEqualTo(GroupFanoutJobStore.ClaimStatus.BUSY);

        // checkpoint 仅接受匹配 owner + generation。
        assertThat(store.checkpoint("job-1", "owner-A", 1L, 1L, "u2", "e2", 8_000L)).isTrue();
        assertThat(store.checkpoint("job-1", "owner-A", 99L, 1L, "u3", "e3", 9_000L)).isFalse();

        // 租约过期后 owner-B 接管，generation 递增为 2，且继承上次 checkpoint 游标。
        GroupFanoutJobStore.Claim takeover = store.claim("job-1", 10L, "owner-B", 9_000L, 5_000L);
        assertThat(takeover.status()).isEqualTo(GroupFanoutJobStore.ClaimStatus.ACQUIRED);
        assertThat(takeover.generation()).isEqualTo(2L);
        assertThat(takeover.userId()).isEqualTo("u2");
        assertThat(takeover.epochId()).isEqualTo("e2");

        // 旧 owner-A 无法 complete 或 release。
        assertThat(store.complete("job-1", "owner-A", 1L, 10_000L)).isFalse();
        store.release("job-1", "owner-A", 1L);

        // 新 owner-B release 后可被 owner-C 立即领取。
        store.release("job-1", "owner-B", 2L);
        GroupFanoutJobStore.Claim c3 = store.claim("job-1", 10L, "owner-C", 9_500L, 5_000L);
        assertThat(c3.status()).isEqualTo(GroupFanoutJobStore.ClaimStatus.ACQUIRED);
        assertThat(c3.generation()).isEqualTo(3L);

        // 完成后返回 COMPLETED，且过期清理按 expire_at 生效。
        assertThat(store.complete("job-1", "owner-C", 3L, 10_000L)).isTrue();
        GroupFanoutJobStore.Claim done = store.claim("job-1", 10L, "owner-D", 11_000L, 5_000L);
        assertThat(done.status()).isEqualTo(GroupFanoutJobStore.ClaimStatus.COMPLETED);

        assertThat(store.deleteExpiredCompleted(10_000L + 1_000L)).isZero();
        assertThat(store.deleteExpiredCompleted(10_000L + 604_800_000L + 1L)).isEqualTo(1);
    }

    @Test
    void conversationVersionLogShouldSupportIdempotentAppendAnchorAndRetentionCleanup() {
        JdbcConversationVersionLogRepository repo =
                new JdbcConversationVersionLogRepository(dsl(), transactionTemplate());

        ConversationVersionLog v1 = repo.append("u1", "s:u1:u2", ConversationVersionOperation.INSERT);
        ConversationVersionLog v2 = repo.appendIdempotent(
                "u1", "g:g1", ConversationVersionOperation.UPDATE, "idem-1");
        ConversationVersionLog v2Dup = repo.appendIdempotent(
                "u1", "g:g1", ConversationVersionOperation.UPDATE, "idem-1");
        ConversationVersionLog v3 = repo.append("u1", "g:g1", ConversationVersionOperation.DELETE);

        assertThat(v1.getVersion()).isEqualTo(1L);
        assertThat(v2.getVersion()).isEqualTo(2L);
        assertThat(v2Dup.getVersion()).isEqualTo(2L);
        assertThat(v2Dup.getVersionId()).isEqualTo(v1.getVersionId());
        assertThat(v3.getVersion()).isEqualTo(3L);

        Optional<ConversationVersionLogRepository.ConversationVersionAnchor> anchor = repo.findAnchor("u1");
        assertThat(anchor).isPresent();
        assertThat(anchor.get().version()).isEqualTo(3L);
        assertThat(anchor.get().versionId()).isEqualTo(v1.getVersionId());

        assertThat(repo.findLatest("u1")).get().extracting(ConversationVersionLog::getVersion).isEqualTo(3L);
        assertThat(repo.findEarliest("u1", v1.getVersionId())).get()
                .extracting(ConversationVersionLog::getVersion).isEqualTo(1L);
        assertThat(repo.findAfter("u1", v1.getVersionId(), 1L, 10))
                .extracting(ConversationVersionLog::getVersion)
                .containsExactly(2L, 3L);

        // 删除旧日志后，游标锚点仍保留且不回退。
        int deleted = repo.deleteLogsCreatedBefore(System.currentTimeMillis() + 10_000L);
        assertThat(deleted).isEqualTo(3);
        assertThat(repo.findLatest("u1")).isEmpty();
        assertThat(repo.findAnchor("u1")).get().extracting(
                ConversationVersionLogRepository.ConversationVersionAnchor::version).isEqualTo(3L);

        ConversationVersionLog v4 = repo.append("u1", "s:u1:u3", ConversationVersionOperation.INSERT);
        assertThat(v4.getVersion()).isEqualTo(4L);
    }

    @Test
    void conversationControlEventShouldSupportPartitioningShardClaimDeliveryAndCleaner() {
        JdbcConversationControlEventRepository repo =
                new JdbcConversationControlEventRepository(dsl(), transactionTemplate(), 4);
        JdbcGroupFanoutJobStore fanoutStore =
                new JdbcGroupFanoutJobStore(dsl(), transactionTemplate(), 604_800L);
        JdbcConversationVersionLogRepository versionRepo =
                new JdbcConversationVersionLogRepository(dsl(), transactionTemplate());
        JdbcStorageRetentionCleaner cleaner =
                new JdbcStorageRetentionCleaner(fanoutStore, versionRepo, repo);

        long now = System.currentTimeMillis();
        long future = now + 600_000L;

        // 1. appendPartitioned 自动按 64 分片拆分并支持幂等重入。
        ConversationControlEvent multiTarget = controlEvent(
                "evt-part", "g:g1", List.of("u1", "u2", "u3", "u4", "u5"), future);
        List<ConversationControlEvent> firstParts = repo.appendPartitioned(multiTarget);
        List<ConversationControlEvent> secondParts = repo.appendPartitioned(multiTarget);
        assertThat(firstParts).isNotEmpty();
        assertThat(secondParts).hasSize(firstParts.size());
        assertThat(secondParts).extracting(ConversationControlEvent::getEventId)
                .containsExactlyElementsOf(firstParts.stream().map(ConversationControlEvent::getEventId).toList());

        // 按目标用户游标增量拉取，且游标严格递增。
        List<ConversationControlEvent> u1Events = repo.findAfter("u1", 0L, 10);
        assertThat(u1Events).hasSize(1);
        assertThat(u1Events.get(0).getCursor()).isPositive();
        assertThat(repo.findAfter("u1", u1Events.get(0).getCursor(), 10)).isEmpty();

        // 2. appendBatch + markDeliveredDirectlyBatch 快路径确认。
        ConversationControlEvent single1 = controlEvent("evt-b1", "s:u1:u2", List.of("u1"), future);
        ConversationControlEvent single2 = controlEvent("evt-b2", "s:u1:u2", List.of("u1"), future);
        List<ConversationControlEvent> batchSaved = repo.appendBatch(List.of(single1, single2));
        assertThat(batchSaved).hasSize(2);
        assertThat(batchSaved.get(1).getCursor()).isGreaterThan(batchSaved.get(0).getCursor());

        long directCount = repo.markDeliveredDirectlyBatch(List.of("evt-b1", "evt-b2"));
        assertThat(directCount).isEqualTo(2L);
        // 再次确认应返回 0，防止重复确认。
        assertThat(repo.markDeliveredDirectly("evt-b1")).isFalse();

        // 3. 分片桶扫描 + claim 租约竞争 + markDelivered token 校验。
        List<ConversationControlEvent> claimable = repo.findClaimableInShardRange(0, repo.cursorShardCount(), 50);
        assertThat(claimable).isNotEmpty();
        Set<String> claimableIds = new HashSet<>(claimable.stream().map(ConversationControlEvent::getEventId).toList());
        assertThat(claimableIds).doesNotContain("evt-b1", "evt-b2");

        String targetEventId = firstParts.get(0).getEventId();
        Optional<ConversationControlEvent> claimed = repo.claim(targetEventId, 60_000L);
        assertThat(claimed).isPresent();
        assertThat(claimed.get().getDeliveryState()).isEqualTo(ControlEventDeliveryStateEnum.CLAIMED);
        assertThat(claimed.get().getClaimToken()).isNotBlank();

        // 租约内不可被重复 claim，错误 token 无法 markDelivered，正确 token 可确认。
        assertThat(repo.claim(targetEventId, 60_000L)).isEmpty();
        assertThat(repo.markDelivered(targetEventId, "wrong-token")).isFalse();
        assertThat(repo.markDelivered(targetEventId, claimed.get().getClaimToken())).isTrue();
        assertThat(repo.markDelivered(targetEventId, claimed.get().getClaimToken())).isFalse();

        // 4. 过期清理器一次性清理过期控制事件（含子表目标行）。
        ConversationControlEvent shortLived = controlEvent("evt-short", "s:u1:u2", List.of("u1"), now + 5_000L);
        assertThat(repo.append(shortLived)).isNotNull();
        JdbcStorageRetentionCleaner.CleanupSummary summary = cleaner.cleanOnce(now + 10_000L, 60_000L);
        assertThat(summary.deletedControlEvents()).isEqualTo(1);
    }

    @Test
    void controlEventBatchDeliveryShouldLockInDeterministicOrderUnderContention() throws Exception {
        JdbcConversationControlEventRepository repo =
                new JdbcConversationControlEventRepository(dsl(), transactionTemplate(), 16);
        long future = System.currentTimeMillis() + 600_000L;

        // 1. 多 token 乱序 markDeliveredBatch 仅确认 token 匹配项，忽略陈旧 token 且不漏掉有效项。
        List<ConversationControlEvent> batchA = repo.appendBatch(List.of(
                controlEvent("evt-mt-c", "s:u1:u2", List.of("u1"), future),
                controlEvent("evt-mt-a", "s:u1:u2", List.of("u1"), future)));
        List<ConversationControlEvent> batchB = repo.appendBatch(List.of(
                controlEvent("evt-mt-d", "s:u1:u2", List.of("u1"), future),
                controlEvent("evt-mt-b", "s:u1:u2", List.of("u1"), future)));
        List<ConversationControlEvent> claimedA = repo.claimBatch(batchA, 60_000L);
        List<ConversationControlEvent> claimedB = repo.claimBatch(batchB, 60_000L);
        assertThat(claimedA).hasSize(2);
        assertThat(claimedB).hasSize(2);

        ConversationControlEvent staleCopy = new ConversationControlEvent();
        staleCopy.setEventId(claimedA.get(0).getEventId());
        staleCopy.setClaimToken("stale-token");
        long marked = repo.markDeliveredBatch(List.of(
                claimedB.get(1), staleCopy, claimedA.get(0), claimedB.get(0), claimedA.get(1)));
        assertThat(marked).isEqualTo(4L);
        assertThat(repo.markDeliveredBatch(claimedA)).isZero();

        // 2. 并发反序争用 claimBatch 与 markDeliveredDirectlyBatch，同一批事件只能被其一推进至终态且零死锁。
        List<ConversationControlEvent> raceEvents = new ArrayList<>();
        List<String> reverseIds = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            String id = String.format("evt-race-%02d", i);
            raceEvents.add(controlEvent(id, "s:u1:u2", List.of("u1"), future));
        }
        List<ConversationControlEvent> saved = repo.appendBatch(raceEvents);
        for (int i = saved.size() - 1; i >= 0; i--) {
            reverseIds.add(saved.get(i).getEventId());
        }

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<List<ConversationControlEvent>> claimFuture = pool.submit(() -> repo.claimBatch(saved, 60_000L));
            Future<Long> directFuture = pool.submit(() -> repo.markDeliveredDirectlyBatch(reverseIds));
            List<ConversationControlEvent> wonClaim = claimFuture.get();
            long wonDirect = directFuture.get();
            long markedAfterClaim = repo.markDeliveredBatch(wonClaim);
            assertThat(wonClaim).hasSize((int) markedAfterClaim);
            assertThat(wonDirect + markedAfterClaim).isEqualTo(40L);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void syncPointLockFindMissingAndFullTransactionDeadlockRetryContract() throws Exception {
        UserConversationRepository convRepo = new JdbcUserConversationRepository(dsl());
        UserConversationSyncPointRepository syncRepo =
                new JdbcUserConversationSyncPointRepository(dsl(), transactionTemplate());
        ConversationVersionLogRepository versionRepo =
                new JdbcConversationVersionLogRepository(dsl(), transactionTemplate());
        PersistenceTransactionExecutor tx = new JdbcPersistenceTransactionExecutor(transactionTemplate());

        // 1. deleted_seq 单调且不被 max_seq/read_seq/min_seq 覆盖；原始修复页保留有视图项和删除项。
        convRepo.createIfAbsent(conversation("u_heal", "s:u_heal:present", 1, "present", ReceiveOption.RECEIVE.getCode(), 1_000L));
        syncRepo.updateMaxSeq("u_heal", "s:u_heal:present", 50L);
        syncRepo.updateMaxSeq("u_heal", "s:u_heal:missing_active", 102L);
        syncRepo.updateDeletedSeq("u_heal", "s:u_heal:missing_active", 101L);
        syncRepo.updateMaxSeq("u_heal", "s:u_heal:missing_deleted", 80L);
        syncRepo.updateDeletedSeq("u_heal", "s:u_heal:missing_deleted", 80L);
        syncRepo.updateMinSeq("u_heal", "s:u_heal:missing_active", 10L);
        syncRepo.updateReadSeq("u_heal", "s:u_heal:missing_active", 90L);

        assertThat(syncRepo.getDeletedSeq("u_heal", "s:u_heal:missing_active")).isEqualTo(101L);
        List<UserConversationSyncPoint> candidates = syncRepo.findViewRepairPage("u_heal", null, 10);
        assertThat(candidates)
                .extracting(UserConversationSyncPoint::getConversationId)
                .containsExactly("s:u_heal:missing_active", "s:u_heal:missing_deleted", "s:u_heal:present");

        // 2. lockByKeys 在事务内自动初始化缺失同步位点并按升序锁定。
        tx.execute(() -> {
            List<UserConversationSyncPoint> locked = syncRepo.lockByKeys(List.of(
                    new UserConversationRepository.ConversationKey("u_lock_z", "s:u_lock_a:u_lock_z"),
                    new UserConversationRepository.ConversationKey("u_lock_a", "s:u_lock_a:u_lock_z")));
            assertThat(locked)
                    .extracting(UserConversationSyncPoint::getUserId)
                    .containsExactly("u_lock_a", "u_lock_z");
        });

        // 3. 顶层死锁（PG 40P01 / MySQL 1213）整事务重跑恢复，嵌套事务中严禁在 rollback-only 事务内局部重试。
        AtomicInteger topAttempts = new AtomicInteger();
        tx.execute(() -> {
            convRepo.createIfAbsent(conversation("u_retry", "s:u_retry:p1", 1, "p1", ReceiveOption.RECEIVE.getCode(), 1_000L));
            if (topAttempts.incrementAndGet() == 1) {
                throw new DeadlockLoserDataAccessException(
                        "simulated deadlock", new SQLException("deadlock detected", "40P01", 1213));
            }
        });
        assertThat(topAttempts.get()).isEqualTo(2);
        assertThat(convRepo.findOne("u_retry", "s:u_retry:p1")).isNotNull();

        AtomicInteger nestedAttempts = new AtomicInteger();
        assertThatThrownBy(() -> tx.execute(() -> tx.execute(() -> {
            nestedAttempts.incrementAndGet();
            throw new DeadlockLoserDataAccessException(
                    "simulated nested deadlock", new SQLException("deadlock detected", "40P01", 1213));
        }))).isInstanceOf(DeadlockLoserDataAccessException.class);
        // 外层事务在捕获异常后整体重试（共 3 次，每次嵌套仅 1 次，不会在同一次嵌套事务内局部重跑导致 N*N）。
        assertThat(nestedAttempts.get()).isEqualTo(3);

        // 4. 并发反序增量（u1:2, u9:1 与 u1:1, u9:2）多线程提交，版本日志无缺口、无重复。
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Callable<Void>> tasks = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                final int idx = i;
                tasks.add(() -> {
                    if (idx % 2 == 0) {
                        versionRepo.appendBatch(List.of(
                                new ConversationVersionLogRepository.VersionLogEntry("conc_u1", "s:a:" + idx, ConversationVersionOperation.INSERT),
                                new ConversationVersionLogRepository.VersionLogEntry("conc_u1", "s:b:" + idx, ConversationVersionOperation.INSERT),
                                new ConversationVersionLogRepository.VersionLogEntry("conc_u9", "s:c:" + idx, ConversationVersionOperation.INSERT)));
                    } else {
                        versionRepo.appendBatch(List.of(
                                new ConversationVersionLogRepository.VersionLogEntry("conc_u9", "s:d:" + idx, ConversationVersionOperation.INSERT),
                                new ConversationVersionLogRepository.VersionLogEntry("conc_u9", "s:e:" + idx, ConversationVersionOperation.INSERT),
                                new ConversationVersionLogRepository.VersionLogEntry("conc_u1", "s:f:" + idx, ConversationVersionOperation.INSERT)));
                    }
                    return null;
                });
            }
            for (Future<Void> future : pool.invokeAll(tasks)) {
                future.get();
            }
        } finally {
            pool.shutdownNow();
        }
        String u1Vid = versionRepo.findAnchor("conc_u1").orElseThrow().versionId();
        String u9Vid = versionRepo.findAnchor("conc_u9").orElseThrow().versionId();
        assertThat(versionRepo.findAfter("conc_u1", u1Vid, 0L, 50))
                .extracting(ConversationVersionLog::getVersion)
                .containsExactly(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L);
        assertThat(versionRepo.findAfter("conc_u9", u9Vid, 0L, 50))
                .extracting(ConversationVersionLog::getVersion)
                .containsExactly(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L);
    }

    private static GroupMember member(
            String groupId,
            String userId,
            String nickname,
            GroupMemberRoleEnum role,
            long joinTime) {
        GroupMember m = new GroupMember();
        m.setGroupId(groupId);
        m.setUserId(userId);
        m.setNickname(nickname);
        m.setRoleLevel(role);
        m.setJoinTime(joinTime);
        return m;
    }

    private static GroupMemberEpoch epoch(
            String epochId,
            String groupId,
            String userId,
            long joinedVersion,
            long leftVersionExclusive) {
        GroupMemberEpoch e = new GroupMemberEpoch();
        e.setEpochId(epochId);
        e.setGroupId(groupId);
        e.setUserId(userId);
        e.setJoinedVersion(joinedVersion);
        e.setLeftVersionExclusive(leftVersionExclusive);
        return e;
    }

    private static UserConversation conversation(
            String ownerUserId,
            String conversationId,
            int chatType,
            String targetId,
            int receiveOpt,
            long createdAt) {
        UserConversation c = new UserConversation();
        c.setOwnerUserId(ownerUserId);
        c.setConversationId(conversationId);
        c.setChatType(chatType);
        c.setTargetId(targetId);
        c.setReceiveOpt(receiveOpt);
        c.setCreatedAt(createdAt);
        c.setUpdatedAt(createdAt);
        return c;
    }

    private static ConversationControlEvent controlEvent(
            String eventId,
            String conversationId,
            List<String> targetUserIds,
            long expiresAt) {
        ConversationControlEvent e = new ConversationControlEvent();
        e.setEventId(eventId);
        e.setConversationId(conversationId);
        e.setType(ControlEventTypeEnum.READ_ADVANCED);
        e.setTargetUserIds(targetUserIds);
        e.setPayload("{\"seq\":1}");
        e.setExpiresAt(expiresAt);
        return e;
    }
}
