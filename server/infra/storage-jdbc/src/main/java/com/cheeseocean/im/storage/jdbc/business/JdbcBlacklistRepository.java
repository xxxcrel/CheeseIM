package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.business.domain.Blacklist;
import com.cheeseocean.im.common.core.business.repository.BlacklistRepository;
import com.cheeseocean.im.storage.jdbc.jooq.tables.records.ImBlacklistRecord;
import org.jooq.DSLContext;
import org.jooq.Record2;
import org.jooq.Row2;
import org.jooq.impl.DSL;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import static com.cheeseocean.im.storage.jdbc.jooq.Tables.IM_BLACKLIST;

/**
 * {@link BlacklistRepository} 的 jOOQ 关系型共享实现。
 *
 * @author xxxcrel
 */
public class JdbcBlacklistRepository implements BlacklistRepository {

    private final DSLContext dsl;

    public JdbcBlacklistRepository(DSLContext dsl) {
        this.dsl = Objects.requireNonNull(dsl, "dsl");
    }

    @Override
    public boolean isBlocked(String userId, String targetUserId) {
        if (JdbcSqlSupport.isBlank(userId) || JdbcSqlSupport.isBlank(targetUserId)) {
            return false;
        }
        // 判定 targetUserId 是否已将 userId 拉黑，与单聊发送权限方向保持一致。
        return dsl.fetchExists(dsl.selectOne()
                .from(IM_BLACKLIST)
                .where(IM_BLACKLIST.OWNER_USER_ID.eq(targetUserId))
                .and(IM_BLACKLIST.BLOCK_USER_ID.eq(userId)));
    }

    @Override
    public Set<BlockPair> findBlockedPairs(Collection<BlockPair> pairs) {
        if (pairs == null || pairs.isEmpty()) {
            return Set.of();
        }
        Set<BlockPair> unique = new LinkedHashSet<>(pairs.size());
        for (BlockPair pair : pairs) {
            if (pair != null
                    && !JdbcSqlSupport.isBlank(pair.userId())
                    && !JdbcSqlSupport.isBlank(pair.targetUserId())) {
                unique.add(pair);
            }
        }
        if (unique.isEmpty()) {
            return Set.of();
        }
        Set<BlockPair> blocked = new LinkedHashSet<>(unique.size());
        for (List<BlockPair> chunk : JdbcSqlSupport.chunked(unique, JdbcSqlSupport.BATCH_WRITE_CHUNK_SIZE)) {
            List<Row2<String, String>> tuples = new ArrayList<>(chunk.size());
            for (BlockPair pair : chunk) {
                tuples.add(DSL.row(pair.targetUserId(), pair.userId()));
            }
            for (Record2<String, String> row : dsl.select(
                            IM_BLACKLIST.OWNER_USER_ID,
                            IM_BLACKLIST.BLOCK_USER_ID)
                    .from(IM_BLACKLIST)
                    .where(DSL.row(
                                    IM_BLACKLIST.OWNER_USER_ID,
                                    IM_BLACKLIST.BLOCK_USER_ID)
                            .in(tuples))
                    .fetch()) {
                blocked.add(new BlockPair(row.value2(), row.value1()));
            }
        }
        return blocked;
    }

    @Override
    public void blockUser(String userId, String targetUserId) {
        if (JdbcSqlSupport.isBlank(userId) || JdbcSqlSupport.isBlank(targetUserId)) {
            return;
        }
        ImBlacklistRecord rec = new ImBlacklistRecord();
        rec.setOwnerUserId(userId);
        rec.setBlockUserId(targetUserId);
        rec.setAddSource(0);
        rec.setCreatedAt(System.currentTimeMillis());
        JooqCrudSupport.insertIgnore(dsl, rec);
    }

    @Override
    public void unblockUser(String userId, String targetUserId) {
        if (JdbcSqlSupport.isBlank(userId) || JdbcSqlSupport.isBlank(targetUserId)) {
            return;
        }
        dsl.deleteFrom(IM_BLACKLIST)
                .where(IM_BLACKLIST.OWNER_USER_ID.eq(userId))
                .and(IM_BLACKLIST.BLOCK_USER_ID.eq(targetUserId))
                .execute();
    }

    @Override
    public List<String> listBlockedUserIds(String userId) {
        if (JdbcSqlSupport.isBlank(userId)) {
            return new ArrayList<>();
        }
        return new ArrayList<>(dsl.select(IM_BLACKLIST.BLOCK_USER_ID)
                .from(IM_BLACKLIST)
                .where(IM_BLACKLIST.OWNER_USER_ID.eq(userId))
                .fetch(IM_BLACKLIST.BLOCK_USER_ID));
    }

    @Override
    public List<Blacklist> listBlacklist(String userId) {
        if (JdbcSqlSupport.isBlank(userId)) {
            return new ArrayList<>();
        }
        return new ArrayList<>(dsl.selectFrom(IM_BLACKLIST)
                .where(IM_BLACKLIST.OWNER_USER_ID.eq(userId))
                .fetch(JdbcBlacklistRepository::toDomain));
    }

    private static Blacklist toDomain(ImBlacklistRecord rec) {
        Blacklist blacklist = new Blacklist();
        blacklist.setId(rec.getOwnerUserId() + ":" + rec.getBlockUserId());
        blacklist.setOwnerUserId(rec.getOwnerUserId());
        blacklist.setBlockUserId(rec.getBlockUserId());
        blacklist.setAddSource(JooqSupport.intOrZero(rec.getAddSource()));
        blacklist.setOperatorUserId(rec.getOperatorUserId());
        blacklist.setEx(rec.getEx());
        blacklist.setCreatedAt(JooqSupport.longOrZero(rec.getCreatedAt()));
        return blacklist;
    }
}
