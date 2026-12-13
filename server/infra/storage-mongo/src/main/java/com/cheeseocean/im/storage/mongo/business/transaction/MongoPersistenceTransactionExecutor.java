package com.cheeseocean.im.storage.mongo.business.transaction;

import com.cheeseocean.im.common.core.business.transaction.PersistenceTransactionExecutor;
import com.mongodb.MongoException;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;

/**
 * MongoDB 事务执行器。
 *
 * <p>all-in-one 默认不要求单机 Mongo 以副本集启动，因此直接执行操作；
 * cluster 默认通过 {@link TransactionTemplate} 包裹操作，保证多文档写入原子提交，
 * 并对 {@code TransientTransactionError} / {@code UnknownTransactionCommitResult} 执行有界退避重试。</p>
 *
 * @author xxxcrel
 */
public class MongoPersistenceTransactionExecutor implements PersistenceTransactionExecutor {

    private static final int MAX_TRANSIENT_RETRIES = 3;
    private static final long BASE_RETRY_BACKOFF_MS = 15L;

    private final TransactionTemplate transactionTemplate;
    private final boolean transactionsEnabled;

    public MongoPersistenceTransactionExecutor(
            TransactionTemplate transactionTemplate,
            boolean transactionsEnabled) {
        this.transactionTemplate = transactionsEnabled
                ? Objects.requireNonNull(transactionTemplate, "transactionTemplate")
                : transactionTemplate;
        this.transactionsEnabled = transactionsEnabled;
    }

    @Override
    public void execute(Runnable action) {
        Objects.requireNonNull(action, "action");
        if (!transactionsEnabled) {
            action.run();
            return;
        }
        int attempt = 0;
        while (true) {
            try {
                transactionTemplate.executeWithoutResult(status -> action.run());
                return;
            } catch (RuntimeException exception) {
                attempt++;
                if (attempt > MAX_TRANSIENT_RETRIES || !isTransientMongoTransactionError(exception)) {
                    throw exception;
                }
                sleepBackoff(attempt);
            }
        }
    }

    @Override
    public boolean isTransactionsEnabled() {
        return transactionsEnabled;
    }

    static boolean isTransientMongoTransactionError(Throwable throwable) {
        Throwable cursor = throwable;
        while (cursor != null) {
            if (cursor instanceof MongoException mongoException
                    && (mongoException.hasErrorLabel(MongoException.TRANSIENT_TRANSACTION_ERROR_LABEL)
                    || mongoException.hasErrorLabel(MongoException.UNKNOWN_TRANSACTION_COMMIT_RESULT_LABEL))) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    private static void sleepBackoff(int attempt) {
        long base = BASE_RETRY_BACKOFF_MS << Math.min(attempt - 1, 3);
        long jitter = ThreadLocalRandom.current().nextLong(base / 2L + 1L);
        try {
            Thread.sleep(base + jitter);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
