package com.cheeseocean.im.infra.queue.kafka;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.protocol.QueueMessageMapper;
import com.cheeseocean.im.common.core.constants.TopicNames;
import com.cheeseocean.im.common.core.queue.BatchMessageProcessingException;
import com.cheeseocean.im.common.core.queue.KeyedMessage;
import com.cheeseocean.im.common.core.queue.NonRetryableQueueFailure;
import com.cheeseocean.im.common.core.queue.QueueMessageHandler;
import com.cheeseocean.im.infra.queue.config.QueueProperties;
import com.cheeseocean.im.infra.queue.processor.BatchFailureMappingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.consumer.CommitFailedException;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.boot.kafka.autoconfigure.KafkaProperties;
import org.springframework.kafka.KafkaException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.BatchListenerFailedException;
import org.springframework.kafka.listener.BatchMessageListener;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.ListenerExecutionFailedException;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.kafka.support.SendResult;
import org.springframework.util.backoff.FixedBackOff;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A 层单元测试：直接验证 {@link KafkaQueueAdapter} 批解码/异常映射契约、
 * {@link VerifiedDeadLetterPublishingRecoverer} 强 ACK 校验及
 * {@link IngressBatchErrorHandler} 重平衡/回拨失败/分区暂停不变量（不模拟 Spring Kafka 容器循环）。
 */
class KafkaQueueAdapterP001Test {

    private static final String INGRESS_GROUP = "postmaster-ingress";
    private static final String DELIVERY_GROUP = "push-delivery";

    @Test
    void shouldDecodeQueueTimestampInBatch() {
        KafkaTemplate<String, byte[]> template = mock();
        List<Long> received = new CopyOnWriteArrayList<>();
        BatchMessageListener<String, byte[]> listener = captureBatchListener(
                template, TopicNames.INGRESS, INGRESS_GROUP, Message.class,
                batch -> batch.forEach(item -> received.add(item.payload().getGatewayRecvAtMs())));
        Message message = new Message();
        message.setGatewayRecvAtMs(123456789L);
        ConsumerRecord<String, byte[]> current = new ConsumerRecord<>(TopicNames.INGRESS, 0, 1L,
                "key", QueueMessageMapper.toProto(message).toByteArray());
        ConsumerRecord<String, byte[]> legacy = protoRecord(TopicNames.INGRESS, 0, 2L, "key", "legacy");

        listener.onMessage(List.of(current, legacy));

        assertThat(received).containsExactly(123456789L, 0L);
    }

    @Test
    void subscribeBatchShouldExecuteHealthyPrefixThenReportFirstMalformedRecordWithoutEagerDlt() {
        KafkaTemplate<String, byte[]> template = mock();
        List<String> processed = new CopyOnWriteArrayList<>();
        BatchMessageListener<String, byte[]> listener = captureBatchListener(
                template, TopicNames.INGRESS, INGRESS_GROUP, Message.class,
                batch -> batch.forEach(item -> processed.add(item.payload().getServerMsgId())));

        ConsumerRecord<String, byte[]> healthyA = protoRecord(TopicNames.INGRESS, 1, 20L, "k-a", "msg-a");
        ConsumerRecord<String, byte[]> malformed =
                new ConsumerRecord<>(TopicNames.INGRESS, 1, 21L, "k-mal", new byte[]{0x7f, 0x05});
        ConsumerRecord<String, byte[]> trailingB = protoRecord(TopicNames.INGRESS, 1, 22L, "k-b", "msg-b");

        assertThatThrownBy(() -> listener.onMessage(List.of(healthyA, malformed, trailingB)))
                .isInstanceOf(BatchListenerFailedException.class)
                .satisfies(ex -> {
                    BatchListenerFailedException failed = (BatchListenerFailedException) ex;
                    assertThat(failed.getRecord()).isSameAs(malformed);
                    assertThat(IngressBatchErrorHandler.isNonRetryableFailure(failed)).isTrue();
                });

        assertThat(processed).containsExactly("msg-a");
        verify(template, never()).send(ArgumentMatchers.<ProducerRecord<String, byte[]>>any());
    }

