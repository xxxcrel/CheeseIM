package com.cheeseocean.im.infra.queue.kafka;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.protocol.QueueMessageMapper;
import com.cheeseocean.im.common.core.constants.TopicNames;
import com.cheeseocean.im.common.core.queue.BatchMessageProcessingException;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import com.cheeseocean.im.common.core.queue.QueueListenerControl;
import com.cheeseocean.im.common.core.queue.Subscription;
import com.cheeseocean.im.common.core.queue.annotation.QueueListener;
import com.cheeseocean.im.infra.queue.config.QueueProperties;
import com.cheeseocean.im.infra.queue.processor.QueueListenerBeanPostProcessor;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRebalanceListener;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.MockConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.boot.kafka.autoconfigure.KafkaProperties;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.BatchListenerFailedException;
import org.springframework.kafka.listener.ConcurrentMessageListenerContainer;
import org.springframework.kafka.support.SendResult;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 真实运行 {@link ConcurrentMessageListenerContainer} 与 {@link QueueListenerBeanPostProcessor}
 * 装配链路的 P0-01 端到端测试（基于内存日志 {@link MockConsumer}）。
 */
class KafkaQueueAdapterLiveContainerP001Test {

    private static final String INGRESS_GROUP = "postmaster-ingress";
    private static final String DELIVERY_GROUP = "push-delivery";

    @Test
    void liveContainerShouldPauseOnSystemFailureWithoutCommittingAndResumeViaControl() throws Exception {
        TopicPartition p0 = new TopicPartition(TopicNames.INGRESS, 0);
        LogBackedMockConsumer consumer = new LogBackedMockConsumer(Map.of(
                p0, List.of(
                        protoRecord(TopicNames.INGRESS, 0, 10L, "k-a", "msg-a"),
                        protoRecord(TopicNames.INGRESS, 0, 11L, "k-b", "msg-b"))));

        List<ProducerRecord<String, byte[]>> dltRecords = new CopyOnWriteArrayList<>();
        KafkaTemplate<String, byte[]> template = recordingDltTemplate(dltRecords, new AtomicBoolean(false), null);
        AtomicBoolean failSystem = new AtomicBoolean(true);
        AtomicInteger calls = new AtomicInteger();
        List<String> processed = new CopyOnWriteArrayList<>();

        IngressLiveListener listenerBean = new IngressLiveListener(messages -> {
            calls.incrementAndGet();
            if (failSystem.get()) {
                throw new IllegalStateException("postbook rpc unavailable");
            }
            messages.forEach(m -> processed.add(m.getServerMsgId()));
        });

        try (LiveContext live = startLiveContext(consumer, template, listenerBean, 3, 15L)) {
            awaitAtMost(Duration.ofSeconds(5), () -> {
                assertThat(calls.get()).isEqualTo(3);
                assertThat(live.control().list())
                        .singleElement()
                        .satisfies(snapshot -> {
                            assertThat(snapshot.listenerId()).isEqualTo(INGRESS_GROUP);
                            assertThat(snapshot.paused()).isTrue();
                        });
                assertThat(consumer.paused()).contains(p0);
            });

            assertThat(dltRecords).isEmpty();
            // 容器在初始分区分配时可能提交起始位点 10L，但绝不得推进到 11L/12L（记录 10、11 均未提交）。
            assertThat(consumer.latestCommitted().getOrDefault(p0, 10L)).isEqualTo(10L);
            assertThat(consumer.currentPosition(p0)).isEqualTo(10L);

            IngressBatchErrorHandler errorHandler = live.ingressErrorHandler();
            IngressBatchConsumptionPausedException pauseEx = errorHandler.lastPauseException();
            assertThat(pauseEx).isNotNull();
            assertThat(pauseEx.getTopic()).isEqualTo(TopicNames.INGRESS);
            assertThat(pauseEx.getGroup()).isEqualTo(INGRESS_GROUP);
            assertThat(pauseEx.getRecoveryOffsets()).containsEntry(p0, 10L);
            assertThat(pauseEx.getMessage())
                    .contains(TopicNames.INGRESS)
                    .contains(INGRESS_GROUP)
                    .contains("partition=0@offset=10");

            // 故障恢复后通过控制面 resume，容器从 offset 10 精确恢复并完成提交。
            failSystem.set(false);
            QueueListenerControl.ListenerSnapshot resumed = live.control().resume(INGRESS_GROUP);
            assertThat(resumed.paused()).isFalse();

            awaitAtMost(Duration.ofSeconds(5), () -> {
                assertThat(processed).containsExactly("msg-a", "msg-b");
                assertThat(consumer.latestCommitted()).containsEntry(p0, 12L);
            });
        }
    }

