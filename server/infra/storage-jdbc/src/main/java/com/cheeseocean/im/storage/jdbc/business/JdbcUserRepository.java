package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.business.domain.User;
import com.cheeseocean.im.common.core.business.repository.UserRepository;
import com.cheeseocean.im.storage.jdbc.dialect.SqlDialect;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * {@link UserRepository} 的关系型共享 JDBC 实现。
 *
 * @author xxxcrel
 */
public class JdbcUserRepository implements UserRepository {

    private static final int NOTIFICATION_ACCOUNT_MIN_LEVEL = 2;

    private static final String SELECT_COLUMNS = """
            SELECT user_id, nickname, avatar_url, ex, app_manager_level, receive_opt, create_time
            FROM im_user
            """;

    private static final Map<String, String> ALLOWED_COLUMNS = Map.of(
            "nickname", "nickname",
            "avatarUrl", "avatar_url",
            "faceUrl", "avatar_url",
            "ex", "ex",
            "appManagerLevel", "app_manager_level",
            "receiveOpt", "receive_opt",
            "createTime", "create_time"
    );

    private final JdbcTemplate jdbcTemplate;
    private final SqlDialect dialect;
    private final RowMapper<User> rowMapper;

    public JdbcUserRepository(JdbcTemplate jdbcTemplate, SqlDialect dialect) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate");
        this.dialect = Objects.requireNonNull(dialect, "dialect");
        this.rowMapper = this::mapRow;
    }

    @Override
    public Optional<User> findById(String userId) {
        if (JdbcSqlSupport.isBlank(userId)) {
            return Optional.empty();
        }
        List<User> rows = jdbcTemplate.query(SELECT_COLUMNS + "WHERE user_id = ?", rowMapper, userId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    @Override
    public List<User> findByIds(List<String> userIds) {
        List<String> validIds = JdbcSqlSupport.distinctNonBlank(userIds);
        if (validIds.isEmpty()) {
            return new ArrayList<>();
        }
        List<User> results = new ArrayList<>(validIds.size());
        for (List<String> chunk : JdbcSqlSupport.chunked(validIds)) {
            String sql = SELECT_COLUMNS + "WHERE user_id IN (" + JdbcSqlSupport.placeholders(chunk.size()) + ")";
            results.addAll(jdbcTemplate.query(sql, rowMapper, chunk.toArray()));
        }
        return results;
    }

    @Override
    public void saveAll(List<User> users) {
        if (users == null || users.isEmpty()) {
            return;
        }
        List<User> valid = users.stream()
                .filter(u -> u != null && !JdbcSqlSupport.isBlank(u.getUserId()))
                .toList();
        if (valid.isEmpty()) {
            return;
        }
        int[] counts = jdbcTemplate.batchUpdate(dialect.insertUserIgnoreSql(), new BatchPreparedStatementSetter() {
            @Override
            public void setValues(PreparedStatement ps, int i) throws SQLException {
                User user = valid.get(i);
                ps.setString(1, user.getUserId());
                ps.setString(2, user.getNickname());
                ps.setString(3, user.getAvatarUrl());
                ps.setString(4, user.getEx());
                ps.setInt(5, user.getAppManagerLevel());
                ps.setInt(6, user.getReceiveOpt());
                ps.setLong(7, user.getCreateTime());
            }

            @Override
            public int getBatchSize() {
                return valid.size();
            }
        });
        List<User> toUpdate = JdbcSqlSupport.filterNotInserted(valid, counts);
        if (!toUpdate.isEmpty()) {
            jdbcTemplate.batchUpdate(
                    """
                    UPDATE im_user
                    SET nickname = ?, avatar_url = ?, ex = ?, app_manager_level = ?, receive_opt = ?
                    WHERE user_id = ?
                    """,
                    new BatchPreparedStatementSetter() {
                        @Override
                        public void setValues(PreparedStatement ps, int i) throws SQLException {
                            User user = toUpdate.get(i);
                            ps.setString(1, user.getNickname());
                            ps.setString(2, user.getAvatarUrl());
                            ps.setString(3, user.getEx());
                            ps.setInt(4, user.getAppManagerLevel());
                            ps.setInt(5, user.getReceiveOpt());
                            ps.setString(6, user.getUserId());
                        }

                        @Override
                        public int getBatchSize() {
                            return toUpdate.size();
                        }
                    });
        }
    }

    @Override
    public void updateFields(String userId, Map<String, Object> fields) {
        if (JdbcSqlSupport.isBlank(userId) || fields == null || fields.isEmpty()) {
            return;
        }
        JdbcSqlSupport.DynamicSetClause setClause = JdbcSqlSupport.buildDynamicSet(fields, ALLOWED_COLUMNS);
        if (setClause.sql().isEmpty()) {
            return;
        }
        List<Object> params = new ArrayList<>(setClause.params());
        params.add(userId);
        jdbcTemplate.update("UPDATE im_user SET " + setClause.sql() + " WHERE user_id = ?", params.toArray());
    }

    @Override
    public boolean exists(String userId) {
        if (JdbcSqlSupport.isBlank(userId)) {
            return false;
        }
        Integer found = jdbcTemplate.query(
                "SELECT 1 FROM im_user WHERE user_id = ? LIMIT 1",
                rs -> rs.next() ? 1 : null,
                userId);
        return found != null;
    }

    @Override
    public List<User> findByNickname(String nickname) {
        if (JdbcSqlSupport.isBlank(nickname)) {
            return new ArrayList<>();
        }
        String sql = SELECT_COLUMNS + "WHERE LOWER(nickname) LIKE ? ESCAPE '\\'";
        return new ArrayList<>(jdbcTemplate.query(sql, rowMapper, JdbcSqlSupport.containsLikePattern(nickname)));
    }

    @Override
    public List<User> findByAppManagerLevelGte(int level) {
        String sql = SELECT_COLUMNS + "WHERE app_manager_level >= ?";
        return new ArrayList<>(jdbcTemplate.query(sql, rowMapper, level));
    }

    @Override
    public List<User> pageAll(int limit, int offset) {
        int pageSize = Math.max(1, limit);
        int safeOffset = Math.max(0, offset);
        String sql = SELECT_COLUMNS
                + "WHERE app_manager_level < ? ORDER BY create_time DESC LIMIT ? OFFSET ?";
        return new ArrayList<>(jdbcTemplate.query(sql, rowMapper, NOTIFICATION_ACCOUNT_MIN_LEVEL, pageSize, safeOffset));
    }

    @Override
    public long countAll() {
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM im_user WHERE app_manager_level < ?",
                Long.class,
                NOTIFICATION_ACCOUNT_MIN_LEVEL);
        return count == null ? 0L : count;
    }

    @Override
    public List<User> pageByKeyword(String keyword, int limit, int offset) {
        int pageSize = Math.max(1, limit);
        int safeOffset = Math.max(0, offset);
        if (JdbcSqlSupport.isBlank(keyword)) {
            return pageAll(pageSize, safeOffset);
        }
        String sql = SELECT_COLUMNS
                + "WHERE app_manager_level < ? AND (user_id = ? OR LOWER(nickname) LIKE ? ESCAPE '\\') "
                + "ORDER BY create_time DESC LIMIT ? OFFSET ?";
        return jdbcTemplate.query(
                sql,
                rowMapper,
                NOTIFICATION_ACCOUNT_MIN_LEVEL,
                keyword,
                JdbcSqlSupport.containsLikePattern(keyword),
                pageSize,
                safeOffset);
    }

    @Override
    public long countByKeyword(String keyword) {
        if (JdbcSqlSupport.isBlank(keyword)) {
            return countAll();
        }
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM im_user WHERE app_manager_level < ? AND (user_id = ? OR LOWER(nickname) LIKE ? ESCAPE '\\')",
                Long.class,
                NOTIFICATION_ACCOUNT_MIN_LEVEL,
                keyword,
                JdbcSqlSupport.containsLikePattern(keyword));
        return count == null ? 0L : count;
    }

    @Override
    public List<String> findAllUserIds(int limit, int offset) {
        int pageSize = Math.max(1, limit);
        int safeOffset = Math.max(0, offset);
        return new ArrayList<>(jdbcTemplate.query(
                "SELECT user_id FROM im_user ORDER BY create_time ASC LIMIT ? OFFSET ?",
                (rs, rowNum) -> rs.getString(1),
                pageSize,
                safeOffset));
    }

    @Override
    public List<String> findExistingUserIds(List<String> userIds) {
        List<String> validIds = JdbcSqlSupport.distinctNonBlank(userIds);
        if (validIds.isEmpty()) {
            return new ArrayList<>();
        }
        List<String> results = new ArrayList<>(validIds.size());
        for (List<String> chunk : JdbcSqlSupport.chunked(validIds)) {
            String sql = "SELECT user_id FROM im_user WHERE user_id IN (" + JdbcSqlSupport.placeholders(chunk.size()) + ")";
            results.addAll(jdbcTemplate.query(sql, (rs, rowNum) -> rs.getString(1), chunk.toArray()));
        }
        return results;
    }

    @Override
    public List<User> pageNotificationAccounts(String keyword, Integer appManagerLevel, int limit, int offset) {
        int minLevel = appManagerLevel != null ? appManagerLevel : NOTIFICATION_ACCOUNT_MIN_LEVEL;
        int pageSize = Math.max(1, limit);
        int safeOffset = Math.max(0, offset);
        if (JdbcSqlSupport.isBlank(keyword)) {
            String sql = SELECT_COLUMNS + "WHERE app_manager_level >= ? ORDER BY create_time DESC LIMIT ? OFFSET ?";
            return new ArrayList<>(jdbcTemplate.query(sql, rowMapper, minLevel, pageSize, safeOffset));
        }
        String sql = SELECT_COLUMNS
                + "WHERE app_manager_level >= ? AND (user_id = ? OR LOWER(nickname) LIKE ? ESCAPE '\\') "
                + "ORDER BY create_time DESC LIMIT ? OFFSET ?";
        return new ArrayList<>(jdbcTemplate.query(
                sql,
                rowMapper,
                minLevel,
                keyword,
                JdbcSqlSupport.containsLikePattern(keyword),
                pageSize,
                safeOffset));
    }

    @Override
    public int getGlobalReceiveOption(String userId) {
        return findById(userId).map(User::getReceiveOpt).orElse(0);
    }

    private User mapRow(ResultSet rs, int rowNum) throws SQLException {
        User user = new User();
        user.setUserId(rs.getString("user_id"));
        user.setNickname(rs.getString("nickname"));
        user.setAvatarUrl(rs.getString("avatar_url"));
        user.setEx(rs.getString("ex"));
        user.setAppManagerLevel(rs.getInt("app_manager_level"));
        user.setReceiveOpt(rs.getInt("receive_opt"));
        user.setCreateTime(rs.getLong("create_time"));
        return user;
    }
}