    @Test
    void subscribeBatchShouldPrioritizePrefixFailureOverLaterMalformedRecord() {
        KafkaTemplate<String, byte[]> template = mock();
        BatchMessageListener<String, byte[]> listener = captureBatchListener(
                template, TopicNames.INGRESS, INGRESS_GROUP, Message.class,
                batch -> {
                    throw new IllegalStateException("downstream unavailable");
                });

        ConsumerRecord<String, byte[]> healthyA = protoRecord(TopicNames.INGRESS, 0, 10L, "k-a", "msg-a");
        ConsumerRecord<String, byte[]> malformed =
                new ConsumerRecord<>(TopicNames.INGRESS, 0, 11L, "k-mal", new byte[]{0x7f, 0x05});

        assertThatThrownBy(() -> listener.onMessage(List.of(healthyA, malformed)))
                .isInstanceOf(IllegalStateException.class)
                .isNotInstanceOf(BatchListenerFailedException.class)
                .hasCauseInstanceOf(IllegalStateException.class);
        verify(template, never()).send(ArgumentMatchers.<ProducerRecord<String, byte[]>>any());
    }

    @Test
    void subscribeBatchShouldNotClassifyUnexpectedDeserializerErrorAsMalformedPayload() {
        KafkaTemplate<String, byte[]> template = mock();
        ObjectMapper brokenMapper = new ObjectMapper() {
            @Override
            public <T> T readValue(byte[] src, Class<T> valueType) {
                throw new IllegalStateException("mapper runtime bug");
            }
        };
        BatchMessageListener<String, byte[]> listener = captureBatchListener(
                template, brokenMapper, TopicNames.INGRESS, INGRESS_GROUP, String.class, batch -> {
                });

        ConsumerRecord<String, byte[]> record =
                new ConsumerRecord<>(TopicNames.INGRESS, 0, 5L, "k-0", "\"ok\"".getBytes(StandardCharsets.UTF_8));

        assertThatThrownBy(() -> listener.onMessage(List.of(record)))
                .isInstanceOf(IllegalStateException.class)
                .isNotInstanceOf(BatchListenerFailedException.class);
    }

    @Test
    void subscribeBatchShouldRejectOutOfBoundsIndexAndNativeBatchListenerFailedBypass() {
        KafkaTemplate<String, byte[]> template = mock();
        ConsumerRecord<String, byte[]> r0 = protoRecord(TopicNames.INGRESS, 0, 10L, "k-a", "msg-a");
        ConsumerRecord<String, byte[]> r1 = protoRecord(TopicNames.INGRESS, 0, 11L, "k-b", "msg-b");

        BatchMessageListener<String, byte[]> oobListener = captureBatchListener(
                template, TopicNames.INGRESS, INGRESS_GROUP, Message.class,
                batch -> {
                    throw BatchMessageProcessingException.nonRetryable(5, "oob");
                });
        assertThatThrownBy(() -> oobListener.onMessage(List.of(r0, r1)))
                .isInstanceOf(BatchFailureMappingException.class);

        BatchMessageListener<String, byte[]> nativeBypassListener = captureBatchListener(
                template, TopicNames.INGRESS, INGRESS_GROUP, Message.class,
                batch -> {
                    throw new BatchListenerFailedException("direct bypass", 0);
                });
        assertThatThrownBy(() -> nativeBypassListener.onMessage(List.of(r0, r1)))
                .isInstanceOf(BatchFailureMappingException.class);

        BatchMessageListener<String, byte[]> wrappedBypassListener = captureBatchListener(
                template, TopicNames.INGRESS, INGRESS_GROUP, Message.class,
                batch -> {
                    throw BatchMessageProcessingException.nonRetryable(
                            0, "wrapped bypass", new BatchListenerFailedException("inner", 1));
                });
        assertThatThrownBy(() -> wrappedBypassListener.onMessage(List.of(r0, r1)))
                .isInstanceOf(BatchFailureMappingException.class);
    }

    @Test
    void subscribeBatchShouldMapSingleRecordNonRetryableOnNonIngressOnly() {
        KafkaTemplate<String, byte[]> template = mock();
        ConsumerRecord<String, byte[]> r0 =
                new ConsumerRecord<>(TopicNames.OFFLINE_PUSH, 0, 10L, "k-0", new byte[]{1});
        ConsumerRecord<String, byte[]> r1 =
                new ConsumerRecord<>(TopicNames.OFFLINE_PUSH, 0, 11L, "k-1", new byte[]{2});

        BatchMessageListener<String, byte[]> offlineListener = captureBatchListener(
                template, TopicNames.OFFLINE_PUSH, "push-offline", byte[].class,
                batch -> {
                    throw new TerminalFailure("invalid push token");
                });

        // 非 INGRESS 单条批次明确终态失败 -> 直接定位 records[0] 以保留 0 退避快路径。
        assertThatThrownBy(() -> offlineListener.onMessage(List.of(r0)))
                .isInstanceOf(BatchListenerFailedException.class)
                .satisfies(ex -> {
                    BatchListenerFailedException failed = (BatchListenerFailedException) ex;
                    assertThat(failed.getRecord()).isSameAs(r0);
                    assertThat(IngressBatchErrorHandler.isNonRetryableFailure(failed)).isTrue();
                });

        // 非 INGRESS 多条批次未带索引的终态失败 -> 绝不直接定位，防止误隔离健康记录。
        assertThatThrownBy(() -> offlineListener.onMessage(List.of(r0, r1)))
                .isInstanceOf(IllegalStateException.class)
                .isNotInstanceOf(BatchListenerFailedException.class);

        // INGRESS 单条批次未带索引的终态失败 -> 维持严格索引契约，不放松为单条直通。
        ConsumerRecord<String, byte[]> ingressRecord = protoRecord(TopicNames.INGRESS, 0, 10L, "k-0", "msg-0");
        BatchMessageListener<String, byte[]> ingressListener = captureBatchListener(
                template, TopicNames.INGRESS, INGRESS_GROUP, Message.class,
                batch -> {
                    throw new TerminalFailure("unindexed terminal on ingress");
                });
        assertThatThrownBy(() -> ingressListener.onMessage(List.of(ingressRecord)))
                .isInstanceOf(IllegalStateException.class)
                .isNotInstanceOf(BatchListenerFailedException.class);
    }

