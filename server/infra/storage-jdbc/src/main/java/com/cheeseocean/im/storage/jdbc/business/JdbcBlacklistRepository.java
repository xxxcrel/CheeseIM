package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.business.domain.Blacklist;
import com.cheeseocean.im.common.core.business.repository.BlacklistRepository;
import com.cheeseocean.im.storage.jdbc.dialect.SqlDialect;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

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

    private final JdbcTemplate jdbcTemplate;
    private final SqlDialect dialect;
    private final RowMapper<Blacklist> rowMapper;

    public JdbcBlacklistRepository(JdbcTemplate jdbcTemplate, SqlDialect dialect) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate");
        this.dialect = Objects.requireNonNull(dialect, "dialect");
        this.rowMapper = this::mapRow;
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
        jdbcTemplate.update(
                dialect.insertBlacklistIgnoreSql(),
                userId,
                targetUserId,
                0,
                null,
                null,
                System.currentTimeMillis());
    }

    @Override
    public void unblockUser(String userId, String targetUserId) {
        if (JdbcSqlSupport.isBlank(userId) || JdbcSqlSupport.isBlank(targetUserId)) {
            return;
        }
        jdbcTemplate.update(
                "DELETE FROM im_blacklist WHERE owner_user_id = ? AND block_user_id = ?",
                userId,
                targetUserId);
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
        String sql = """
                SELECT owner_user_id, block_user_id, add_source, operator_user_id, ex, created_at
                FROM im_blacklist
                WHERE owner_user_id = ?
                """;
        return new ArrayList<>(jdbcTemplate.query(sql, rowMapper, userId));
    }

    private Blacklist mapRow(ResultSet rs, int rowNum) throws SQLException {
        String ownerUserId = rs.getString("owner_user_id");
        String blockUserId = rs.getString("block_user_id");
        Blacklist blacklist = new Blacklist();
        blacklist.setId(ownerUserId + ":" + blockUserId);
        blacklist.setOwnerUserId(ownerUserId);
        blacklist.setBlockUserId(blockUserId);
        blacklist.setAddSource(rs.getInt("add_source"));
        blacklist.setOperatorUserId(rs.getString("operator_user_id"));
        blacklist.setEx(rs.getString("ex"));
        blacklist.setCreatedAt(rs.getLong("created_at"));
        return blacklist;
    }
}