    @Test
    void liveContainerShouldPauseWhenDltPublishFailsForDeterministicBadRecordAndRecoverOnResume() throws Exception {
        TopicPartition p0 = new TopicPartition(TopicNames.INGRESS, 0);
        LogBackedMockConsumer consumer = new LogBackedMockConsumer(Map.of(
                p0, List.of(
                        protoRecord(TopicNames.INGRESS, 0, 10L, "k-a", "msg-a"),
                        protoRecord(TopicNames.INGRESS, 0, 11L, "k-b", "bad-b"),
                        protoRecord(TopicNames.INGRESS, 0, 12L, "k-c", "msg-c"))));

        List<ProducerRecord<String, byte[]>> dltRecords = new CopyOnWriteArrayList<>();
        AtomicBoolean failDlt = new AtomicBoolean(true);
        KafkaTemplate<String, byte[]> template = recordingDltTemplate(dltRecords, failDlt, null);
        List<String> processed = new CopyOnWriteArrayList<>();

        IngressLiveListener listenerBean = new IngressLiveListener(messages -> {
            for (int i = 0; i < messages.size(); i++) {
                Message message = messages.get(i);
                if ("bad-b".equals(message.getServerMsgId())) {
                    throw BatchMessageProcessingException.nonRetryable(i, "conflict bad-b");
                }
                processed.add(message.getServerMsgId());
            }
        });

        try (LiveContext live = startLiveContext(consumer, template, listenerBean, 3, 15L)) {
            awaitAtMost(Duration.ofSeconds(5), () -> {
                assertThat(live.control().list().get(0).paused()).isTrue();
                assertThat(consumer.paused()).contains(p0);
            });

            assertThat(processed).containsExactly("msg-a");
            assertThat(dltRecords).isEmpty();
            assertThat(consumer.latestCommitted()).containsEntry(p0, 11L);
            assertThat(consumer.currentPosition(p0)).isEqualTo(11L);
            assertThat(live.ingressErrorHandler().lastPauseException().getRecoveryOffsets())
                    .containsEntry(p0, 11L);

            // DLT 恢复并 resume 后，仅隔离 bad-b 并继续完成后续健康记录 msg-c。
            failDlt.set(false);
            live.control().resume(INGRESS_GROUP);

            awaitAtMost(Duration.ofSeconds(5), () -> {
                assertThat(dltRecords).hasSize(1);
                assertThat(processed).containsExactly("msg-a", "msg-c");
                assertThat(consumer.latestCommitted()).containsEntry(p0, 13L);
            });
            assertThat(dltRecords.get(0).topic()).isEqualTo("ingress.DLT");
            assertThat(dltRecords.get(0).partition()).isEqualTo(0);
            assertThat(dltRecords.get(0).key()).isEqualTo("k-b");
        }
    }