    @Test
    void commitFailedWithRevokedPartitionShouldSafelySeekAndPauseOnlyRetainedPartition() {
        TopicPartition revokedP0 = new TopicPartition(TopicNames.INGRESS, 0);
        TopicPartition retainedP1 = new TopicPartition(TopicNames.INGRESS, 1);

        ConsumerRecord<String, byte[]> p0a = protoRecord(TopicNames.INGRESS, 0, 10L, "k-0a", "m-0a");
        ConsumerRecord<String, byte[]> p0b = protoRecord(TopicNames.INGRESS, 0, 11L, "k-0b", "m-0b");
        ConsumerRecord<String, byte[]> p1a = protoRecord(TopicNames.INGRESS, 1, 20L, "k-1a", "m-1a");
        Map<TopicPartition, List<ConsumerRecord<String, byte[]>>> recordMap = new LinkedHashMap<>();
        recordMap.put(revokedP0, List.of(p0a, p0b));
        recordMap.put(retainedP1, List.of(p1a));
        ConsumerRecords<String, byte[]> data = new ConsumerRecords<>(recordMap, Map.of());

        AtomicReference<Set<TopicPartition>> assignment = new AtomicReference<>(Set.of(revokedP0, retainedP1));
        Consumer<?, ?> consumer = mock(Consumer.class);
        when(consumer.assignment()).thenAnswer(ignored -> assignment.get());
        doAnswer(inv -> {
            // commitSync 失败同时模拟协作重平衡撤销了 p0，仅保留 p1。
            assignment.set(Set.of(retainedP1));
            throw new CommitFailedException();
        }).when(consumer).commitSync(anyMap(), any(Duration.class));
        doAnswer(inv -> {
            TopicPartition tp = inv.getArgument(0);
            if (!assignment.get().contains(tp)) {
                throw new IllegalStateException("No current assignment for partition " + tp);
            }
            return null;
        }).when(consumer).seek(any(TopicPartition.class), anyLong());

        MessageListenerContainer container = mockContainer();
        IngressBatchErrorHandler errorHandler = createIngressHandler(recordingDltTemplate(new CopyOnWriteArrayList<>(), false), 2, 0L);

        BatchListenerFailedException failure = new BatchListenerFailedException(
                "conflict", BatchMessageProcessingException.nonRetryable(1, "conflict"), p0b);

        assertThatThrownBy(() -> errorHandler.handleBatch(
                new ListenerExecutionFailedException("listener failed", failure),
                data, consumer, container, () -> {
                }))
                .isInstanceOf(IngressBatchConsumptionPausedException.class)
                .satisfies(ex -> {
                    IngressBatchConsumptionPausedException paused = (IngressBatchConsumptionPausedException) ex;
                    assertThat(paused.getRecoveryOffsets()).containsOnly(Map.entry(retainedP1, 20L));
                    assertThat(paused.getReason()).isEqualTo("PRECEDING_OFFSET_COMMIT_FAILED");
                });

        verify(consumer, never()).seek(revokedP0, 10L);
        verify(consumer).seek(retainedP1, 20L);
        verify(container).pausePartition(retainedP1);
        verify(container, never()).pausePartition(revokedP0);
        verify(container, never()).pause();
    }

