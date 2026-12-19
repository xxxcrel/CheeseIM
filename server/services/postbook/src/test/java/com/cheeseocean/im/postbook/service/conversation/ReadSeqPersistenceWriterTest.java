package com.cheeseocean.im.postbook.service.conversation;

import com.cheeseocean.im.common.core.business.repository.UserConversationRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

/**
 * @author xxxcrel
 */
class ReadSeqPersistenceWriterTest {

    @Test
    @SuppressWarnings("unchecked")
    void shutdownShouldPersistAggregatedMaxReadSeqFromAllBucketsViaBatch() {
        UserConversationSyncPointRepository offsetRepository = mock(UserConversationSyncPointRepository.class);
        UserConversationRepository stateRepository = mock(UserConversationRepository.class);
        ReadSeqPersistenceWriter writer = new ReadSeqPersistenceWriter(
                offsetRepository,
                stateRepository,
                2,
                16,
                false);

        writer.enqueue("u1", "s:u1:u2", 3L);
        writer.enqueue("u1", "s:u1:u2", 7L);
        writer.enqueue("u1", "s:u1:u2", 5L);
        writer.enqueue("u2", "s:u2:u3", 9L);
        writer.shutdown();

        ArgumentCaptor<List<UserConversationSyncPointRepository.ReadSeqUpdate>> readCaptor =
                ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<List<UserConversationRepository.ConversationKey>> keyCaptor =
                ArgumentCaptor.forClass(List.class);
        verify(offsetRepository).updateReadSeqBatch(readCaptor.capture());
        verify(stateRepository).resetUnreadCountBatch(keyCaptor.capture());

        assertEquals(Set.of(
                new UserConversationSyncPointRepository.ReadSeqUpdate("u1", "s:u1:u2", 7L),
                new UserConversationSyncPointRepository.ReadSeqUpdate("u2", "s:u2:u3", 9L)
        ), Set.copyOf(readCaptor.getValue()));
        assertEquals(Set.of(
                new UserConversationRepository.ConversationKey("u1", "s:u1:u2"),
                new UserConversationRepository.ConversationKey("u2", "s:u2:u3")
        ), Set.copyOf(keyCaptor.getValue()));
    }

    @Test
    void bucketIndexShouldRouteSameUserToSameWorker() {
        ReadSeqPersistenceWriter writer = new ReadSeqPersistenceWriter(
                mock(UserConversationSyncPointRepository.class),
                mock(UserConversationRepository.class),
                4,
                16,
                false);

        int first = writer.bucketIndex("u100");
        int second = writer.bucketIndex("u100");

        writer.shutdown();

        assertEquals(first, second);
    }

    @Test
    void mongoLongFailureShouldKeepCapacityBoundedAndFailExplicitlyWhenBothQueuesAreFull() {
        UserConversationSyncPointRepository repository = mock(UserConversationSyncPointRepository.class);
        doThrow(new IllegalStateException("mongo unavailable"))
                .when(repository).updateReadSeq("u1", "c3", 3L);
        ReadSeqPersistenceWriter writer = new ReadSeqPersistenceWriter(
                repository,
                mock(UserConversationRepository.class),
                1,
                1,
                false);

        writer.enqueue("u1", "c1", 1L);
        writer.enqueue("u1", "c2", 2L);
        assertThrows(IllegalStateException.class, () -> writer.enqueue("u1", "c3", 3L));

        assertEquals(2L, writer.stats().accepted());
        assertEquals(1L, writer.stats().overflowFallbacks());
        assertEquals(1L, writer.stats().exhaustedFailures());
        writer.shutdown();
    }

    @Test
    void mongoFailureShouldKeepRetryingInsteadOfPermanentlyDropping() {
        UserConversationSyncPointRepository offsetRepository = mock(UserConversationSyncPointRepository.class);
        doThrow(new IllegalStateException("mongo unavailable"))
                .when(offsetRepository).updateReadSeqBatch(anyList());
        ReadSeqPersistenceWriter writer = new ReadSeqPersistenceWriter(
                offsetRepository, mock(UserConversationRepository.class), 1, 8, true);

        writer.enqueue("u1", "c1", 9L);

        verify(offsetRepository, timeout(3000).atLeast(4))
                .updateReadSeqBatch(List.of(new UserConversationSyncPointRepository.ReadSeqUpdate("u1", "c1", 9L)));
        assertTrue(writer.stats().retryScheduled() >= 3L);
        assertEquals(0L, writer.stats().exhaustedFailures());
        writer.shutdown();
    }

    @Test
    void partialReadShouldPersistReadSeqWithoutResettingConversationUnreadCount() {
        UserConversationSyncPointRepository offsetRepository = mock(UserConversationSyncPointRepository.class);
        UserConversationRepository stateRepository = mock(UserConversationRepository.class);
        ReadSeqPersistenceWriter writer = new ReadSeqPersistenceWriter(
                offsetRepository, stateRepository, 1, 8, false);

        writer.enqueue("u1", "s:u1:u2", 5L, false);
        writer.shutdown();

        verify(offsetRepository).updateReadSeqBatch(
                List.of(new UserConversationSyncPointRepository.ReadSeqUpdate("u1", "s:u1:u2", 5L)));
        Mockito.verifyNoInteractions(stateRepository);
    }
}

