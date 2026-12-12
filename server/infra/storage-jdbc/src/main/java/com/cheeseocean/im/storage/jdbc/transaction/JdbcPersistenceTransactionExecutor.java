package com.cheeseocean.im.storage.jdbc.transaction;

import com.cheeseocean.im.common.core.business.transaction.PersistenceTransactionExecutor;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Objects;

/**
 * 基于关系型数据库本地 ACID 事务的 {@link PersistenceTransactionExecutor} 实现。
 *
 * <p>PostgreSQL / MySQL 在单机与集群模式下均支持原生本地事务，无需按部署模式降级关闭。</p>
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
        transactionTemplate.executeWithoutResult(status -> action.run());
    }

    @Override
    public boolean isTransactionsEnabled() {
        return true;
    }
}