    @Test
    void seekFailureOnStillAssignedPartitionMustStopAffectedChildContainerInsteadOfSwallowing() {
        TopicPartition p0 = new TopicPartition(TopicNames.INGRESS, 0);
        ConsumerRecord<String, byte[]> r0 = protoRecord(TopicNames.INGRESS, 0, 10L, "k-0", "m-0");
        ConsumerRecords<String, byte[]> data = new ConsumerRecords<>(Map.of(p0, List.of(r0)), Map.of());

        Consumer<?, ?> consumer = mock(Consumer.class);
        when(consumer.assignment()).thenReturn(Set.of(p0));
        doThrow(new IllegalStateException("corrupted seek state")).when(consumer).seek(p0, 10L);

        MessageListenerContainer parent = mockContainer();
        MessageListenerContainer child = mock(MessageListenerContainer.class);
        when(parent.getContainerFor(TopicNames.INGRESS, 0)).thenReturn(child);

        IngressBatchErrorHandler errorHandler =
                createIngressHandler(recordingDltTemplate(new CopyOnWriteArrayList<>(), false), 1, 0L);

        assertThatThrownBy(() -> errorHandler.handleBatch(
                new IllegalStateException("system down"), data, consumer, parent, () -> {
                }))
                .isInstanceOf(IngressBatchConsumptionPausedException.class);

        verify(parent).pausePartition(p0);
        verify(child).stopAbnormally(any(Runnable.class));
    }

    @Test
    void revokeAndReassignSamePartitionDuringRetrySleepMustNotReExecuteStaleBatchOrOverwritePosition() {
        TopicPartition p0 = new TopicPartition(TopicNames.INGRESS, 0);
        ConsumerRecord<String, byte[]> r0 = protoRecord(TopicNames.INGRESS, 0, 10L, "k-0", "m-0");
        ConsumerRecords<String, byte[]> data = new ConsumerRecords<>(Map.of(p0, List.of(r0)), Map.of());

        IngressBatchErrorHandler errorHandler =
                createIngressHandler(recordingDltTemplate(new CopyOnWriteArrayList<>(), false), 3, 25L);
        AtomicBoolean rebalanced = new AtomicBoolean(false);
        Set<TopicPartition> pausedSet = new java.util.LinkedHashSet<>();
        Consumer<?, ?> consumer = mock(Consumer.class);
        when(consumer.assignment()).thenReturn(Set.of(p0));
        when(consumer.paused()).thenAnswer(ignored -> Set.copyOf(pausedSet));
        doAnswer(inv -> {
            @SuppressWarnings("unchecked")
            java.util.Collection<TopicPartition> tps = inv.getArgument(0);
            pausedSet.addAll(tps);
            return null;
        }).when(consumer).pause(any());
        doAnswer(inv -> {
            @SuppressWarnings("unchecked")
            java.util.Collection<TopicPartition> tps = inv.getArgument(0);
            pausedSet.removeAll(tps);
            return null;
        }).when(consumer).resume(any());
        doAnswer(inv -> {
            if (rebalanced.compareAndSet(false, true)) {
                // Spring Kafka 4.2.0 仅在重分配阶段回调 onPartitionsAssigned（不在 onPartitionsRevoked 调 clearThreadState）。
                errorHandler.onPartitionsAssigned(consumer, List.of(p0), () -> {
                });
            }
            return ConsumerRecords.empty();
        }).when(consumer).poll(any(Duration.class));

        MessageListenerContainer container = mockContainer();
        AtomicInteger reInvocations = new AtomicInteger();

        errorHandler.handleBatch(
                new IllegalStateException("transient"), data, consumer, container, reInvocations::incrementAndGet);

        assertThat(reInvocations.get()).isZero();
        verify(consumer, never()).seek(p0, 10L);
        verify(consumer, never()).commitSync(anyMap(), any(Duration.class));
        verify(container, never()).pausePartition(any());
    }

