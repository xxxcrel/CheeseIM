package com.cheeseocean.im.infra.queue.kafka;

import com.cheeseocean.im.common.core.queue.KeyedMessage;
import com.cheeseocean.im.common.core.queue.NonRetryableQueueFailure;
import com.cheeseocean.im.infra.queue.config.QueueProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.producer.MockProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.springframework.boot.kafka.autoconfigure.KafkaProperties;
import org.springframework.kafka.KafkaException;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.kafka.listener.BatchListenerFailedException;
import org.springframework.kafka.listener.ConcurrentMessageListenerContainer;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.kafka.support.SendResult;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.util.backoff.FixedBackOff;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isA;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * @author xxxcrel
 */
class KafkaQueueAdapterTest {

    @Test
    void shouldCommitSingleSendWithRealTransactionalTemplateOutsideAnyTransaction() {
        MockProducer<String, byte[]> producer = new MockProducer<>(true, null,
                new StringSerializer(), new ByteArraySerializer());
        producer.initTransactions();
        ProducerFactory<String, byte[]> factory = mock();
        when(factory.transactionCapable()).thenReturn(true);
        when(factory.createProducer(null)).thenReturn(producer);
        KafkaTemplate<String, byte[]> template = new KafkaTemplate<>(factory);

        new KafkaQueueAdapter(template, new ObjectMapper(), new KafkaProperties())
                .send("topic", "key", new byte[]{1});

        assertThat(producer.transactionCommitted()).isTrue();
        assertThat(producer.history()).hasSize(1);
        assertThat(producer.history().get(0).key()).isEqualTo("key");
    }

    @Test
    void shouldRequireCommittedRecordsForSingleAndBatchConsumers() {
        KafkaProperties properties = new KafkaProperties();
        properties.getConsumer().getProperties().put("isolation.level", "read_uncommitted");
        KafkaTemplate<String, byte[]> template = mock();
        KafkaQueueAdapter adapter = new KafkaQueueAdapter(template, new ObjectMapper(), properties);
        DefaultKafkaConsumerFactory<String, byte[]> single =
                ReflectionTestUtils.invokeMethod(adapter, "consumerFactory", "group");
        DefaultKafkaConsumerFactory<String, byte[]> batch =
                ReflectionTestUtils.invokeMethod(adapter, "consumerFactory", "group", 50, 0L);

        assertThat(single).isNotNull();
        assertThat(batch).isNotNull();
        assertThat(single.getConfigurationProperties())
                .containsEntry("isolation.level", "read_committed")
                .containsEntry("enable.auto.commit", false);
        assertThat(batch.getConfigurationProperties())
                .containsEntry("isolation.level", "read_committed")
                .containsEntry("max.poll.records", 50);

        DefaultKafkaConsumerFactory<String, byte[]> coalesced =
                ReflectionTestUtils.invokeMethod(adapter, "consumerFactory", "group", 200, 15L);
        assertThat(coalesced).isNotNull();
        assertThat(coalesced.getConfigurationProperties())
                .containsEntry("max.poll.records", 200)
                .containsEntry("fetch.min.bytes", 32 * 1024)
                .containsEntry("fetch.max.wait.ms", 15);

        DefaultKafkaConsumerFactory<String, byte[]> lowLatency =
                ReflectionTestUtils.invokeMethod(adapter, "consumerFactory", "group", 200, 2L);
        assertThat(lowLatency).isNotNull();
        assertThat(lowLatency.getConfigurationProperties())
                .containsEntry("fetch.min.bytes", 4 * 1024)
                .containsEntry("fetch.max.wait.ms", 2);
    }

    @Test
    void shouldWaitForBrokerAcknowledgment() {
        KafkaTemplate<String, byte[]> template = mock();
        CompletableFuture<SendResult<String, byte[]>> result = new CompletableFuture<>();
        when(template.send("topic", "key", new byte[]{1})).thenReturn(result);
        KafkaQueueAdapter adapter = adapter(template);

        CompletableFuture<Void> sending = CompletableFuture.runAsync(
                () -> adapter.send("topic", "key", new byte[]{1}));
        assertThat(sending).isNotDone();

        SendResult<String, byte[]> sendResult = mock();
        result.complete(sendResult);
        sending.join();
        verify(template).executeInTransaction(any());
    }

    @Test
    void shouldExposeAsynchronousBrokerFailure() {
        KafkaTemplate<String, byte[]> template = mock();
        CompletableFuture<SendResult<String, byte[]>> result = new CompletableFuture<>();
        result.completeExceptionally(new IllegalStateException("broker unavailable"));
        when(template.send("topic", "key", new byte[]{1})).thenReturn(result);

        assertThatThrownBy(() -> adapter(template).send("topic", "key", new byte[]{1}))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("broker rejected")
                .hasRootCauseMessage("broker unavailable");
    }