    @Test
    void liveContainerShouldIsolateBadRecordAfterDeserializationFilterAndReplayTrailingAcrossPartitions()
            throws Exception {
        TopicPartition p0 = new TopicPartition(TopicNames.INGRESS, 0);
        TopicPartition p1 = new TopicPartition(TopicNames.INGRESS, 1);
        Map<TopicPartition, List<ConsumerRecord<String, byte[]>>> log = new LinkedHashMap<>();
        log.put(p0, List.of(
                new ConsumerRecord<>(TopicNames.INGRESS, 0, 10L, "k-mal", new byte[]{0x7f, 0x03}),
                protoRecord(TopicNames.INGRESS, 0, 11L, "k-a", "msg-a"),
                protoRecord(TopicNames.INGRESS, 0, 12L, "k-b", "bad-b"),
                protoRecord(TopicNames.INGRESS, 0, 13L, "k-c", "msg-c")));
        log.put(p1, List.of(
                protoRecord(TopicNames.INGRESS, 1, 20L, "k-d", "msg-d"),
                protoRecord(TopicNames.INGRESS, 1, 21L, "k-e", "msg-e")));

        LogBackedMockConsumer consumer = new LogBackedMockConsumer(log);
        List<ProducerRecord<String, byte[]>> dltRecords = new CopyOnWriteArrayList<>();
        KafkaTemplate<String, byte[]> template = recordingDltTemplate(dltRecords, new AtomicBoolean(false), null);
        List<String> processed = new CopyOnWriteArrayList<>();

        IngressLiveListener listenerBean = new IngressLiveListener(messages -> {
            for (int i = 0; i < messages.size(); i++) {
                Message message = messages.get(i);
                if ("bad-b".equals(message.getServerMsgId())) {
                    throw BatchMessageProcessingException.nonRetryable(i, "bad-b conflict");
                }
                processed.add(message.getServerMsgId());
            }
        });

        try (LiveContext live = startLiveContext(consumer, template, listenerBean, 3, 10L)) {
            awaitAtMost(Duration.ofSeconds(5), () -> {
                assertThat(consumer.latestCommitted())
                        .containsEntry(p0, 14L)
                        .containsEntry(p1, 22L);
            });
            assertThat(live.control().list().get(0).paused()).isFalse();
            assertThat(processed).containsExactly("msg-a", "msg-c", "msg-d", "msg-e");
            assertThat(dltRecords).hasSize(2);
            assertThat(dltRecords.get(0).partition()).isEqualTo(0);
            assertThat(dltRecords.get(0).key()).isEqualTo("k-mal");
            assertThat(dltRecords.get(1).partition()).isEqualTo(0);
            assertThat(dltRecords.get(1).key()).isEqualTo("k-b");
        }
    }

    @Test
    void liveContainerShouldTransitionFromTransientSystemFailureRetryIntoSingleRecordIsolation() throws Exception {
        TopicPartition p0 = new TopicPartition(TopicNames.INGRESS, 0);
        LogBackedMockConsumer consumer = new LogBackedMockConsumer(Map.of(
                p0, List.of(
                        protoRecord(TopicNames.INGRESS, 0, 10L, "k-a", "msg-a"),
                        protoRecord(TopicNames.INGRESS, 0, 11L, "k-b", "bad-b"),
                        protoRecord(TopicNames.INGRESS, 0, 12L, "k-c", "msg-c"))));

        List<ProducerRecord<String, byte[]>> dltRecords = new CopyOnWriteArrayList<>();
        KafkaTemplate<String, byte[]> template = recordingDltTemplate(dltRecords, new AtomicBoolean(false), null);
        AtomicInteger attempt = new AtomicInteger();
        List<String> processed = new CopyOnWriteArrayList<>();

        IngressLiveListener listenerBean = new IngressLiveListener(messages -> {
            if (attempt.incrementAndGet() == 1) {
                throw new IllegalStateException("transient redis timeout");
            }
            for (int i = 0; i < messages.size(); i++) {
                Message message = messages.get(i);
                if ("bad-b".equals(message.getServerMsgId())) {
                    throw BatchMessageProcessingException.nonRetryable(i, "conflict bad-b");
                }
                processed.add(message.getServerMsgId());
            }
        });

        try (LiveContext live = startLiveContext(consumer, template, listenerBean, 3, 10L)) {
            awaitAtMost(Duration.ofSeconds(5), () -> {
                assertThat(consumer.latestCommitted()).containsEntry(p0, 13L);
            });
            assertThat(live.control().list().get(0).paused()).isFalse();
            assertThat(processed).containsExactly("msg-a", "msg-c");
            assertThat(dltRecords).hasSize(1);
            assertThat(dltRecords.get(0).key()).isEqualTo("k-b");
            assertThat(dltRecords.get(0).partition()).isEqualTo(0);
        }
    }

