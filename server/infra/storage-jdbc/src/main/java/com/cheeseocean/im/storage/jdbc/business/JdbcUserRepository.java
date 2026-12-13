package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.business.domain.User;
import com.cheeseocean.im.common.core.business.repository.UserRepository;
import com.cheeseocean.im.storage.jdbc.dialect.SqlDialect;
import com.cheeseocean.im.storage.jdbc.table.Column;
import com.cheeseocean.im.storage.jdbc.table.TableSpec;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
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

    private static final Column<User, String> COL_USER_ID = Column.string("user_id", User::getUserId);
    private static final Column<User, String> COL_NICKNAME = Column.string("nickname", User::getNickname);
    private static final Column<User, String> COL_AVATAR_URL = Column.string("avatar_url", User::getAvatarUrl);
    private static final Column<User, String> COL_EX = Column.string("ex", User::getEx);
    private static final Column<User, Integer> COL_APP_MANAGER_LEVEL =
            Column.int32("app_manager_level", User::getAppManagerLevel);
    private static final Column<User, Integer> COL_RECEIVE_OPT = Column.int32("receive_opt", User::getReceiveOpt);
    private static final Column<User, Long> COL_CREATE_TIME = Column.int64("create_time", User::getCreateTime);

    private static final TableSpec<User> TABLE = TableSpec.<User>builder("im_user")
            .pk(COL_USER_ID)
            .column(COL_NICKNAME)
            .column(COL_AVATAR_URL)
            .column(COL_EX)
            .column(COL_APP_MANAGER_LEVEL)
            .column(COL_RECEIVE_OPT)
            .column(COL_CREATE_TIME)
            .rowMapper(JdbcUserRepository::mapRow)
            .build();

    private static final Map<String, String> ALLOWED_COLUMNS = Map.of(
            "nickname", COL_NICKNAME.name(),
            "avatarUrl", COL_AVATAR_URL.name(),
            "faceUrl", COL_AVATAR_URL.name(),
            "ex", COL_EX.name(),
            "appManagerLevel", COL_APP_MANAGER_LEVEL.name(),
            "receiveOpt", COL_RECEIVE_OPT.name(),
            "createTime", COL_CREATE_TIME.name()
    );

    private final JdbcTemplate jdbcTemplate;
    private final String upsertSql;

    public JdbcUserRepository(JdbcTemplate jdbcTemplate, SqlDialect dialect) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate");
        Objects.requireNonNull(dialect, "dialect");
        this.upsertSql = dialect.upsert(
                TABLE,
                List.of(COL_NICKNAME, COL_AVATAR_URL, COL_EX, COL_APP_MANAGER_LEVEL, COL_RECEIVE_OPT));
    }

    @Override
    public Optional<User> findById(String userId) {
        if (JdbcSqlSupport.isBlank(userId)) {
            return Optional.empty();
        }
        List<User> rows = jdbcTemplate.query(TABLE.selectByPkSql(), TABLE.rowMapper(), userId);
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
            String sql = TABLE.selectFromSql() + "WHERE user_id IN (" + JdbcSqlSupport.placeholders(chunk.size()) + ")";
            results.addAll(jdbcTemplate.query(sql, TABLE.rowMapper(), chunk.toArray()));
        }
        return results;
    }

    @Override
    public void saveAll(List<User> users) {
        if (users == null || users.isEmpty()) {
            return;
        }
        List<User> valid = new ArrayList<>(users.stream()
                .filter(u -> u != null && !JdbcSqlSupport.isBlank(u.getUserId()))
                .toList());
        if (valid.isEmpty()) {
            return;
        }
        valid.sort(Comparator.comparing(User::getUserId));
        for (List<User> chunk : JdbcSqlSupport.chunked(valid, JdbcSqlSupport.BATCH_WRITE_CHUNK_SIZE)) {
            jdbcTemplate.batchUpdate(upsertSql, TABLE.batchSetter(chunk));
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
        String sql = TABLE.selectFromSql() + "WHERE LOWER(nickname) LIKE ? ESCAPE '\\'";
        return new ArrayList<>(jdbcTemplate.query(sql, TABLE.rowMapper(), JdbcSqlSupport.containsLikePattern(nickname)));
    }

    @Override
    public List<User> findByAppManagerLevelGte(int level) {
        String sql = TABLE.selectFromSql() + "WHERE app_manager_level >= ?";
        return new ArrayList<>(jdbcTemplate.query(sql, TABLE.rowMapper(), level));
    }

    @Override
    public List<User> pageAll(int limit, int offset) {
        int pageSize = Math.max(1, limit);
        int safeOffset = Math.max(0, offset);
        String sql = TABLE.selectFromSql()
                + "WHERE app_manager_level < ? ORDER BY create_time DESC LIMIT ? OFFSET ?";
        return new ArrayList<>(jdbcTemplate.query(
                sql, TABLE.rowMapper(), NOTIFICATION_ACCOUNT_MIN_LEVEL, pageSize, safeOffset));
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
        String sql = TABLE.selectFromSql()
                + "WHERE app_manager_level < ? AND (user_id = ? OR LOWER(nickname) LIKE ? ESCAPE '\\') "
                + "ORDER BY create_time DESC LIMIT ? OFFSET ?";
        return jdbcTemplate.query(
                sql,
                TABLE.rowMapper(),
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
            String sql = TABLE.selectFromSql() + "WHERE app_manager_level >= ? ORDER BY create_time DESC LIMIT ? OFFSET ?";
            return new ArrayList<>(jdbcTemplate.query(sql, TABLE.rowMapper(), minLevel, pageSize, safeOffset));
        }
        String sql = TABLE.selectFromSql()
                + "WHERE app_manager_level >= ? AND (user_id = ? OR LOWER(nickname) LIKE ? ESCAPE '\\') "
                + "ORDER BY create_time DESC LIMIT ? OFFSET ?";
        return new ArrayList<>(jdbcTemplate.query(
                sql,
                TABLE.rowMapper(),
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

    private static User mapRow(ResultSet rs, int rowNum) throws SQLException {
        User user = new User();
        user.setUserId(COL_USER_ID.read(rs));
        user.setNickname(COL_NICKNAME.read(rs));
        user.setAvatarUrl(COL_AVATAR_URL.read(rs));
        user.setEx(COL_EX.read(rs));
        user.setAppManagerLevel(COL_APP_MANAGER_LEVEL.read(rs));
        user.setReceiveOpt(COL_RECEIVE_OPT.read(rs));
        user.setCreateTime(COL_CREATE_TIME.read(rs));
        return user;
    }
}
