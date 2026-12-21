package com.cheeseocean.im.postbook.service.conversation;

import com.cheeseocean.im.common.core.business.repository.DeviceConversationDeliveryRepository;
import com.cheeseocean.im.common.core.business.repository.DeviceConversationDeliveryRepository.DeliveredSeqUpdate;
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
    void mongoLongFailureShouldKeepCapacityBoundedAndFailExplicitlyWhenBothQueuesAreFull() {
        DeviceConversationDeliveryRepository repository = mock(DeviceConversationDeliveryRepository.class);
        doThrow(new IllegalStateException("mongo unavailable")).when(repository)
                .updateDeliveredSeq("u2", "ios-1", "c3", 3L);
        DeliverySeqPersistenceWriter writer = new DeliverySeqPersistenceWriter(repository, 1, 1, false);

        writer.enqueue("u2", "ios-1", "c1", 1L);
        writer.enqueue("u2", "ios-1", "c2", 2L);

        assertThrows(IllegalStateException.class,
                () -> writer.enqueue("u2", "ios-1", "c3", 3L));
        assertEquals(1, writer.pendingRetryCount());
        writer.shutdown();
    }

    @Test
    void mongoFailureShouldEnterFiniteRetryQueueInsteadOfBeingSwallowed() {
        DeviceConversationDeliveryRepository repository = mock(DeviceConversationDeliveryRepository.class);
        doThrow(new IllegalStateException("mongo unavailable")).when(repository)
                .updateDeliveredSeqBatch(anyList());
        DeliverySeqPersistenceWriter writer = new DeliverySeqPersistenceWriter(repository, 1, 20_000, false);

        writer.persist(List.of(new DeliverySeqPersistenceWriter.Entry("u2", "ios-1", "s:u1:u2", 9L, 0)));

        assertEquals(1, writer.pendingRetryCount());
    }

    @Test
    @SuppressWarnings("unchecked")
    void shutdownShouldAggregateMaxPerDeviceConversationIntoSingleBatchAcrossMultiWorkers() {
        DeviceConversationDeliveryRepository repository = mock(DeviceConversationDeliveryRepository.class);
        DeliverySeqPersistenceWriter writer = new DeliverySeqPersistenceWriter(repository, 4, 16, false);

        assertEquals(writer.bucketIndex("u1"), writer.bucketIndex("u1"));
        writer.enqueue("u1", "ios-1", "s:u1:u2", 4L);
        writer.enqueue("u1", "ios-1", "s:u1:u2", 9L);
        writer.enqueue("u2", "android-1", "g:crew", 20L);
        writer.shutdown();

        ArgumentCaptor<List<DeliveredSeqUpdate>> captor = ArgumentCaptor.forClass(List.class);
        verify(repository).updateDeliveredSeqBatch(captor.capture());
        assertEquals(Set.of(
                new DeliveredSeqUpdate("u1", "ios-1", "s:u1:u2", 9L),
                new DeliveredSeqUpdate("u2", "android-1", "g:crew", 20L)
        ), Set.copyOf(captor.getValue()));
    }
}