    @Test
    void liveContainerShouldRejectDltBrokerAckPartitionMismatchWithoutSkippingRecord() throws Exception {
        TopicPartition p2 = new TopicPartition(TopicNames.INGRESS, 2);
        LogBackedMockConsumer consumer = new LogBackedMockConsumer(Map.of(
                p2, List.of(protoRecord(TopicNames.INGRESS, 2, 10L, "k-bad", "bad-a"))));

        List<ProducerRecord<String, byte[]>> dltRecords = new CopyOnWriteArrayList<>();
        // 模拟 broker 返回错误分区元数据（期望分区 2，实际返回 0）
        KafkaTemplate<String, byte[]> template = recordingDltTemplate(dltRecords, new AtomicBoolean(false), 0);

        IngressLiveListener listenerBean = new IngressLiveListener(messages -> {
            throw BatchMessageProcessingException.nonRetryable(0, "bad-a");
        });

        try (LiveContext live = startLiveContext(consumer, template, listenerBean, 2, 10L)) {
            awaitAtMost(Duration.ofSeconds(5), () -> {
                assertThat(live.control().list().get(0).paused()).isTrue();
                assertThat(consumer.paused()).contains(p2);
            });
            assertThat(consumer.latestCommitted().getOrDefault(p2, 10L)).isEqualTo(10L);
            assertThat(consumer.currentPosition(p2)).isEqualTo(10L);
            assertThat(live.ingressErrorHandler().lastPauseException().getRecoveryOffsets())
                    .containsEntry(p2, 10L);
        }
    }

    @Test
    void liveContainerShouldPauseWhenRetryableIndexedFailureExhaustsOnIngressWithoutDlt() throws Exception {
        TopicPartition p0 = new TopicPartition(TopicNames.INGRESS, 0);
        LogBackedMockConsumer consumer = new LogBackedMockConsumer(Map.of(
                p0, List.of(
                        protoRecord(TopicNames.INGRESS, 0, 10L, "k-a", "msg-a"),
                        protoRecord(TopicNames.INGRESS, 0, 11L, "k-b", "retry-b"),
                        protoRecord(TopicNames.INGRESS, 0, 12L, "k-c", "msg-c"))));

        List<ProducerRecord<String, byte[]>> dltRecords = new CopyOnWriteArrayList<>();
        KafkaTemplate<String, byte[]> template = recordingDltTemplate(dltRecords, new AtomicBoolean(false), null);
        List<String> processed = new CopyOnWriteArrayList<>();
        AtomicInteger bAttempts = new AtomicInteger();

        IngressLiveListener listenerBean = new IngressLiveListener(messages -> {
            for (int i = 0; i < messages.size(); i++) {
                Message message = messages.get(i);
                if ("retry-b".equals(message.getServerMsgId())) {
                    bAttempts.incrementAndGet();
                    throw new BatchMessageProcessingException(i, "transient failure on retry-b");
                }
                processed.add(message.getServerMsgId());
            }
        });

        try (LiveContext live = startLiveContext(consumer, template, listenerBean, 3, 10L)) {
            awaitAtMost(Duration.ofSeconds(5), () -> {
                assertThat(live.control().list().get(0).paused()).isTrue();
                assertThat(consumer.paused()).contains(p0);
            });
            assertThat(processed).containsExactly("msg-a");
            assertThat(bAttempts.get()).isEqualTo(3);
            assertThat(dltRecords).isEmpty();
            assertThat(consumer.latestCommitted()).containsEntry(p0, 11L);
            assertThat(consumer.currentPosition(p0)).isEqualTo(11L);
            assertThat(live.ingressErrorHandler().lastPauseException().getRecoveryOffsets())
                    .containsEntry(p0, 11L);
        }
    }

