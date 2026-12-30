package com.cheeseocean.im.postbook.postbox;

import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository;
import com.cheeseocean.im.common.core.business.repository.UserConversationSyncPointRepository.DeliveredSeqUpdate;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * @author xxxcrel
 */
class DeliverySeqPersistenceWriterTest {
    @Test
    void storageLongFailureShouldKeepCapacityBoundedAndFailExplicitlyWhenBothQueuesAreFull() {
        UserConversationSyncPointRepository repository = mock(UserConversationSyncPointRepository.class);
        doThrow(new IllegalStateException("db unavailable")).when(repository)
                .updateDeliveredSeqBatch(List.of(new DeliveredSeqUpdate("u2", "c3", 3L)));
        DeliverySeqPersistenceWriter writer = new DeliverySeqPersistenceWriter(repository, 1, 1, false);

        writer.enqueue("u2", "c1", 1L);
        writer.enqueue("u2", "c2", 2L);

        assertThrows(IllegalStateException.class,
                () -> writer.enqueue("u2", "c3", 3L));
        assertEquals(1, writer.pendingRetryCount());
        writer.shutdown();
    }

    @Test
    void storageFailureShouldEnterFiniteRetryQueueInsteadOfBeingSwallowed() {
        UserConversationSyncPointRepository repository = mock(UserConversationSyncPointRepository.class);
        doThrow(new IllegalStateException("db unavailable")).when(repository)
                .updateDeliveredSeqBatch(anyList());
        DeliverySeqPersistenceWriter writer = new DeliverySeqPersistenceWriter(repository, 1, 20_000, false);

        writer.persist(List.of(new DeliverySeqPersistenceWriter.Entry("u2", "s:u1:u2", 9L, 0)));

        assertEquals(1, writer.pendingRetryCount());
    }

    @Test
    @SuppressWarnings("unchecked")
    void shutdownShouldAggregateMaxPerUserConversationIntoSingleBatchAcrossMultiWorkers() {
        UserConversationSyncPointRepository repository = mock(UserConversationSyncPointRepository.class);
        DeliverySeqPersistenceWriter writer = new DeliverySeqPersistenceWriter(repository, 4, 16, false);

        assertEquals(writer.bucketIndex("u1"), writer.bucketIndex("u1"));
        writer.enqueue("u1", "s:u1:u2", 4L);
        writer.enqueue("u1", "s:u1:u2", 9L);
        writer.enqueue("u2", "g:crew", 20L);
        writer.shutdown();

        ArgumentCaptor<List<DeliveredSeqUpdate>> captor = ArgumentCaptor.forClass(List.class);
        verify(repository).updateDeliveredSeqBatch(captor.capture());
        assertEquals(Set.of(
                new DeliveredSeqUpdate("u1", "s:u1:u2", 9L),
                new DeliveredSeqUpdate("u2", "g:crew", 20L)
        ), Set.copyOf(captor.getValue()));
    }
}