    @Test
    void shouldExposeTransactionCommitFailureAfterBrokerAcknowledgment() {
        KafkaTemplate<String, byte[]> template = mock();
        KafkaQueueAdapter adapter = adapter(template);
        SendResult<String, byte[]> sendResult = mock();
        when(template.send("topic", "key", new byte[]{1}))
                .thenReturn(CompletableFuture.completedFuture(sendResult));
        doAnswer(invocation -> {
            KafkaOperations.OperationsCallback<String, byte[], Object> callback =
                    invocation.getArgument(0);
            callback.doInOperations(template);
            throw new IllegalStateException("commit failed");
        }).when(template).executeInTransaction(any());

        assertThatThrownBy(() -> adapter.send("topic", "key", new byte[]{1}))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("commit failed");
    }

    @Test
    void shouldWaitForEveryMessageInBatch() {
        KafkaTemplate<String, byte[]> template = mock();
        SendResult<String, byte[]> sendResult1 = mock();
        SendResult<String, byte[]> sendResult2 = mock();
        when(template.send("topic", "k1", new byte[]{1}))
                .thenReturn(CompletableFuture.completedFuture(sendResult1));
        when(template.send("topic", "k2", new byte[]{2}))
                .thenReturn(CompletableFuture.completedFuture(sendResult2));

        adapter(template).sendBatch("topic", List.of(
                new KeyedMessage<>("k1", new byte[]{1}),
                new KeyedMessage<>("k2", new byte[]{2})));

        verify(template).send("topic", "k1", new byte[]{1});
        verify(template).send("topic", "k2", new byte[]{2});
        verify(template).executeInTransaction(any());
    }

    @Test
    void shouldFailWholeTransactionWhenAnyBatchRecordIsRejected() {
        KafkaTemplate<String, byte[]> template = mock();
        SendResult<String, byte[]> sendResult = mock();
        when(template.send("topic", "k1", new byte[]{1}))
                .thenReturn(CompletableFuture.completedFuture(sendResult));
        CompletableFuture<SendResult<String, byte[]>> rejected = new CompletableFuture<>();
        rejected.completeExceptionally(new IllegalStateException("second rejected"));
        when(template.send("topic", "k2", new byte[]{2})).thenReturn(rejected);

        assertThatThrownBy(() -> adapter(template).sendBatch("topic", List.of(
                new KeyedMessage<>("k1", new byte[]{1}),
                new KeyedMessage<>("k2", new byte[]{2}))))
                .isInstanceOf(IllegalStateException.class)
                .hasRootCauseMessage("second rejected");

        verify(template).executeInTransaction(any());
    }

    @Test
    void shouldCommitOnlyAfterEachRecordHandlerReturns() {
        ContainerProperties properties = new ContainerProperties("topic");
        KafkaTemplate<String, byte[]> template = mock();

        adapter(template).configureReliableAcknowledgment(properties);

        assertThat(properties.getAckMode())
                .isEqualTo(ContainerProperties.AckMode.RECORD);
        assertThat(properties.isSyncCommits()).isTrue();
    }

    @Test
    void shouldInstallRetryAndDltHandlerForConsumers() {
        ConcurrentMessageListenerContainer<String, byte[]> container = mock();
        KafkaTemplate<String, byte[]> template = mock();

        adapter(template).configureFailureHandling(container);

        verify(container).setCommonErrorHandler(isA(DefaultErrorHandler.class));
    }

    @Test
    void shouldRouteFailedSingleAndBatchRecordsToSourceTopicDltPartition() {
        KafkaTemplate<String, byte[]> template = mock();
        KafkaQueueAdapter adapter = adapter(template);
        ConsumerRecord<String, byte[]> single =
                new ConsumerRecord<>("ingress", 2, 1L, "k", new byte[]{1});
        ConsumerRecord<String, byte[]> batchRecord =
                new ConsumerRecord<>("delivery", 4, 2L, "k", new byte[]{2});

        assertThat(adapter.dltDestination(single, new IllegalStateException()))
                .isEqualTo(new TopicPartition("ingress.DLT", 2));
        assertThat(adapter.dltDestination(batchRecord, new IllegalStateException()))
                .isEqualTo(new TopicPartition("delivery.DLT", 4));
        assertThat(adapter.createErrorHandler()).isInstanceOf(DefaultErrorHandler.class);
    }

