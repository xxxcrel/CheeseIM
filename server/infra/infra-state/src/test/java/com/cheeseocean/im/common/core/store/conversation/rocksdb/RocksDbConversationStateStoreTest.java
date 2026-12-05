package com.cheeseocean.im.common.core.store.conversation.rocksdb;

import com.cheeseocean.im.common.core.store.conversation.ConversationStateStore;
import com.cheeseocean.im.common.core.util.ObjectMapperFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RocksDbConversationStateStoreTest {

    @TempDir
    Path dataDirectory;

    @Test
    void advanceReadStateShouldNeverMoveCursorBackwardsAndPreserveExactUnread() {
        RocksDbConversationStateStore store = store();
        store.setUserMaxSeq("u1", "g:crew", 10L);
        ConversationStateStore.ReadState first = store.advanceReadState("u1", "g:crew", 8L, 0L, 10L, 1);
        ConversationStateStore.ReadState stale = store.advanceReadState("u1", "g:crew", 5L, 0L, 10L);

        assertTrue(first.changed());
        assertEquals(8L, first.readSeq());
        assertEquals(1, first.unread());
        assertEquals(8L, stale.readSeq());
        assertEquals(1, stale.unread());
        assertFalse(stale.changed());
    }

    @Test
    void advanceReadStateAndSeqAwareAdvanceShouldRemainConsistentUnderConcurrency() throws Exception {
        RocksDbConversationStateStore store = store();
        store.setUserMaxSeq("u1", "g:crew", 10L);
        store.setUnread("u1", "g:crew", 3);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        executor.submit(() -> {
            await(start);
            store.advanceReadState("u1", "g:crew", 10L, 0L, 10L);
        });
        executor.submit(() -> {
            await(start);
            store.advanceUserMaxSeq("u1", "g:crew", 11L, 11L, List.of(11L));
        });
        start.countDown();
        executor.shutdown();
        assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));

        assertEquals(10L, store.getUserReadSeq("u1", "g:crew"));
        assertEquals(11L, store.getUserMaxSeq("u1", "g:crew"));
        // 并发顺序下未读要么精确为 1，要么被主动失效（null）交由冷读按历史精确回算，绝不残留旧值 3 或 4。
        Integer unread = store.getUnreadOrNull("u1", "g:crew");
        assertTrue(unread == null || unread == 1);
    }

    @Test
    void seqAwareAdvanceShouldPreventDoubleCountingOnDuplicateAndPartialBatchReplay() {
        RocksDbConversationStateStore store = store();

        store.advanceUserMaxSeq("u1", "s:u1:u2", 2L, 1L, List.of(1L, 2L));
        assertEquals(2L, store.getUserMaxSeq("u1", "s:u1:u2"));
        assertEquals(2, store.getUnreadOrNull("u1", "s:u1:u2"));

        // 完全重复消费不重复计数。
        store.advanceUserMaxSeq("u1", "s:u1:u2", 2L, 1L, List.of(1L, 2L));
        assertEquals(2, store.getUnreadOrNull("u1", "s:u1:u2"));

        // 部分重叠批重放仅统计 seq > 2 的新消息。
        store.advanceUserMaxSeq("u1", "s:u1:u2", 3L, 1L, List.of(1L, 2L, 3L));
        assertEquals(3L, store.getUserMaxSeq("u1", "s:u1:u2"));
        assertEquals(3, store.getUnreadOrNull("u1", "s:u1:u2"));

        // 自己发的消息推进 maxSeq 但不增加未读。
        store.advanceUserMaxSeq("u1", "s:u1:u2", 4L, 4L, List.of());
        assertEquals(4L, store.getUserMaxSeq("u1", "s:u1:u2"));
        assertEquals(3, store.getUnreadOrNull("u1", "s:u1:u2"));
    }

    @Test
    void coldCacheAdvanceAboveSeqOneShouldStayUnsetUntilExactWarmSucceeds() {
        RocksDbConversationStateStore store = store();

        // 缓存冷启动收到 seq 5..6：不得把未读伪造为 2，应保留空值交由历史精确回算。
        store.advanceUserMaxSeq("u1", "g:crew", 6L, 5L, List.of(5L, 6L));
        assertEquals(6L, store.getUserMaxSeq("u1", "g:crew"));
        assertNull(store.getUnreadOrNull("u1", "g:crew"));

        // 按历史回算精确值 4 后安全回填。
        store.warmUnreadState("u1", "g:crew", 6L, 2L, 4);
        assertEquals(4, store.getUnreadOrNull("u1", "g:crew"));

        // 并发推进到 seq 7 后，旧快照回填不得覆盖新状态。
        store.advanceUserMaxSeq("u1", "g:crew", 7L, 7L, List.of(7L));
        store.warmUnreadState("u1", "g:crew", 6L, 2L, 4);
        assertEquals(5, store.getUnreadOrNull("u1", "g:crew"));
    }

    @Test
    void partialReadShouldInvalidateUnreadWhenConcurrentMessageAdvancedMaxSeq() {
        RocksDbConversationStateStore store = store();
        store.advanceUserMaxSeq("u1", "g:crew", 11L, 1L, List.of(1L, 2L, 11L));

        ConversationStateStore.ReadState result = store.advanceReadState("u1", "g:crew", 8L, 0L, 10L, 1);

        assertTrue(result.changed());
        assertEquals(8L, result.readSeq());
        assertNull(store.getUnreadOrNull("u1", "g:crew"));
    }

    private RocksDbConversationStateStore store() {
        return new RocksDbConversationStateStore(dataDirectory, ObjectMapperFactory.createDefaultMapper());
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}

