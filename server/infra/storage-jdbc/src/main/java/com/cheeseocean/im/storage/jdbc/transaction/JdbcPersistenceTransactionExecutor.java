package com.cheeseocean.im.storage.jdbc.transaction;

import com.cheeseocean.im.common.core.business.transaction.PersistenceTransactionExecutor;
import com.cheeseocean.im.storage.jdbc.business.JdbcSqlSupport;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Objects;

/**
 * 基于关系型数据库本地 ACID 事务的 {@link PersistenceTransactionExecutor} 实现。
 *
 * <p>PostgreSQL / MySQL 在单机与集群模式下均支持原生本地事务，顶层事务遇到可重试死锁/序列化冲突
 * （SQLState {@code 40001}/{@code 40P01} 或 MySQL {@code 1213}/{@code 1205}）时在完整回滚后执行有界重试；
 * 嵌套调用不局部重试，避免在已标记 {@code rollback-only} 的事务内吞错。</p>
 *
 * @author xxxcrel
 */
public class JdbcPersistenceTransactionExecutor implements PersistenceTransactionExecutor {

    private final TransactionTemplate transactionTemplate;

    public JdbcPersistenceTransactionExecutor(TransactionTemplate transactionTemplate) {
        this.transactionTemplate = Objects.requireNonNull(transactionTemplate, "transactionTemplate");
    }

    @Override
    public void execute(Runnable action) {
        if (action == null) {
            return;
        }
        JdbcSqlSupport.executeWithDeadlockRetry(
                () -> transactionTemplate.executeWithoutResult(status -> action.run()));
    }

    @Override
    public boolean isTransactionsEnabled() {
        return true;
    }
}