    @Test
    void shouldPublishFailedSingleRecordToDltBeforeRecovery() {
        KafkaTemplate<String, byte[]> template = mock();
        SendResult<String, byte[]> sendResult = mock();
        when(template.send(ArgumentMatchers.<ProducerRecord<String, byte[]>>any()))
                .thenReturn(CompletableFuture.completedFuture(sendResult));
        KafkaQueueAdapter adapter = adapter(template);
        DefaultErrorHandler handler = adapter.createErrorHandler(new FixedBackOff(0, 0));
        ConsumerRecord<String, byte[]> record =
                new ConsumerRecord<>("ingress", 1, 3L, "k", new byte[]{1});

        boolean recovered = handler.handleOne(new IllegalStateException("poison"), record,
                mock(Consumer.class),
                mock(MessageListenerContainer.class));

        assertThat(recovered).isTrue();
        ArgumentCaptor<ProducerRecord<String, byte[]>> captor = ArgumentCaptor.captor();
        verify(template).send(captor.capture());
        assertThat(captor.getValue().topic()).isEqualTo("ingress.DLT");
    }

    @Test
    void shouldPublishEveryFailedBatchRecordToDlt() {
        KafkaTemplate<String, byte[]> template = mock();
        SendResult<String, byte[]> sendResult = mock();
        when(template.send(ArgumentMatchers.<ProducerRecord<String, byte[]>>any()))
                .thenReturn(CompletableFuture.completedFuture(sendResult));
        DefaultErrorHandler handler = adapter(template)
                .createErrorHandler(new FixedBackOff(0, 0));
        TopicPartition partition = new TopicPartition("delivery", 0);
        List<ConsumerRecord<String, byte[]>> records = List.of(
                new ConsumerRecord<>("delivery", 0, 1L, "k1", new byte[]{1}),
                new ConsumerRecord<>("delivery", 0, 2L, "k2", new byte[]{2}));
        ConsumerRecords<String, byte[]> batch =
                new ConsumerRecords<>(Map.of(partition, records), Map.of());
        MessageListenerContainer container = mock();
        when(container.getContainerProperties()).thenReturn(new ContainerProperties("delivery"));

        handler.handleBatch(new IllegalStateException("batch poison"), batch,
                mock(Consumer.class), container, () -> { });

        ArgumentCaptor<ProducerRecord<String, byte[]>> captor = ArgumentCaptor.captor();
        verify(template, times(2)).send(captor.capture());
        assertThat(captor.getAllValues())
                .allMatch(record -> record.topic().equals("delivery.DLT"));
    }

    @Test
    void shouldBypassTransactionCoordinatorAndSupportBatchAckWhenConfigured() {
        KafkaTemplate<String, byte[]> template = mock();
        SendResult<String, byte[]> sendResult1 = mock();
        SendResult<String, byte[]> sendResult2 = mock();
        when(template.send("topic", "k1", new byte[]{1}))
                .thenReturn(CompletableFuture.completedFuture(sendResult1));
        when(template.send("topic", "k2", new byte[]{2}))
                .thenReturn(CompletableFuture.completedFuture(sendResult2));

        QueueProperties queueProps = new QueueProperties();
        queueProps.getKafka().setTransactionalSend(false);
        queueProps.getKafka().setSingleConsumerAckMode("BATCH");

        KafkaQueueAdapter adapter = new KafkaQueueAdapter(template, new ObjectMapper(), new KafkaProperties(), queueProps);
        adapter.send("topic", "k1", new byte[]{1});
        adapter.sendBatch("topic", List.of(
                new KeyedMessage<>("k1", new byte[]{1}),
                new KeyedMessage<>("k2", new byte[]{2})));

        verify(template, never()).executeInTransaction(any());
        verify(template, times(2)).send("topic", "k1", new byte[]{1});
        verify(template, times(1)).send("topic", "k2", new byte[]{2});

        ContainerProperties containerProps = new ContainerProperties("topic");
        adapter.configureReliableAcknowledgment(containerProps);
        assertThat(containerProps.getAckMode())
                .isEqualTo(ContainerProperties.AckMode.BATCH);
        assertThat(containerProps.isSyncCommits()).isTrue();
    }

    @Test
    void shouldPublishAsynchronouslyWithoutBlockingWhenNonTransactional() {
        KafkaTemplate<String, byte[]> template = mock();
        CompletableFuture<SendResult<String, byte[]>> brokerFuture = new CompletableFuture<>();
        when(template.send("ingress", "s:u1:u2", new byte[]{9})).thenReturn(brokerFuture);

        QueueProperties queueProps = new QueueProperties();
        queueProps.getKafka().setTransactionalSend(false);
        KafkaQueueAdapter adapter = new KafkaQueueAdapter(template, new ObjectMapper(), new KafkaProperties(), queueProps);

        CompletableFuture<Void> publishFuture = adapter.sendAsync("ingress", "s:u1:u2", new byte[]{9});
        assertThat(publishFuture).isNotDone();
        verify(template, never()).executeInTransaction(any());

        SendResult<String, byte[]> sendResult = mock();
        brokerFuture.complete(sendResult);
        assertThat(publishFuture).isCompleted();
    }