    @Test
    void liveContainerShouldBlockNativeBatchListenerFailedExceptionOnUnrelatedDeliveryTopic() throws Exception {
        TopicPartition p1 = new TopicPartition(TopicNames.OFFLINE_PUSH, 1);
        LogBackedMockConsumer consumer = new LogBackedMockConsumer(Map.of(
                p1, List.of(
                        protoRecord(TopicNames.OFFLINE_PUSH, 1, 10L, "k-a", "d-a"),
                        protoRecord(TopicNames.OFFLINE_PUSH, 1, 11L, "k-b", "d-b"),
                        protoRecord(TopicNames.OFFLINE_PUSH, 1, 12L, "k-c", "d-c"))));

        List<ProducerRecord<String, byte[]>> dltRecords = new CopyOnWriteArrayList<>();
        KafkaTemplate<String, byte[]> template = recordingDltTemplate(dltRecords, new AtomicBoolean(false), null);
        AtomicInteger attempts = new AtomicInteger();

        DeliveryLiveListener listenerBean = new DeliveryLiveListener(messages -> {
            attempts.incrementAndGet();
            throw new BatchListenerFailedException("native bypass attempt", 1);
        });

        try (LiveContext live = startLiveContext(consumer, template, listenerBean, 2, 10L)) {
            awaitAtMost(Duration.ofSeconds(5), () -> {
                assertThat(consumer.latestCommitted()).containsEntry(p1, 13L);
            });
            // 原生异常不得绕过映射直接隔离单条；经过有界重试后走非 INGRESS 原有整批 DLT 策略且不暂停容器。
            assertThat(attempts.get()).isEqualTo(2);
            assertThat(live.control().list().get(0).paused()).isFalse();
            assertThat(dltRecords).hasSize(3);
            assertThat(dltRecords).allSatisfy(record -> {
                assertThat(record.topic()).isEqualTo("offlinepush.DLT");
                assertThat(record.partition()).isEqualTo(1);
            });
        }
    }

    private static LiveContext startLiveContext(
            LogBackedMockConsumer consumer,
            KafkaTemplate<String, byte[]> template,
            Object listenerBean,
            int maxAttempts,
            long retryIntervalMillis) {
        QueueProperties queueProperties = new QueueProperties();
        queueProperties.getConsumer().setMaxAttempts(maxAttempts);
        queueProperties.getConsumer().setRetryIntervalMillis(retryIntervalMillis);

        KafkaQueueAdapter adapter = new MockConsumerKafkaQueueAdapter(
                template, new ObjectMapper(), new KafkaProperties(), queueProperties, consumer);

        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        context.registerBean(QueueProperties.class, () -> queueProperties);
        context.registerBean(QueueAdapter.class, () -> adapter);
        context.registerBean(QueueListenerBeanPostProcessor.class);
        context.registerBean("liveListener", Object.class, () -> listenerBean);
        context.refresh();
        return new LiveContext(context);
    }

    private static KafkaTemplate<String, byte[]> recordingDltTemplate(
            List<ProducerRecord<String, byte[]>> sink,
            AtomicBoolean failSend,
            Integer overrideAckPartition) {
        KafkaTemplate<String, byte[]> template = mock();
        when(template.send(ArgumentMatchers.<ProducerRecord<String, byte[]>>any())).thenAnswer(invocation -> {
            ProducerRecord<String, byte[]> record = invocation.getArgument(0);
            if (failSend.get()) {
                return CompletableFuture.failedFuture(new IllegalStateException("dlt broker unavailable"));
            }
            sink.add(record);
            int ackPartition = overrideAckPartition != null
                    ? overrideAckPartition
                    : (record.partition() != null ? record.partition() : -1);
            RecordMetadata metadata = new RecordMetadata(
                    new TopicPartition(record.topic(), ackPartition),
                    0L,
                    0,
                    System.currentTimeMillis(),
                    record.key() == null ? 0 : record.key().length(),
                    record.value() == null ? 0 : record.value().length);
            return CompletableFuture.completedFuture(new SendResult<>(record, metadata));
        });
        return template;
    }

