package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.business.domain.Blacklist;
import com.cheeseocean.im.common.core.business.repository.BlacklistRepository;
import com.cheeseocean.im.storage.jdbc.dialect.SqlDialect;
import com.cheeseocean.im.storage.jdbc.table.Column;
import com.cheeseocean.im.storage.jdbc.table.TableSpec;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * {@link BlacklistRepository} 的关系型共享 JDBC 实现。
 *
 * @author xxxcrel
 */
public class JdbcBlacklistRepository implements BlacklistRepository {

    private static final Column<Blacklist, String> COL_OWNER_USER_ID =
            Column.string("owner_user_id", Blacklist::getOwnerUserId);
    private static final Column<Blacklist, String> COL_BLOCK_USER_ID =
            Column.string("block_user_id", Blacklist::getBlockUserId);
    private static final Column<Blacklist, Integer> COL_ADD_SOURCE =
            Column.int32("add_source", Blacklist::getAddSource);
    private static final Column<Blacklist, String> COL_OPERATOR_USER_ID =
            Column.string("operator_user_id", Blacklist::getOperatorUserId);
    private static final Column<Blacklist, String> COL_EX = Column.string("ex", Blacklist::getEx);
    private static final Column<Blacklist, Long> COL_CREATED_AT = Column.int64("created_at", Blacklist::getCreatedAt);

    private static final TableSpec<Blacklist> TABLE = TableSpec.<Blacklist>builder("im_blacklist")
            .pk(COL_OWNER_USER_ID)
            .pk(COL_BLOCK_USER_ID)
            .column(COL_ADD_SOURCE)
            .column(COL_OPERATOR_USER_ID)
            .column(COL_EX)
            .column(COL_CREATED_AT)
            .rowMapper(JdbcBlacklistRepository::mapRow)
            .build();

    private final JdbcTemplate jdbcTemplate;
    private final String insertIgnoreSql;

    public JdbcBlacklistRepository(JdbcTemplate jdbcTemplate, SqlDialect dialect) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate");
        Objects.requireNonNull(dialect, "dialect");
        this.insertIgnoreSql = dialect.insertIgnore(TABLE);
    }

    @Override
    public boolean isBlocked(String userId, String targetUserId) {
        if (JdbcSqlSupport.isBlank(userId) || JdbcSqlSupport.isBlank(targetUserId)) {
            return false;
        }
        // 判定 targetUserId 是否已将 userId 拉黑，与单聊发送权限方向保持一致。
        Integer found = jdbcTemplate.query(
                "SELECT 1 FROM im_blacklist WHERE owner_user_id = ? AND block_user_id = ? LIMIT 1",
                rs -> rs.next() ? 1 : null,
                targetUserId,
                userId);
        return found != null;
    }

    @Override
    public void blockUser(String userId, String targetUserId) {
        if (JdbcSqlSupport.isBlank(userId) || JdbcSqlSupport.isBlank(targetUserId)) {
            return;
        }
        Blacklist blacklist = new Blacklist();
        blacklist.setOwnerUserId(userId);
        blacklist.setBlockUserId(targetUserId);
        blacklist.setAddSource(0);
        blacklist.setCreatedAt(System.currentTimeMillis());
        jdbcTemplate.update(insertIgnoreSql, TABLE.setter(blacklist));
    }

    @Override
    public void unblockUser(String userId, String targetUserId) {
        if (JdbcSqlSupport.isBlank(userId) || JdbcSqlSupport.isBlank(targetUserId)) {
            return;
        }
        jdbcTemplate.update(TABLE.deleteByPkSql(), userId, targetUserId);
    }

    @Override
    public List<String> listBlockedUserIds(String userId) {
        if (JdbcSqlSupport.isBlank(userId)) {
            return new ArrayList<>();
        }
        return new ArrayList<>(jdbcTemplate.query(
                "SELECT block_user_id FROM im_blacklist WHERE owner_user_id = ?",
                (rs, rowNum) -> rs.getString(1),
                userId));
    }

    @Override
    public List<Blacklist> listBlacklist(String userId) {
        if (JdbcSqlSupport.isBlank(userId)) {
            return new ArrayList<>();
        }
        return new ArrayList<>(jdbcTemplate.query(
                TABLE.selectFromSql() + "WHERE owner_user_id = ?",
                TABLE.rowMapper(),
                userId));
    }

    private static Blacklist mapRow(ResultSet rs, int rowNum) throws SQLException {
        String ownerUserId = COL_OWNER_USER_ID.read(rs);
        String blockUserId = COL_BLOCK_USER_ID.read(rs);
        Blacklist blacklist = new Blacklist();
        blacklist.setId(ownerUserId + ":" + blockUserId);
        blacklist.setOwnerUserId(ownerUserId);
        blacklist.setBlockUserId(blockUserId);
        blacklist.setAddSource(COL_ADD_SOURCE.read(rs));
        blacklist.setOperatorUserId(COL_OPERATOR_USER_ID.read(rs));
        blacklist.setEx(COL_EX.read(rs));
        blacklist.setCreatedAt(COL_CREATED_AT.read(rs));
        return blacklist;
    }
}