    @Test
    void dltFailureOnIndexedRecordShouldPauseOnlyFailedPartitionAndSeekHealthyTrailingPartition() {
        TopicPartition p0 = new TopicPartition(TopicNames.INGRESS, 0);
        TopicPartition p1 = new TopicPartition(TopicNames.INGRESS, 1);
        ConsumerRecord<String, byte[]> bad0 = protoRecord(TopicNames.INGRESS, 0, 10L, "k-0", "bad-0");
        ConsumerRecord<String, byte[]> healthy1 = protoRecord(TopicNames.INGRESS, 1, 20L, "k-1", "ok-1");
        Map<TopicPartition, List<ConsumerRecord<String, byte[]>>> map = new LinkedHashMap<>();
        map.put(p0, List.of(bad0));
        map.put(p1, List.of(healthy1));
        ConsumerRecords<String, byte[]> data = new ConsumerRecords<>(map, Map.of());

        Consumer<?, ?> consumer = mock(Consumer.class);
        when(consumer.assignment()).thenReturn(Set.of(p0, p1));
        MessageListenerContainer container = mockContainer();

        IngressBatchErrorHandler errorHandler =
                createIngressHandler(recordingDltTemplate(new CopyOnWriteArrayList<>(), true), 2, 0L);

        BatchListenerFailedException failure = new BatchListenerFailedException(
                "conflict", BatchMessageProcessingException.nonRetryable(0, "conflict"), bad0);

        assertThatThrownBy(() -> errorHandler.handleBatch(
                new ListenerExecutionFailedException("failed", failure), data, consumer, container, () -> {
                }))
                .isInstanceOf(IngressBatchConsumptionPausedException.class)
                .satisfies(ex -> {
                    IngressBatchConsumptionPausedException paused = (IngressBatchConsumptionPausedException) ex;
                    assertThat(paused.getReason()).isEqualTo("DLT_PUBLISH_FAILED");
                    assertThat(paused.getRecoveryOffsets()).containsOnly(Map.entry(p0, 10L));
                });

        verify(consumer).seek(p0, 10L);
        verify(consumer).seek(p1, 20L);
        verify(container).pausePartition(p0);
        verify(container, never()).pausePartition(p1);
        verify(consumer, never()).commitSync(anyMap(), any(Duration.class));
    }

    @Test
    void verifiedDeadLetterRecovererShouldRejectWrongPartitionAckAndNullFuture() {
        TopicPartition p2 = new TopicPartition(TopicNames.INGRESS, 2);
        ConsumerRecord<String, byte[]> source = protoRecord(TopicNames.INGRESS, 2, 9L, "k-9", "m-9");

        KafkaTemplate<String, byte[]> wrongAckTemplate = mock();
        when(wrongAckTemplate.send(ArgumentMatchers.<ProducerRecord<String, byte[]>>any())).thenAnswer(inv -> {
            ProducerRecord<String, byte[]> out = inv.getArgument(0);
            RecordMetadata wrong = new RecordMetadata(new TopicPartition(out.topic(), 0), 0L, 0, 0L, 0, 0);
            return CompletableFuture.completedFuture(new SendResult<>(out, wrong));
        });
        VerifiedDeadLetterPublishingRecoverer recoverer = new VerifiedDeadLetterPublishingRecoverer(
                wrongAckTemplate, (rec, ex) -> new TopicPartition(rec.topic() + ".DLT", rec.partition()));

        assertThatThrownBy(() -> recoverer.accept(source, mock(Consumer.class), new IllegalStateException("bad")))
                .isInstanceOf(KafkaException.class)
                .hasMessageContaining("DLT broker ACK destination mismatch");

        KafkaTemplate<String, byte[]> nullFutureTemplate = mock();
        when(nullFutureTemplate.send(ArgumentMatchers.<ProducerRecord<String, byte[]>>any())).thenReturn(null);
        VerifiedDeadLetterPublishingRecoverer nullFutureRecoverer = new VerifiedDeadLetterPublishingRecoverer(
                nullFutureTemplate, (rec, ex) -> new TopicPartition(rec.topic() + ".DLT", rec.partition()));

        assertThatThrownBy(() -> nullFutureRecoverer.accept(source, mock(Consumer.class), new IllegalStateException("bad")))
                .isInstanceOf(KafkaException.class)
                .hasMessageContaining("null future");
    }