    @Test
    void shouldFailAsyncFutureWhenBrokerRejectsRecord() {
        KafkaTemplate<String, byte[]> template = mock();
        CompletableFuture<SendResult<String, byte[]>> brokerFuture = new CompletableFuture<>();
        when(template.send("ingress", "s:u1:u2", new byte[]{9})).thenReturn(brokerFuture);

        QueueProperties queueProps = new QueueProperties();
        queueProps.getKafka().setTransactionalSend(false);
        KafkaQueueAdapter adapter = new KafkaQueueAdapter(template, new ObjectMapper(), new KafkaProperties(), queueProps);

        CompletableFuture<Void> publishFuture = adapter.sendAsync("ingress", "s:u1:u2", new byte[]{9});
        brokerFuture.completeExceptionally(new IllegalStateException("broker down"));

        assertThatThrownBy(publishFuture::join)
                .hasCauseInstanceOf(IllegalStateException.class)
                .hasRootCauseMessage("broker down");
    }

    @Test
    void shouldIsolateSingleIndexedBatchFailureToDltWithoutPoisoningPrecedingHealthyRecords() {
        KafkaTemplate<String, byte[]> template = mock();
        SendResult<String, byte[]> sendResult = mock();
        when(template.send(ArgumentMatchers.<ProducerRecord<String, byte[]>>any()))
                .thenReturn(CompletableFuture.completedFuture(sendResult));
        DefaultErrorHandler handler = adapter(template)
                .createErrorHandler(new FixedBackOff(0, 0));
        TopicPartition partition = new TopicPartition("ingress", 0);
        List<ConsumerRecord<String, byte[]>> records = List.of(
                new ConsumerRecord<>("ingress", 0, 10L, "k1", new byte[]{1}),
                new ConsumerRecord<>("ingress", 0, 11L, "k2", new byte[]{2}),
                new ConsumerRecord<>("ingress", 0, 12L, "k3", new byte[]{3}));
        ConsumerRecords<String, byte[]> batch =
                new ConsumerRecords<>(Map.of(partition, records), Map.of());
        MessageListenerContainer container = mock();
        when(container.getContainerProperties()).thenReturn(new ContainerProperties("ingress"));

        BatchListenerFailedException indexedFailure =
                new BatchListenerFailedException("bad record at index 1", 1);
        Consumer<?, ?> consumer = mock(Consumer.class);

        // Spring Kafka 恢复单条失败记录（index=1）至 DLT 后，对后续未消费记录（offset=12）执行 seek 并抛出 Seek 信号。
        assertThatThrownBy(() -> handler.handleBatch(indexedFailure, batch, consumer, container, () -> { }))
                .isInstanceOf(KafkaException.class);

        ArgumentCaptor<ProducerRecord<String, byte[]>> captor = ArgumentCaptor.captor();
        verify(template, times(1)).send(captor.capture());
        assertThat(captor.getValue().topic()).isEqualTo("ingress.DLT");
        assertThat(captor.getValue().key()).isEqualTo("k2");
        verify(consumer).seek(partition, 12L);
    }

    @Test
    void shouldRouteNonRetryableFailureToDltImmediatelyWithoutBackoff() {
        KafkaTemplate<String, byte[]> template = mock();
        SendResult<String, byte[]> sendResult = mock();
        when(template.send(ArgumentMatchers.<ProducerRecord<String, byte[]>>any()))
                .thenReturn(CompletableFuture.completedFuture(sendResult));
        DefaultErrorHandler handler = adapter(template)
                .createErrorHandler(new FixedBackOff(60_000L, 5L));
        ConsumerRecord<String, byte[]> record =
                new ConsumerRecord<>("offline-push", 0, 7L, "u1", new byte[]{5});

        final class TerminalFailure extends RuntimeException
                implements NonRetryableQueueFailure {
            TerminalFailure() {
                super("terminal bad token");
            }

            @Override
            public boolean isNonRetryable() {
                return true;
            }
        }

        boolean recovered = handler.handleOne(new TerminalFailure(), record,
                mock(Consumer.class), mock(MessageListenerContainer.class));

        assertThat(recovered).isTrue();
        ArgumentCaptor<ProducerRecord<String, byte[]>> captor = ArgumentCaptor.captor();
        verify(template, times(1)).send(captor.capture());
        assertThat(captor.getValue().topic()).isEqualTo("offline-push.DLT");
    }

    private KafkaQueueAdapter adapter(KafkaTemplate<String, byte[]> template) {
        doAnswer(invocation -> {
            KafkaOperations.OperationsCallback<String, byte[], Object> callback =
                    invocation.getArgument(0);
            return callback.doInOperations(template);
        }).when(template).executeInTransaction(any());
        return new KafkaQueueAdapter(template, new ObjectMapper(), new KafkaProperties());
    }
}
