package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.session.UserSecurityState;
import com.cheeseocean.im.common.core.business.repository.UserSecurityStateRepository;
import com.cheeseocean.im.storage.jdbc.dialect.SqlDialect;
import com.cheeseocean.im.storage.jdbc.table.Column;
import com.cheeseocean.im.storage.jdbc.table.TableSpec;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * {@link UserSecurityStateRepository} 的关系型共享 JDBC 实现。
 *
 * <p>版本递增、封禁与吊销水位推进均在行级 {@code FOR UPDATE} 事务内执行，保证单调递增与并发安全。</p>
 *
 * @author xxxcrel
 */
public class JdbcUserSecurityStateRepository implements UserSecurityStateRepository {

    private static final long INITIAL_TOKEN_VERSION = 1L;

    private static final Column<UserSecurityState, String> COL_USER_ID =
            Column.string("user_id", UserSecurityState::getUserId);
    private static final Column<UserSecurityState, Long> COL_TOKEN_VERSION =
            Column.int64("token_version", UserSecurityState::getTokenVersion);
    private static final Column<UserSecurityState, Boolean> COL_BANNED =
            Column.bool("banned", UserSecurityState::isBanned);
    private static final Column<UserSecurityState, Long> COL_REVOKED_BEFORE_MS =
            Column.int64("revoked_before_ms", UserSecurityState::getRevokedBeforeMs);
    private static final Column<UserSecurityState, Long> COL_UPDATED_AT =
            Column.int64("updated_at", UserSecurityState::getUpdatedAt);

    private static final TableSpec<UserSecurityState> TABLE =
            TableSpec.<UserSecurityState>builder("im_user_security_state")
                    .pk(COL_USER_ID)
                    .column(COL_TOKEN_VERSION)
                    .column(COL_BANNED)
                    .column(COL_REVOKED_BEFORE_MS)
                    .column(COL_UPDATED_AT)
                    .rowMapper(JdbcUserSecurityStateRepository::mapRow)
                    .build();

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final String insertIgnoreSql;

    public JdbcUserSecurityStateRepository(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            SqlDialect dialect) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate");
        this.transactionTemplate = Objects.requireNonNull(transactionTemplate, "transactionTemplate");
        Objects.requireNonNull(dialect, "dialect");
        this.insertIgnoreSql = dialect.insertIgnore(TABLE);
    }

    @Override
    public Optional<UserSecurityState> findByUserId(String userId) {
        if (JdbcSqlSupport.isBlank(userId)) {
            return Optional.empty();
        }
        List<UserSecurityState> rows = jdbcTemplate.query(TABLE.selectByPkSql(), TABLE.rowMapper(), userId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    @Override
    public UserSecurityState bumpTokenVersion(String userId) {
        requireUserId(userId);
        long now = System.currentTimeMillis();
        return JdbcSqlSupport.executeWithDeadlockRetry(() ->
                transactionTemplate.execute(status -> {
                    UserSecurityState current = lockOrInitialize(userId, now);
                    long nextVersion = current.getTokenVersion() + 1L;
                    jdbcTemplate.update(
                            "UPDATE im_user_security_state SET token_version = ?, updated_at = ? WHERE user_id = ?",
                            nextVersion,
                            now,
                            userId);
                    current.setTokenVersion(nextVersion);
                    current.setUpdatedAt(now);
                    return current;
                }));
    }

    @Override
    public UserSecurityState setBanned(String userId, boolean banned) {
        requireUserId(userId);
        long now = System.currentTimeMillis();
        return JdbcSqlSupport.executeWithDeadlockRetry(() ->
                transactionTemplate.execute(status -> {
                    UserSecurityState current = lockOrInitialize(userId, now);
                    long nextVersion = current.getTokenVersion() + 1L;
                    long nextRevokedBefore = current.getRevokedBeforeMs();
                    if (banned) {
                        nextRevokedBefore = Math.max(nextRevokedBefore, now);
                    }
                    jdbcTemplate.update(
                            "UPDATE im_user_security_state SET banned = ?, token_version = ?, revoked_before_ms = ?, updated_at = ? WHERE user_id = ?",
                            banned,
                            nextVersion,
                            nextRevokedBefore,
                            now,
                            userId);
                    current.setBanned(banned);
                    current.setTokenVersion(nextVersion);
                    current.setRevokedBeforeMs(nextRevokedBefore);
                    current.setUpdatedAt(now);
                    return current;
                }));
    }

    @Override
    public UserSecurityState advanceRevokedBefore(String userId, long revokedBeforeMs) {
        requireUserId(userId);
        long now = System.currentTimeMillis();
        long effective = revokedBeforeMs > 0L ? revokedBeforeMs : now;
        return JdbcSqlSupport.executeWithDeadlockRetry(() ->
                transactionTemplate.execute(status -> {
                    UserSecurityState current = lockOrInitialize(userId, now);
                    long nextVersion = current.getTokenVersion() + 1L;
                    long nextRevokedBefore = Math.max(current.getRevokedBeforeMs(), effective);
                    jdbcTemplate.update(
                            "UPDATE im_user_security_state SET revoked_before_ms = ?, token_version = ?, updated_at = ? WHERE user_id = ?",
                            nextRevokedBefore,
                            nextVersion,
                            now,
                            userId);
                    current.setRevokedBeforeMs(nextRevokedBefore);
                    current.setTokenVersion(nextVersion);
                    current.setUpdatedAt(now);
                    return current;
                }));
    }

    private UserSecurityState lockOrInitialize(String userId, long now) {
        int updated = jdbcTemplate.update(
                "UPDATE im_user_security_state SET updated_at = ? WHERE user_id = ?",
                now,
                userId);
        if (updated == 0) {
            UserSecurityState initial = new UserSecurityState();
            initial.setUserId(userId);
            initial.setTokenVersion(INITIAL_TOKEN_VERSION);
            initial.setBanned(false);
            initial.setRevokedBeforeMs(0L);
            initial.setUpdatedAt(now);
            jdbcTemplate.update(insertIgnoreSql, TABLE.setter(initial));
            jdbcTemplate.update(
                    "UPDATE im_user_security_state SET updated_at = ? WHERE user_id = ?",
                    now,
                    userId);
        }
        List<UserSecurityState> rows = jdbcTemplate.query(
                TABLE.selectByPkSql(),
                TABLE.rowMapper(),
                userId);
        if (rows.isEmpty()) {
            throw new IllegalStateException("Failed to initialize user security state: " + userId);
        }
        return rows.get(0);
    }

    private void requireUserId(String userId) {
        if (JdbcSqlSupport.isBlank(userId)) {
            throw new IllegalArgumentException("userId required");
        }
    }

    private static UserSecurityState mapRow(ResultSet rs, int rowNum) throws SQLException {
        UserSecurityState state = new UserSecurityState();
        state.setUserId(COL_USER_ID.read(rs));
        Long version = COL_TOKEN_VERSION.read(rs);
        state.setTokenVersion(version == null || version <= 0L ? INITIAL_TOKEN_VERSION : version);
        Boolean banned = COL_BANNED.read(rs);
        state.setBanned(Boolean.TRUE.equals(banned));
        Long revokedBefore = COL_REVOKED_BEFORE_MS.read(rs);
        state.setRevokedBeforeMs(revokedBefore == null ? 0L : revokedBefore);
        Long updatedAt = COL_UPDATED_AT.read(rs);
        state.setUpdatedAt(updatedAt == null ? 0L : updatedAt);
        return state;
    }
}
