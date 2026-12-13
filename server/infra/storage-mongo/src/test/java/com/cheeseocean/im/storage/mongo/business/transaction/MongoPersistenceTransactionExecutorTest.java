package com.cheeseocean.im.storage.mongo.business.transaction;

import com.mongodb.MongoException;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionCallbackWithoutResult;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/**
 * 验证 Mongo 事务执行器对 TransientTransactionError 的有界退避重试行为。
 *
 * @author xxxcrel
 */
class MongoPersistenceTransactionExecutorTest {

    @Test
    void shouldRetryTransientTransactionErrorAndSucceed() {
        TransactionTemplate template = mock(TransactionTemplate.class);
        AtomicInteger attempts = new AtomicInteger();
        doAnswer(invocation -> {
            int current = attempts.incrementAndGet();
            if (current < 3) {
                MongoException transientEx = new MongoException("write conflict");
                transientEx.addLabel(MongoException.TRANSIENT_TRANSACTION_ERROR_LABEL);
                throw transientEx;
            }
            return null;
        }).when(template).executeWithoutResult(any());

        MongoPersistenceTransactionExecutor executor = new MongoPersistenceTransactionExecutor(template, true);
        executor.execute(() -> {
        });

        assertEquals(3, attempts.get());
    }

    @Test
    void shouldNotRetryNonTransientException() {
        TransactionTemplate template = mock(TransactionTemplate.class);
        AtomicInteger attempts = new AtomicInteger();
        doAnswer(invocation -> {
            attempts.incrementAndGet();
            throw new IllegalArgumentException("bad input");
        }).when(template).executeWithoutResult(any());

        MongoPersistenceTransactionExecutor executor = new MongoPersistenceTransactionExecutor(template, true);
        assertThrows(IllegalArgumentException.class, () -> executor.execute(() -> {
        }));

        assertEquals(1, attempts.get());
    }
}