    private static ConsumerRecord<String, byte[]> protoRecord(
            String topic,
            int partition,
            long offset,
            String key,
            String serverMsgId) {
        Message message = new Message();
        message.setServerMsgId(serverMsgId);
        message.setClientMsgId("client-" + serverMsgId);
        message.setSenderId("u1");
        message.setReceiverId("u2");
        message.setContent(serverMsgId.getBytes(StandardCharsets.UTF_8));
        byte[] bytes = QueueMessageMapper.toProto(message).toByteArray();
        return new ConsumerRecord<>(topic, partition, offset, key, bytes);
    }

    private static void awaitAtMost(Duration timeout, AssertionRunnable assertion) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        AssertionError lastError = null;
        while (System.nanoTime() < deadline) {
            try {
                assertion.run();
                return;
            } catch (AssertionError error) {
                lastError = error;
                Thread.sleep(15L);
            }
        }
        if (lastError != null) {
            throw lastError;
        }
        assertion.run();
    }

    @FunctionalInterface
    interface AssertionRunnable {
        void run() throws Exception;
    }

    private static final class LiveContext implements AutoCloseable {

        private final AnnotationConfigApplicationContext context;

        private LiveContext(AnnotationConfigApplicationContext context) {
            this.context = context;
        }

        QueueListenerControl control() {
            return context.getBean(QueueListenerControl.class);
        }

        IngressBatchErrorHandler ingressErrorHandler() {
            QueueListenerBeanPostProcessor processor = context.getBean(QueueListenerBeanPostProcessor.class);
            @SuppressWarnings("unchecked")
            List<Subscription> subscriptions =
                    (List<Subscription>) ReflectionTestUtils.getField(processor, "subscriptions");
            @SuppressWarnings("unchecked")
            ConcurrentMessageListenerContainer<String, byte[]> container =
                    (ConcurrentMessageListenerContainer<String, byte[]>) ReflectionTestUtils.getField(
                            subscriptions.get(0), "container");
            return (IngressBatchErrorHandler) container.getCommonErrorHandler();
        }

        @Override
        public void close() {
            context.close();
        }
    }

    private static final class MockConsumerKafkaQueueAdapter extends KafkaQueueAdapter {

        private final Consumer<String, byte[]> mockConsumer;

        private MockConsumerKafkaQueueAdapter(
                KafkaTemplate<String, byte[]> kafkaTemplate,
                ObjectMapper objectMapper,
                KafkaProperties kafkaProperties,
                QueueProperties queueProperties,
                Consumer<String, byte[]> mockConsumer) {
            super(kafkaTemplate, objectMapper, kafkaProperties, queueProperties);
            this.mockConsumer = mockConsumer;
        }

        @Override
        ConsumerFactory<String, byte[]> consumerFactory(
                String group,
                Integer maxPollRecords,
                long batchIntervalMs) {
            ConsumerFactory<String, byte[]> factory = mock();
            when(factory.createConsumer(
                    ArgumentMatchers.any(),
                    ArgumentMatchers.any(),
                    ArgumentMatchers.any(),
                    ArgumentMatchers.any())).thenReturn(mockConsumer);
            when(factory.createConsumer(
                    ArgumentMatchers.any(),
                    ArgumentMatchers.any(),
                    ArgumentMatchers.any())).thenReturn(mockConsumer);
            when(factory.createConsumer(ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(mockConsumer);
            when(factory.createConsumer()).thenReturn(mockConsumer);
            when(factory.getConfigurationProperties()).thenReturn(Map.of());
            return factory;
        }
    }

    /**
     * 基于内存分区日志的 {@link MockConsumer}，真实模拟 poll、seek、pause/resume 与同步位点提交。
     */
    private static final class LogBackedMockConsumer extends MockConsumer<String, byte[]> {

        private final Map<TopicPartition, List<ConsumerRecord<String, byte[]>>> partitionLog;
        private final Map<TopicPartition, Long> positions = new ConcurrentHashMap<>();
        private final Map<TopicPartition, Long> committed = new ConcurrentHashMap<>();
        private boolean assigned;

        private LogBackedMockConsumer(Map<TopicPartition, List<ConsumerRecord<String, byte[]>>> partitionLog) {
            super("earliest");
            this.partitionLog = new LinkedHashMap<>(partitionLog);
        }

        @Override
        public synchronized void subscribe(Collection<String> topics, ConsumerRebalanceListener listener) {
            super.subscribe(topics, listener);
            this.assigned = false;
        }

        @Override
        public synchronized ConsumerRecords<String, byte[]> poll(Duration timeout) {
            if (!assigned) {
                assigned = true;
                Map<TopicPartition, Long> beginning = new LinkedHashMap<>();
                for (Map.Entry<TopicPartition, List<ConsumerRecord<String, byte[]>>> entry : partitionLog.entrySet()) {
                    long startOffset = entry.getValue().isEmpty() ? 0L : entry.getValue().get(0).offset();
                    beginning.put(entry.getKey(), startOffset);
                    positions.putIfAbsent(entry.getKey(), startOffset);
                }
                updateBeginningOffsets(beginning);
                rebalance(partitionLog.keySet());
            }
            Set<TopicPartition> pausedNow = paused();
            Set<TopicPartition> currentAssignment = assignment();
            Map<TopicPartition, List<ConsumerRecord<String, byte[]>>> polled = new LinkedHashMap<>();
            for (TopicPartition tp : partitionLog.keySet()) {
                if (!currentAssignment.contains(tp) || pausedNow.contains(tp)) {
                    continue;
                }
                List<ConsumerRecord<String, byte[]>> log = partitionLog.getOrDefault(tp, List.of());
                long cursor = positions.getOrDefault(tp, 0L);
                List<ConsumerRecord<String, byte[]>> batch = new ArrayList<>();
                for (ConsumerRecord<String, byte[]> record : log) {
                    if (record.offset() >= cursor) {
                        batch.add(record);
                    }
                }
                if (!batch.isEmpty()) {
                    polled.put(tp, batch);
                    positions.put(tp, batch.get(batch.size() - 1).offset() + 1L);
                }
            }
            if (polled.isEmpty()) {
                if (!timeout.isZero()) {
                    try {
                        Thread.sleep(Math.min(10L, Math.max(1L, timeout.toMillis())));
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                }
                return ConsumerRecords.empty();
            }
            return new ConsumerRecords<>(polled, Map.of());
        }

        @Override
        public synchronized void seek(TopicPartition partition, long offset) {
            super.seek(partition, offset);
            positions.put(partition, offset);
        }

        @Override
        public synchronized void commitSync(Map<TopicPartition, OffsetAndMetadata> offsets, Duration timeout) {
            super.commitSync(offsets, timeout);
            offsets.forEach((tp, meta) -> committed.put(tp, meta.offset()));
        }

        @Override
        public synchronized void commitSync(Map<TopicPartition, OffsetAndMetadata> offsets) {
            super.commitSync(offsets);
            offsets.forEach((tp, meta) -> committed.put(tp, meta.offset()));
        }

        Map<TopicPartition, Long> latestCommitted() {
            return Map.copyOf(committed);
        }

        long currentPosition(TopicPartition partition) {
            return positions.getOrDefault(partition, -1L);
        }
    }

    static final class IngressLiveListener {

        private final java.util.function.Consumer<List<Message>> action;

        IngressLiveListener(java.util.function.Consumer<List<Message>> action) {
            this.action = action;
        }

        @QueueListener(
                topic = TopicNames.INGRESS,
                group = INGRESS_GROUP,
                concurrency = 1,
                batch = true,
                batchSize = 500,
                batchIntervalMs = 5,
                groupByKey = false)
        public void onBatch(List<Message> messages) {
            action.accept(messages);
        }
    }

    static final class DeliveryLiveListener {

        private final java.util.function.Consumer<List<Message>> action;

        DeliveryLiveListener(java.util.function.Consumer<List<Message>> action) {
            this.action = action;
        }

        @QueueListener(
                topic = TopicNames.OFFLINE_PUSH,
                group = DELIVERY_GROUP,
                concurrency = 1,
                batch = true,
                batchSize = 200,
                batchIntervalMs = 5,
                groupByKey = false)
        public void onBatch(List<Message> messages) {
            action.accept(messages);
        }
    }
}
