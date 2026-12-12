package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.session.UserSecurityState;
import com.cheeseocean.im.common.core.business.repository.UserSecurityStateRepository;
import com.cheeseocean.im.storage.jdbc.dialect.SqlDialect;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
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

    private static final String SELECT_COLUMNS = """
            SELECT user_id, token_version, banned, revoked_before_ms, updated_at
            FROM im_user_security_state
            """;

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final SqlDialect dialect;
    private final RowMapper<UserSecurityState> rowMapper;

    public JdbcUserSecurityStateRepository(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            SqlDialect dialect) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate");
        this.transactionTemplate = Objects.requireNonNull(transactionTemplate, "transactionTemplate");
        this.dialect = Objects.requireNonNull(dialect, "dialect");
        this.rowMapper = this::mapRow;
    }

    @Override
    public Optional<UserSecurityState> findByUserId(String userId) {
        if (JdbcSqlSupport.isBlank(userId)) {
            return Optional.empty();
        }
        List<UserSecurityState> rows = jdbcTemplate.query(SELECT_COLUMNS + "WHERE user_id = ?", rowMapper, userId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    @Override
    public UserSecurityState bumpTokenVersion(String userId) {
        requireUserId(userId);
        long now = System.currentTimeMillis();
        return transactionTemplate.execute(status -> {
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
        });
    }

    @Override
    public UserSecurityState setBanned(String userId, boolean banned) {
        requireUserId(userId);
        long now = System.currentTimeMillis();
        return transactionTemplate.execute(status -> {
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
        });
    }

    @Override
    public UserSecurityState advanceRevokedBefore(String userId, long revokedBeforeMs) {
        requireUserId(userId);
        long now = System.currentTimeMillis();
        long effective = revokedBeforeMs > 0L ? revokedBeforeMs : now;
        return transactionTemplate.execute(status -> {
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
        });
    }

    private UserSecurityState lockOrInitialize(String userId, long now) {
        jdbcTemplate.update(
                dialect.insertUserSecurityStateIgnoreSql(),
                userId,
                INITIAL_TOKEN_VERSION,
                false,
                0L,
                now);
        List<UserSecurityState> rows = jdbcTemplate.query(
                SELECT_COLUMNS + "WHERE user_id = ? FOR UPDATE",
                rowMapper,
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

    private UserSecurityState mapRow(ResultSet rs, int rowNum) throws SQLException {
        UserSecurityState state = new UserSecurityState();
        state.setUserId(rs.getString("user_id"));
        long version = rs.getLong("token_version");
        state.setTokenVersion(version <= 0L ? INITIAL_TOKEN_VERSION : version);
        state.setBanned(rs.getBoolean("banned"));
        long revokedBefore = rs.getLong("revoked_before_ms");
        state.setRevokedBeforeMs(rs.wasNull() ? 0L : revokedBefore);
        state.setUpdatedAt(rs.getLong("updated_at"));
        return state;
    }
}
