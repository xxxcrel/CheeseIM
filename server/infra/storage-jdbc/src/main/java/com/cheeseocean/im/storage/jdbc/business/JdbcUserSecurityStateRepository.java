package com.cheeseocean.im.storage.jdbc.business;

import com.cheeseocean.im.common.api.session.UserSecurityState;
import com.cheeseocean.im.common.core.business.repository.UserSecurityStateRepository;
import com.cheeseocean.im.storage.jdbc.jooq.tables.records.ImUserSecurityStateRecord;
import org.jooq.DSLContext;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Objects;
import java.util.Optional;

import static com.cheeseocean.im.storage.jdbc.jooq.Tables.IM_USER_SECURITY_STATE;

/**
 * {@link UserSecurityStateRepository} 的 jOOQ 关系型共享实现。
 *
 * <p>版本递增、封禁与吊销水位推进均通过直接 {@code UPDATE} 加排他行锁在短事务内执行，保证单调递增与无死锁。</p>
 *
 * @author xxxcrel
 */
public class JdbcUserSecurityStateRepository implements UserSecurityStateRepository {

    private static final long INITIAL_TOKEN_VERSION = 1L;

    private final DSLContext dsl;
    private final TransactionTemplate transactionTemplate;

    public JdbcUserSecurityStateRepository(DSLContext dsl, TransactionTemplate transactionTemplate) {
        this.dsl = Objects.requireNonNull(dsl, "dsl");
        this.transactionTemplate = Objects.requireNonNull(transactionTemplate, "transactionTemplate");
    }

    @Override
    public Optional<UserSecurityState> findByUserId(String userId) {
        if (JdbcSqlSupport.isBlank(userId)) {
            return Optional.empty();
        }
        ImUserSecurityStateRecord rec = dsl.selectFrom(IM_USER_SECURITY_STATE)
                .where(IM_USER_SECURITY_STATE.USER_ID.eq(userId))
                .fetchOne();
        return rec == null ? Optional.empty() : Optional.of(toDomain(rec));
    }

    @Override
    public UserSecurityState bumpTokenVersion(String userId) {
        requireUserId(userId);
        long now = System.currentTimeMillis();
        return JdbcSqlSupport.executeWithDeadlockRetry(() ->
                transactionTemplate.execute(status -> {
                    UserSecurityState current = lockOrInitialize(userId, now);
                    long nextVersion = current.getTokenVersion() + 1L;
                    dsl.update(IM_USER_SECURITY_STATE)
                            .set(IM_USER_SECURITY_STATE.TOKEN_VERSION, nextVersion)
                            .set(IM_USER_SECURITY_STATE.UPDATED_AT, now)
                            .where(IM_USER_SECURITY_STATE.USER_ID.eq(userId))
                            .execute();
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
                    dsl.update(IM_USER_SECURITY_STATE)
                            .set(IM_USER_SECURITY_STATE.BANNED, banned)
                            .set(IM_USER_SECURITY_STATE.TOKEN_VERSION, nextVersion)
                            .set(IM_USER_SECURITY_STATE.REVOKED_BEFORE_MS, nextRevokedBefore)
                            .set(IM_USER_SECURITY_STATE.UPDATED_AT, now)
                            .where(IM_USER_SECURITY_STATE.USER_ID.eq(userId))
                            .execute();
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
                    dsl.update(IM_USER_SECURITY_STATE)
                            .set(IM_USER_SECURITY_STATE.REVOKED_BEFORE_MS, nextRevokedBefore)
                            .set(IM_USER_SECURITY_STATE.TOKEN_VERSION, nextVersion)
                            .set(IM_USER_SECURITY_STATE.UPDATED_AT, now)
                            .where(IM_USER_SECURITY_STATE.USER_ID.eq(userId))
                            .execute();
                    current.setRevokedBeforeMs(nextRevokedBefore);
                    current.setTokenVersion(nextVersion);
                    current.setUpdatedAt(now);
                    return current;
                }));
    }

    private UserSecurityState lockOrInitialize(String userId, long now) {
        int updated = dsl.update(IM_USER_SECURITY_STATE)
                .set(IM_USER_SECURITY_STATE.UPDATED_AT, now)
                .where(IM_USER_SECURITY_STATE.USER_ID.eq(userId))
                .execute();
        if (updated == 0) {
            JooqSupport.insertIgnore(
                            dsl,
                            dsl.insertInto(
                                            IM_USER_SECURITY_STATE,
                                            IM_USER_SECURITY_STATE.USER_ID,
                                            IM_USER_SECURITY_STATE.TOKEN_VERSION,
                                            IM_USER_SECURITY_STATE.BANNED,
                                            IM_USER_SECURITY_STATE.REVOKED_BEFORE_MS,
                                            IM_USER_SECURITY_STATE.UPDATED_AT)
                                    .values(userId, INITIAL_TOKEN_VERSION, false, 0L, now),
                            IM_USER_SECURITY_STATE.USER_ID)
                    .execute();
            dsl.update(IM_USER_SECURITY_STATE)
                    .set(IM_USER_SECURITY_STATE.UPDATED_AT, now)
                    .where(IM_USER_SECURITY_STATE.USER_ID.eq(userId))
                    .execute();
        }
        ImUserSecurityStateRecord rec = dsl.selectFrom(IM_USER_SECURITY_STATE)
                .where(IM_USER_SECURITY_STATE.USER_ID.eq(userId))
                .fetchOne();
        if (rec == null) {
            throw new IllegalStateException("Failed to initialize user security state: " + userId);
        }
        return toDomain(rec);
    }

    private static void requireUserId(String userId) {
        if (JdbcSqlSupport.isBlank(userId)) {
            throw new IllegalArgumentException("userId required");
        }
    }

    private static UserSecurityState toDomain(ImUserSecurityStateRecord rec) {
        UserSecurityState state = new UserSecurityState();
        state.setUserId(rec.getUserId());
        long version = JooqSupport.longOrZero(rec.getTokenVersion());
        state.setTokenVersion(version <= 0L ? INITIAL_TOKEN_VERSION : version);
        state.setBanned(JooqSupport.boolOrFalse(rec.getBanned()));
        state.setRevokedBeforeMs(JooqSupport.longOrZero(rec.getRevokedBeforeMs()));
        state.setUpdatedAt(JooqSupport.longOrZero(rec.getUpdatedAt()));
        return state;
    }
}
