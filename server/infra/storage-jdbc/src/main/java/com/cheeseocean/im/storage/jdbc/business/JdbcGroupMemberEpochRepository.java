package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.business.domain.GroupMemberEpoch;
import com.cheeseocean.im.common.core.business.repository.GroupMemberEpochRepository;
import com.cheeseocean.im.storage.jdbc.jooq.tables.records.ImGroupMemberEpochRecord;
import org.jooq.BatchBindStep;
import org.jooq.DSLContext;
import org.jooq.Query;
import org.jooq.impl.DSL;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

import static com.cheeseocean.im.storage.jdbc.jooq.Tables.IM_GROUP_MEMBER_EPOCH;

/**
 * {@link GroupMemberEpochRepository} 的 jOOQ 关系型共享实现。
 *
 * @author xxxcrel
 */
public class JdbcGroupMemberEpochRepository implements GroupMemberEpochRepository {

    private final DSLContext dsl;
    private final Query insertIgnoreTemplate;

    public JdbcGroupMemberEpochRepository(DSLContext dsl) {
        this.dsl = Objects.requireNonNull(dsl, "dsl");
        this.insertIgnoreTemplate = JooqSupport.insertIgnore(
                dsl,
                dsl.insertInto(
                                IM_GROUP_MEMBER_EPOCH,
                                IM_GROUP_MEMBER_EPOCH.EPOCH_ID,
                                IM_GROUP_MEMBER_EPOCH.GROUP_ID,
                                IM_GROUP_MEMBER_EPOCH.USER_ID,
                                IM_GROUP_MEMBER_EPOCH.JOINED_VERSION,
                                IM_GROUP_MEMBER_EPOCH.LEFT_VERSION_EXCLUSIVE)
                        .values((String) null, null, null, null, null),
                IM_GROUP_MEMBER_EPOCH.EPOCH_ID);
    }

    @Override
    public void saveBaseline(List<GroupMemberEpoch> epochs) {
        insertEpochs(epochs);
    }

    @Override
    public void openAll(List<GroupMemberEpoch> epochs) {
        insertEpochs(epochs);
    }

    private void insertEpochs(List<GroupMemberEpoch> epochs) {
        if (epochs == null || epochs.isEmpty()) {
            return;
        }
        List<GroupMemberEpoch> valid = new ArrayList<>(epochs.stream()
                .filter(e -> e != null && !JdbcSqlSupport.isBlank(e.getEpochId()))
                .toList());
        if (valid.isEmpty()) {
            return;
        }
        valid.sort(Comparator.comparing(GroupMemberEpoch::getEpochId));
        for (List<GroupMemberEpoch> chunk : JdbcSqlSupport.chunked(valid, JdbcSqlSupport.BATCH_WRITE_CHUNK_SIZE)) {
            BatchBindStep batch = dsl.batch(insertIgnoreTemplate);
            for (GroupMemberEpoch e : chunk) {
                batch.bind(
                        e.getEpochId(),
                        e.getGroupId(),
                        e.getUserId(),
                        e.getJoinedVersion(),
                        e.getLeftVersionExclusive());
            }
            batch.execute();
        }
    }

    @Override
    public void closeAll(String groupId, List<String> userIds, long leftVersionExclusive) {
        List<String> validUsers = JdbcSqlSupport.distinctNonBlank(userIds);
        if (JdbcSqlSupport.isBlank(groupId) || validUsers.isEmpty()) {
            return;
        }
        validUsers.sort(String::compareTo);
        for (List<String> chunk : JdbcSqlSupport.chunked(validUsers)) {
            dsl.update(IM_GROUP_MEMBER_EPOCH)
                    .set(IM_GROUP_MEMBER_EPOCH.LEFT_VERSION_EXCLUSIVE, leftVersionExclusive)
                    .where(IM_GROUP_MEMBER_EPOCH.GROUP_ID.eq(groupId))
                    .and(IM_GROUP_MEMBER_EPOCH.USER_ID.in(chunk))
                    .and(IM_GROUP_MEMBER_EPOCH.LEFT_VERSION_EXCLUSIVE.eq(Long.MAX_VALUE))
                    .execute();
        }
    }

    @Override
    public List<GroupMemberEpoch> findForUser(String userId, List<String> groupIds) {
        List<String> validGroups = JdbcSqlSupport.distinctNonBlank(groupIds);
        if (JdbcSqlSupport.isBlank(userId) || validGroups.isEmpty()) {
            return List.of();
        }
        List<GroupMemberEpoch> results = new ArrayList<>();
        for (List<String> chunk : JdbcSqlSupport.chunked(validGroups)) {
            results.addAll(dsl.selectFrom(IM_GROUP_MEMBER_EPOCH)
                    .where(IM_GROUP_MEMBER_EPOCH.USER_ID.eq(userId))
                    .and(IM_GROUP_MEMBER_EPOCH.GROUP_ID.in(chunk))
                    .fetch(JdbcGroupMemberEpochRepository::toDomain));
        }
        results.sort(Comparator.comparing(GroupMemberEpoch::getGroupId)
                .thenComparingLong(GroupMemberEpoch::getJoinedVersion));
        return results;
    }

    @Override
    public List<GroupMemberEpoch> findPage(
            String groupId,
            long snapshotVersion,
            long afterJoinedVersion,
            String afterUserId,
            String afterEpochId,
            int limit) {
        if (JdbcSqlSupport.isBlank(groupId)) {
            return List.of();
        }
        int pageLimit = Math.min(2_000, Math.max(1, limit));
        String userCursor = afterUserId == null ? "" : afterUserId;
        String epochCursor = afterEpochId == null ? "" : afterEpochId;
        // 元组游标比较直接命中 idx_im_group_epoch_snapshot 复合 B-Tree range seek。
        return dsl.selectFrom(IM_GROUP_MEMBER_EPOCH)
                .where(IM_GROUP_MEMBER_EPOCH.GROUP_ID.eq(groupId))
                .and(IM_GROUP_MEMBER_EPOCH.JOINED_VERSION.le(snapshotVersion))
                .and(IM_GROUP_MEMBER_EPOCH.LEFT_VERSION_EXCLUSIVE.gt(snapshotVersion))
                .and(DSL.row(
                                IM_GROUP_MEMBER_EPOCH.JOINED_VERSION,
                                IM_GROUP_MEMBER_EPOCH.USER_ID,
                                IM_GROUP_MEMBER_EPOCH.EPOCH_ID)
                        .gt(afterJoinedVersion, userCursor, epochCursor))
                .orderBy(
                        IM_GROUP_MEMBER_EPOCH.JOINED_VERSION.asc(),
                        IM_GROUP_MEMBER_EPOCH.USER_ID.asc(),
                        IM_GROUP_MEMBER_EPOCH.EPOCH_ID.asc())
                .limit(pageLimit + 1)
                .fetch(JdbcGroupMemberEpochRepository::toDomain);
    }

    private static GroupMemberEpoch toDomain(ImGroupMemberEpochRecord rec) {
        GroupMemberEpoch epoch = new GroupMemberEpoch();
        epoch.setEpochId(rec.getEpochId());
        epoch.setGroupId(rec.getGroupId());
        epoch.setUserId(rec.getUserId());
        epoch.setJoinedVersion(JooqSupport.longOrZero(rec.getJoinedVersion()));
        epoch.setLeftVersionExclusive(JooqSupport.longOrZero(rec.getLeftVersionExclusive()));
        return epoch;
    }
}