    @Test
    void verifiedDeadLetterRecovererShouldRejectNullRecordMetadataWithoutAdvancingSourceOffset() {
        TopicPartition p0 = new TopicPartition(TopicNames.INGRESS, 0);
        ConsumerRecord<String, byte[]> bad0 = protoRecord(TopicNames.INGRESS, 0, 10L, "k-0", "bad-0");
        ConsumerRecords<String, byte[]> data = new ConsumerRecords<>(Map.of(p0, List.of(bad0)), Map.of());

        KafkaTemplate<String, byte[]> nullMetadataTemplate = mock();
        when(nullMetadataTemplate.send(ArgumentMatchers.<ProducerRecord<String, byte[]>>any())).thenAnswer(inv -> {
            ProducerRecord<String, byte[]> out = inv.getArgument(0);
            return CompletableFuture.completedFuture(new SendResult<>(out, null));
        });

        VerifiedDeadLetterPublishingRecoverer recoverer = new VerifiedDeadLetterPublishingRecoverer(
                nullMetadataTemplate, (rec, ex) -> new TopicPartition(rec.topic() + ".DLT", rec.partition()));
        assertThatThrownBy(() -> recoverer.accept(bad0, mock(Consumer.class), new IllegalStateException("bad")))
                .isInstanceOf(KafkaException.class)
                .hasMessageContaining("null");

        Consumer<?, ?> consumer = mock(Consumer.class);
        when(consumer.assignment()).thenReturn(Set.of(p0));
        MessageListenerContainer container = mockContainer();
        IngressBatchErrorHandler errorHandler = createIngressHandler(nullMetadataTemplate, 2, 0L);

        BatchListenerFailedException failure = new BatchListenerFailedException(
                "conflict", BatchMessageProcessingException.nonRetryable(0, "conflict"), bad0);

        assertThatThrownBy(() -> errorHandler.handleBatch(
                new ListenerExecutionFailedException("failed", failure), data, consumer, container, () -> {
                }))
                .isInstanceOf(IngressBatchConsumptionPausedException.class)
                .satisfies(ex -> {
                    IngressBatchConsumptionPausedException paused = (IngressBatchConsumptionPausedException) ex;
                    assertThat(paused.getReason()).isEqualTo("DLT_PUBLISH_FAILED");
                    assertThat(paused.getRecoveryOffsets()).containsOnly(Map.entry(p0, 10L));
                });

        verify(consumer, never()).commitSync(anyMap(), any(Duration.class));
        verify(consumer).seek(p0, 10L);
        verify(container).pausePartition(p0);
    }

    @Test
    void reassignedTrailingPartitionDuringDltRetrySleepMustNotBeSeekedBackToStaleOffset() {
        TopicPartition p0 = new TopicPartition(TopicNames.INGRESS, 0);
        TopicPartition p1 = new TopicPartition(TopicNames.INGRESS, 1);
        ConsumerRecord<String, byte[]> bad0 = protoRecord(TopicNames.INGRESS, 0, 10L, "k-0", "bad-0");
        ConsumerRecord<String, byte[]> trailing1 = protoRecord(TopicNames.INGRESS, 1, 20L, "k-1", "ok-1");
        Map<TopicPartition, List<ConsumerRecord<String, byte[]>>> map = new LinkedHashMap<>();
        map.put(p0, List.of(bad0));
        map.put(p1, List.of(trailing1));
        ConsumerRecords<String, byte[]> data = new ConsumerRecords<>(map, Map.of());

        AtomicInteger sendAttempts = new AtomicInteger();
        KafkaTemplate<String, byte[]> flakyOnceTemplate = mock();
        when(flakyOnceTemplate.send(ArgumentMatchers.<ProducerRecord<String, byte[]>>any())).thenAnswer(inv -> {
            ProducerRecord<String, byte[]> out = inv.getArgument(0);
            if (sendAttempts.incrementAndGet() == 1) {
                return CompletableFuture.failedFuture(new IllegalStateException("transient DLT failure"));
            }
            RecordMetadata metadata = new RecordMetadata(
                    new TopicPartition(out.topic(), out.partition()), 0L, 0, 0L, 0, 0);
            return CompletableFuture.completedFuture(new SendResult<>(out, metadata));
        });

        IngressBatchErrorHandler errorHandler = createIngressHandler(flakyOnceTemplate, 3, 25L);
        AtomicBoolean reassignedTrailing = new AtomicBoolean(false);
        Set<TopicPartition> pausedSet = new java.util.LinkedHashSet<>();
        Consumer<?, ?> consumer = mock(Consumer.class);
        when(consumer.assignment()).thenReturn(Set.of(p0, p1));
        when(consumer.paused()).thenAnswer(ignored -> Set.copyOf(pausedSet));
        doAnswer(inv -> {
            @SuppressWarnings("unchecked")
            java.util.Collection<TopicPartition> tps = inv.getArgument(0);
            pausedSet.addAll(tps);
            return null;
        }).when(consumer).pause(any());
        doAnswer(inv -> {
            @SuppressWarnings("unchecked")
            java.util.Collection<TopicPartition> tps = inv.getArgument(0);
            pausedSet.removeAll(tps);
            return null;
        }).when(consumer).resume(any());
        doAnswer(inv -> {
            if (reassignedTrailing.compareAndSet(false, true)) {
                // p0 仍由当前消费者持有，但尾分区 p1 在休眠期间经历撤销并重分配（broker 位点已推进）。
                errorHandler.onPartitionsAssigned(consumer, List.of(p1), () -> {
                });
            }
            return ConsumerRecords.empty();
        }).when(consumer).poll(any(Duration.class));

        MessageListenerContainer container = mockContainer();
        BatchListenerFailedException failure = new BatchListenerFailedException(
                "conflict", BatchMessageProcessingException.nonRetryable(0, "conflict"), bad0);

        assertThatThrownBy(() -> errorHandler.handleBatch(
                new ListenerExecutionFailedException("failed", failure), data, consumer, container, () -> {
                }))
                .isInstanceOf(KafkaException.class)
                .hasMessageContaining("Seek to current after deterministic INGRESS record DLT recovery");

        verify(consumer).commitSync(anyMap(), any(Duration.class));
        verify(consumer, never()).seek(p1, 20L);
    }

    @Test
    void shouldPreserveDefaultErrorHandlerForNonIngressBatchAndSingleTopics() {
        KafkaTemplate<String, byte[]> template = recordingDltTemplate(new CopyOnWriteArrayList<>(), false);
        QueueProperties qp = new QueueProperties();
        qp.getConsumer().setMaxAttempts(3);
        qp.getConsumer().setRetryIntervalMillis(0L);
        KafkaQueueAdapter adapter = new KafkaQueueAdapter(template, new ObjectMapper(), new KafkaProperties(), qp);

        assertThat(adapter.createBatchErrorHandler(TopicNames.INGRESS, INGRESS_GROUP))
                .isInstanceOf(IngressBatchErrorHandler.class)
                .satisfies(h -> assertThat(h.isAckAfterHandle()).isFalse());
        assertThat(adapter.createBatchErrorHandler(TopicNames.OFFLINE_PUSH, DELIVERY_GROUP))
                .isInstanceOf(DefaultErrorHandler.class)
                .satisfies(h -> assertThat(h.isAckAfterHandle()).isTrue());
        assertThat(adapter.createErrorHandler())
                .isInstanceOf(DefaultErrorHandler.class)
                .satisfies(h -> assertThat(h.isAckAfterHandle()).isTrue());
    }

    @Test
    void externalPartitionResumeShouldPruneStaleErrorPausedStateAndClearLastPauseException() {
        IngressBatchErrorHandler errorHandler =
                createIngressHandler(recordingDltTemplate(new CopyOnWriteArrayList<>(), true), 1, 0L);
        TopicPartition p0 = new TopicPartition(TopicNames.INGRESS, 0);
        ConsumerRecord<String, byte[]> bad = new ConsumerRecord<>(TopicNames.INGRESS, 0, 10L, "k0", new byte[]{1});
        ConsumerRecords<String, byte[]> batch = new ConsumerRecords<>(Map.of(p0, List.of(bad)), Map.of());

        Consumer<String, byte[]> consumer = mock();
        when(consumer.assignment()).thenReturn(Set.of(p0));
        when(consumer.paused()).thenReturn(Set.of());

        MessageListenerContainer container = mockContainer();
        AtomicBoolean externallyPaused = new AtomicBoolean(true);
        when(container.isPartitionPauseRequested(p0)).thenAnswer(inv -> externallyPaused.get());
        when(container.isPartitionPaused(p0)).thenAnswer(inv -> externallyPaused.get());

        BatchListenerFailedException failure = new BatchListenerFailedException(
                "bad", BatchMessageProcessingException.nonRetryable(0, "bad", new IllegalArgumentException("bad")), bad);
        assertThatThrownBy(() -> errorHandler.handleBatch(failure, batch, consumer, container, () -> {
        })).isInstanceOf(IngressBatchConsumptionPausedException.class);

        assertThat(errorHandler.errorPausedPartitionCount()).isEqualTo(1);
        assertThat(errorHandler.hasActivePausedPartitions(container)).isTrue();

        // 模拟外部直接调用 container.resumePartition(p0) 后，状态查询应自愈收敛 errorPausedPartitions 与 lastPauseException。
        externallyPaused.set(false);
        assertThat(errorHandler.hasActivePausedPartitions(container)).isFalse();
        assertThat(errorHandler.errorPausedPartitionCount()).isEqualTo(0);
        assertThat(errorHandler.lastPauseException()).isNull();
    }

    private static <T> BatchMessageListener<String, byte[]> captureBatchListener(
            KafkaTemplate<String, byte[]> template,
            String topic,
            String group,
            Class<T> payloadType,
            QueueMessageHandler<List<KeyedMessage<T>>> handler) {
        return captureBatchListener(template, new ObjectMapper(), topic, group, payloadType, handler);
    }

    @SuppressWarnings("unchecked")
    private static <T> BatchMessageListener<String, byte[]> captureBatchListener(
            KafkaTemplate<String, byte[]> template,
            ObjectMapper objectMapper,
            String topic,
            String group,
            Class<T> payloadType,
            QueueMessageHandler<List<KeyedMessage<T>>> handler) {
        QueueProperties qp = new QueueProperties();
        qp.getKafka().setTransactionalSend(false);
        AtomicReference<BatchMessageListener<String, byte[]>> captured = new AtomicReference<>();
        // 通过可覆盖 consumerFactory 的轻量测试子类避免网络连接，同时走完完整 subscribeBatch 装配代码。
        KafkaQueueAdapter noNetAdapter = new KafkaQueueAdapter(template, objectMapper, new KafkaProperties(), qp) {
            @Override
            org.springframework.kafka.core.ConsumerFactory<String, byte[]> consumerFactory(
                    String g, Integer maxPollRecords, long batchIntervalMs) {
                org.springframework.kafka.core.ConsumerFactory<String, byte[]> factory = mock();
                Consumer<String, byte[]> idleConsumer = mock();
                when(idleConsumer.poll(any(Duration.class))).thenAnswer(inv -> {
                    Thread.sleep(50L);
                    return ConsumerRecords.empty();
                });
                when(factory.createConsumer(any(), any(), any(), any())).thenReturn(idleConsumer);
                return factory;
            }
        };
        com.cheeseocean.im.common.core.queue.Subscription sub =
                noNetAdapter.subscribeBatch(topic, group, 1, 100, 5L, payloadType, handler);
        try {
            org.springframework.kafka.listener.ConcurrentMessageListenerContainer<String, byte[]> container =
                    (org.springframework.kafka.listener.ConcurrentMessageListenerContainer<String, byte[]>)
                            org.springframework.test.util.ReflectionTestUtils.getField(sub, "container");
            captured.set((BatchMessageListener<String, byte[]>) container.getContainerProperties().getMessageListener());
        } finally {
            sub.unsubscribe();
        }
        return captured.get();
    }

    private static IngressBatchErrorHandler createIngressHandler(
            KafkaTemplate<String, byte[]> template,
            int maxAttempts,
            long retryIntervalMillis) {
        QueueProperties qp = new QueueProperties();
        qp.getConsumer().setMaxAttempts(maxAttempts);
        qp.getConsumer().setRetryIntervalMillis(retryIntervalMillis);
        KafkaQueueAdapter adapter = new KafkaQueueAdapter(template, new ObjectMapper(), new KafkaProperties(), qp);
        return adapter.createIngressBatchErrorHandler(
                TopicNames.INGRESS, INGRESS_GROUP, new FixedBackOff(retryIntervalMillis, Math.max(0, maxAttempts - 1L)));
    }

    private static MessageListenerContainer mockContainer() {
        MessageListenerContainer container = mock(MessageListenerContainer.class);
        ContainerProperties properties = new ContainerProperties(TopicNames.INGRESS);
        properties.setSyncCommits(true);
        properties.setSyncCommitTimeout(Duration.ofSeconds(5));
        when(container.getContainerProperties()).thenReturn(properties);
        when(container.isRunning()).thenReturn(true);
        when(container.isPauseRequested()).thenReturn(false);
        when(container.isPartitionPauseRequested(any())).thenReturn(false);
        return container;
    }

    private static KafkaTemplate<String, byte[]> recordingDltTemplate(
            List<ProducerRecord<String, byte[]>> sink,
            boolean failAll) {
        KafkaTemplate<String, byte[]> template = mock();
        when(template.send(ArgumentMatchers.<ProducerRecord<String, byte[]>>any())).thenAnswer(invocation -> {
            ProducerRecord<String, byte[]> record = invocation.getArgument(0);
            if (failAll) {
                return CompletableFuture.failedFuture(new IllegalStateException("injected DLT failure"));
            }
            sink.add(record);
            int partition = record.partition() == null ? 0 : record.partition();
            RecordMetadata metadata = new RecordMetadata(
                    new TopicPartition(record.topic(), partition), 0L, 0, 0L, 0, 0);
            return CompletableFuture.completedFuture(new SendResult<>(record, metadata));
        });
        return template;
    }

    private static ConsumerRecord<String, byte[]> protoRecord(
            String topic, int partition, long offset, String key, String serverMsgId) {
        Message msg = new Message();
        msg.setServerMsgId(serverMsgId);
        msg.setSenderId("u1");
        msg.setReceiverId("u2");
        msg.setContent(("body-" + serverMsgId).getBytes(StandardCharsets.UTF_8));
        byte[] bytes = QueueMessageMapper.toProto(msg).toByteArray();
        return new ConsumerRecord<>(topic, partition, offset, key, bytes);
    }

    private static final class TerminalFailure extends RuntimeException implements NonRetryableQueueFailure {

        private TerminalFailure(String message) {
            super(message);
        }

        @Override
        public boolean isNonRetryable() {
            return true;
        }
    }
}
