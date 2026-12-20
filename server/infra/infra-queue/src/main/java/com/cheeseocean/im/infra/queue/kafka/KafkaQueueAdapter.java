package com.cheeseocean.im.infra.queue.kafka;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.event.HistoryEvent;
import com.cheeseocean.im.common.api.event.OfflinePushEvent;
import com.cheeseocean.im.common.api.protocol.ProtoHistoryEventMapper;
import com.cheeseocean.im.common.api.protocol.ProtoMessageMapper;
import com.cheeseocean.im.common.api.protocol.ProtoOfflinePushEventMapper;
import com.cheeseocean.im.common.api.protocol.proto.ProtoHistoryEvent;
import com.cheeseocean.im.common.api.protocol.proto.ProtoMessage;
import com.cheeseocean.im.common.api.protocol.proto.ProtoOfflinePushEvent;
import com.cheeseocean.im.common.core.constants.TopicNames;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import com.cheeseocean.im.common.core.queue.BatchMessageProcessingException;
import com.cheeseocean.im.common.core.queue.KeyedMessage;
import com.cheeseocean.im.common.core.queue.NonRetryableQueueFailure;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import com.cheeseocean.im.common.core.queue.QueueMessageHandler;
import com.cheeseocean.im.common.core.queue.Subscription;
import com.cheeseocean.im.infra.queue.config.QueueProperties;
import com.cheeseocean.im.infra.queue.processor.BatchFailureMappingException;
import com.cheeseocean.im.infra.queue.processor.InFlightTracker;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.InvalidProtocolBufferException;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.CooperativeStickyAssignor;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.springframework.boot.kafka.autoconfigure.KafkaConfigBuilder;
import org.springframework.boot.kafka.autoconfigure.KafkaProperties;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.BatchListenerFailedException;
import org.springframework.kafka.listener.BatchMessageListener;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.ConcurrentMessageListenerContainer;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.MessageListener;
import org.springframework.kafka.support.SendResult;
import org.springframework.util.backoff.FixedBackOff;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 基于 Kafka 的队列收发适配器实现。
 *
 * @author xxxcrel
 */
public class KafkaQueueAdapter implements QueueAdapter {

    private static final int LOW_LATENCY_FETCH_MIN_BYTES = 4 * 1024;
    private static final int BATCH_FETCH_MIN_BYTES = 32 * 1024;
    private static final int MAX_BATCH_FETCH_WAIT_MS = 500;

    private final KafkaTemplate<String, byte[]> kafkaTemplate;
    private final ObjectMapper objectMapper;
    private final KafkaProperties kafkaProperties;
    private final QueueProperties queueProperties;

    public KafkaQueueAdapter(
            KafkaTemplate<String, byte[]> kafkaTemplate,
            ObjectMapper objectMapper,
            KafkaProperties kafkaProperties) {
        this(kafkaTemplate, objectMapper, kafkaProperties, new QueueProperties());
    }

    public KafkaQueueAdapter(
            KafkaTemplate<String, byte[]> kafkaTemplate,
            ObjectMapper objectMapper,
            KafkaProperties kafkaProperties,
            QueueProperties queueProperties) {
        this.kafkaTemplate = kafkaTemplate;
        this.objectMapper = objectMapper;
        this.kafkaProperties = kafkaProperties;
        this.queueProperties = queueProperties;
    }

    @Override
    public void send(String topic, String key, byte[] message) {
        long started = ImMetrics.startTimer();
        try {
            if (queueProperties.getKafka().isTransactionalSend()) {
                // 默认开启事务以兼容强原子批语义；高吞吐场景可配置关闭走幂等直发。
                kafkaTemplate.executeInTransaction(operations -> {
                    awaitBrokerAck(operations.send(topic, key, message), "message");
                    return null;
                });
            } else {
                awaitBrokerAck(kafkaTemplate.send(topic, key, message), "message");
            }
            ImMetrics.queuePublish("kafka", topic, true, started);
        } catch (RuntimeException exception) {
            ImMetrics.queuePublish("kafka", topic, false, started);
            throw exception;
        }
    }

    @Override
    public CompletableFuture<Void> sendAsync(String topic, String key, byte[] message) {
        if (queueProperties.getKafka().isTransactionalSend()) {
            // 事务发送依赖线程绑定的 producer 事务上下文，回退同步提交以维持事务原子性。
            return QueueAdapter.super.sendAsync(topic, key, message);
        }
        long started = ImMetrics.startTimer();
        try {
            CompletableFuture<SendResult<String, byte[]>> sendFuture = kafkaTemplate.send(topic, key, message);
            return sendFuture.handle((result, throwable) -> {
                if (throwable != null) {
                    ImMetrics.queuePublish("kafka", topic, false, started);
                    Throwable cause = throwable instanceof CompletionException
                            && throwable.getCause() != null
                            ? throwable.getCause()
                            : throwable;
                    throw new IllegalStateException("Kafka broker rejected queue message", cause);
                }
                ImMetrics.queuePublish("kafka", topic, true, started);
                return null;
            });
        } catch (RuntimeException exception) {
            ImMetrics.queuePublish("kafka", topic, false, started);
            return CompletableFuture.failedFuture(
                    new IllegalStateException("Failed to publish Kafka queue message", exception));
        }
    }

    @Override
    public void sendBatch(String topic, List<KeyedMessage<byte[]>> messages) {
        if (messages == null || messages.isEmpty()) {
            return;
        }
        long started = ImMetrics.startTimer();
        try {
            if (queueProperties.getKafka().isTransactionalSend()) {
                kafkaTemplate.executeInTransaction(operations -> {
                    publishAllAndAwait(operations, topic, messages);
                    return null;
                });
            } else {
                publishAllAndAwait(kafkaTemplate, topic, messages);
            }
            ImMetrics.queuePublish("kafka", topic, true, started);
        } catch (RuntimeException exception) {
            ImMetrics.queuePublish("kafka", topic, false, started);
            throw exception;
        }
    }

    private void publishAllAndAwait(
            KafkaOperations<String, byte[]> operations,
            String topic,
            List<KeyedMessage<byte[]>> messages) {
        List<CompletableFuture<SendResult<String, byte[]>>> sends = messages.stream()
                .filter(Objects::nonNull)
                .map(message -> operations.send(topic, message.key(), message.payload()))
                .toList();
        for (CompletableFuture<SendResult<String, byte[]>> send : sends) {
            awaitBrokerAck(send, "message batch");
        }
    }

    private void awaitBrokerAck(CompletableFuture<SendResult<String, byte[]>> send, String operation) {
        try {
            send.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while publishing Kafka queue " + operation, e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            throw new IllegalStateException("Kafka broker rejected queue " + operation, cause);
        } catch (RuntimeException e) {
            throw new IllegalStateException("Failed to publish Kafka queue " + operation, e);
        }
    }

    @Override
    public <T> Subscription subscribe(
            String topic,
            String group,
            int concurrency,
            Class<T> payloadType,
            QueueMessageHandler<T> handler) {
        InFlightTracker inFlight = new InFlightTracker();
        ContainerProperties containerProperties = new ContainerProperties(topic);
        containerProperties.setGroupId(group);
        configureReliableAcknowledgment(containerProperties);
        containerProperties.setMessageListener((MessageListener<String, byte[]>) record -> {
            inFlight.enter();
            try {
                handler.handle(deserialize(record.value(), payloadType));
            } catch (Exception e) {
                throw new IllegalStateException("Failed to deserialize Kafka queue message", e);
            } finally {
                inFlight.exit();
            }
        });
        ConcurrentMessageListenerContainer<String, byte[]> container =
                new ConcurrentMessageListenerContainer<>(consumerFactory(group), containerProperties);
        configureFailureHandling(container);
        container.setConcurrency(Math.max(1, concurrency));
        container.start();
        return new KafkaControlledSubscription(group, topic, container, inFlight, null);
    }

    @Override
    public <T> Subscription subscribeBatch(
            String topic, String group, int concurrency, int batchSize,
            long batchIntervalMs, Class<T> payloadType,
            QueueMessageHandler<List<KeyedMessage<T>>> handler) {
        InFlightTracker inFlight = new InFlightTracker();
        ContainerProperties properties = new ContainerProperties(topic);
        properties.setGroupId(group);
        properties.setAckMode(ContainerProperties.AckMode.BATCH);
        properties.setSyncCommits(true);
        properties.setMessageListener((BatchMessageListener<String, byte[]>) records -> {
            inFlight.enter();
            try {
                if (records == null || records.isEmpty()) {
                    return;
                }
                // 按原始顺序解码：遇到首个确定性载荷损坏即截断，先完成正常前缀，再经统一 DLT 恢复器隔离坏记录。
                List<KeyedMessage<T>> batch = new ArrayList<>(records.size());
                ConsumerRecord<String, byte[]> malformedRecord = null;
                Exception malformedCause = null;
                for (int i = 0; i < records.size(); i++) {
                    ConsumerRecord<String, byte[]> record = records.get(i);
                    try {
                        batch.add(new KeyedMessage<>(record.key(), deserialize(record.value(), payloadType)));
                    } catch (Exception e) {
                        if (!isDeterministicMalformedPayloadException(e)) {
                            throw new IllegalStateException(
                                    "Unexpected error while decoding Kafka queue batch: topic=" + topic
                                            + ", group=" + group
                                            + ", partition=" + record.partition()
                                            + ", offset=" + record.offset(),
                                    e);
                        }
                        malformedRecord = record;
                        malformedCause = e;
                        break;
                    }
                }
                if (!batch.isEmpty()) {
                    invokeBatchHandler(topic, group, records, batch, handler);
                }
                if (malformedRecord != null) {
                    MalformedPayloadException malformedFailure = new MalformedPayloadException(
                            "Malformed Kafka queue payload: topic=" + topic
                                    + ", group=" + group
                                    + ", partition=" + malformedRecord.partition()
                                    + ", offset=" + malformedRecord.offset(),
                            malformedCause);
                    throw new BatchListenerFailedException(
                            malformedFailure.getMessage(), malformedFailure, malformedRecord);
                }
            } finally {
                inFlight.exit();
            }
        });
        ConcurrentMessageListenerContainer<String, byte[]> container =
                new ConcurrentMessageListenerContainer<>(consumerFactory(group, batchSize, batchIntervalMs), properties);
        CommonErrorHandler errorHandler = createBatchErrorHandler(topic, group);
        container.setCommonErrorHandler(errorHandler);
        container.setConcurrency(Math.max(1, concurrency));
        container.start();
        IngressBatchErrorHandler ingressErrorHandler =
                errorHandler instanceof IngressBatchErrorHandler ingress ? ingress : null;
        return new KafkaControlledSubscription(group, topic, container, inFlight, ingressErrorHandler);
    }

    private <T> void invokeBatchHandler(
            String topic,
            String group,
            List<ConsumerRecord<String, byte[]>> records,
            List<KeyedMessage<T>> batch,
            QueueMessageHandler<List<KeyedMessage<T>>> handler) {
        try {
            handler.handle(batch);
        } catch (BatchMessageProcessingException indexed) {
            int localIndex = indexed.getFailedIndex();
            if (localIndex < 0 || localIndex >= batch.size()) {
                throw new BatchFailureMappingException(
                        "Batch failedIndex out of bounds: localIndex=" + localIndex
                                + ", businessBatchSize=" + batch.size()
                                + ", rawBatchSize=" + records.size()
                                + ", topic=" + topic
                                + ", group=" + group
                                + ", detail=" + indexed.getMessage());
            }
            if (containsBatchListenerFailedException(indexed.getCause())) {
                throw new BatchFailureMappingException(
                        "BatchMessageProcessingException cause must not contain native BatchListenerFailedException: "
                                + "topic=" + topic + ", group=" + group + ", localIndex=" + localIndex);
            }
            throw new BatchListenerFailedException(indexed.getMessage(), indexed, records.get(localIndex));
        } catch (Exception e) {
            if (containsBatchListenerFailedException(e)) {
                throw new BatchFailureMappingException(
                        "Native BatchListenerFailedException bypass is forbidden; report BatchMessageProcessingException instead: "
                                + "topic=" + topic + ", group=" + group + ", detail=" + e.getMessage());
            }
            if (e instanceof BatchFailureMappingException mappingException) {
                throw mappingException;
            }
            // 非 INGRESS 单条批次明确抛出终态不可重试异常时，直接定位唯一记录以保留 0 退避快路径（兼容 OFFLINE_PUSH）。
            if (!TopicNames.INGRESS.equals(topic)
                    && batch.size() == 1
                    && isNonRetryableFailure(e)) {
                throw new BatchListenerFailedException(e.getMessage(), e, records.get(0));
            }
            throw new IllegalStateException(
                    "Failed to process Kafka queue batch: topic=" + topic + ", group=" + group, e);
        }
    }

    private static final class KafkaControlledSubscription implements Subscription {

        private final String listenerId;
        private final String topic;
        private final ConcurrentMessageListenerContainer<String, byte[]> container;
        private final InFlightTracker inFlight;
        private final IngressBatchErrorHandler ingressErrorHandler;
        private final AtomicBoolean paused = new AtomicBoolean(false);

        private KafkaControlledSubscription(
                String listenerId,
                String topic,
                ConcurrentMessageListenerContainer<String, byte[]> container,
                InFlightTracker inFlight,
                IngressBatchErrorHandler ingressErrorHandler) {
            this.listenerId = listenerId;
            this.topic = topic;
            this.container = container;
            this.inFlight = inFlight;
            this.ingressErrorHandler = ingressErrorHandler;
        }

        @Override
        public void unsubscribe() {
            container.stop();
        }

        @Override
        public String listenerId() {
            return listenerId;
        }

        @Override
        public String topic() {
            return topic;
        }

        @Override
        public String backend() {
            return "kafka";
        }

        @Override
        public boolean supportsPause() {
            return true;
        }

        @Override
        public void pause() {
            if (paused.compareAndSet(false, true)) {
                container.pause();
            }
        }

        @Override
        public void resume() {
            paused.set(false);
            if (ingressErrorHandler != null) {
                ingressErrorHandler.resumePausedPartitions(container);
            }
            container.resume();
        }

        @Override
        public boolean isPaused() {
            return paused.get()
                    || container.isPauseRequested()
                    || container.isContainerPaused()
                    || (ingressErrorHandler != null && ingressErrorHandler.hasActivePausedPartitions(container));
        }

        @Override
        public int inFlight() {
            return inFlight.current();
        }

        @Override
        public boolean awaitInFlight(Duration timeout) {
            return inFlight.awaitZero(timeout);
        }
    }

    /**
     * 与 {@link com.cheeseocean.im.infra.queue.chronicle.ChronicleQueueAdapter} 对齐的反序列化策略：
     * <ul>
     *   <li>{@code byte[]}：透传原始字节，由消费侧自行解析 Protobuf</li>
     *   <li>{@link com.cheeseocean.im.common.api.dto.message.Message} / {@link com.cheeseocean.im.common.api.event.HistoryEvent} /
     *       {@link com.cheeseocean.im.common.api.event.OfflinePushEvent}：原生 Protobuf 反序列化</li>
     *   <li>其它类型：Jackson JSON 反序列化</li>
     * </ul>
     */
    @SuppressWarnings("unchecked")
    private <T> T deserialize(byte[] payload, Class<T> payloadType) throws Exception {
        if (payloadType == byte[].class) {
            return (T) payload;
        }
        if (payload == null) {
            throw new InvalidProtocolBufferException("Null Kafka queue payload for " + payloadType.getSimpleName());
        }
        if (payloadType == Message.class) {
            return (T) ProtoMessageMapper.fromProto(
                    ProtoMessage.parseFrom(payload));
        }
        if (payloadType == HistoryEvent.class) {
            return (T) ProtoHistoryEventMapper.fromProto(
                    ProtoHistoryEvent.parseFrom(payload));
        }
        if (payloadType == OfflinePushEvent.class) {
            return (T) ProtoOfflinePushEventMapper.fromProto(
                    ProtoOfflinePushEvent.parseFrom(payload));
        }
        return objectMapper.readValue(payload, payloadType);
    }

    private static boolean isDeterministicMalformedPayloadException(Throwable throwable) {
        return throwable instanceof InvalidProtocolBufferException
                || throwable instanceof JsonProcessingException
                || throwable instanceof IllegalArgumentException;
    }

    ConsumerFactory<String, byte[]> consumerFactory(String group) {
        return consumerFactory(group, null, 0L);
    }

    ConsumerFactory<String, byte[]> consumerFactory(
            String group,
            Integer maxPollRecords,
            long batchIntervalMs) {
        Map<String, Object> config = new HashMap<>(KafkaConfigBuilder.of(kafkaProperties).consumer().build());
        config.put(ConsumerConfig.GROUP_ID_CONFIG, group);
        config.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        // producer 的 ACK 先于 commit；禁止读取未提交或已 abort 的事件以维持事务批次可见性。
        config.put(ConsumerConfig.ISOLATION_LEVEL_CONFIG, "read_committed");
        config.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        config.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG,
                ByteArrayDeserializer.class);
        config.putIfAbsent(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "latest");
        // 滚动扩缩容期间使用协作粘性分配器，避免全组 Stop-The-World rebalance。
        config.putIfAbsent(ConsumerConfig.PARTITION_ASSIGNMENT_STRATEGY_CONFIG,
                CooperativeStickyAssignor.class.getName());
        String staticNodeId = System.getenv("CHEESEIM_NODE_ID");
        if (staticNodeId != null && !staticNodeId.isBlank()) {
            config.putIfAbsent(ConsumerConfig.GROUP_INSTANCE_ID_CONFIG, staticNodeId.trim() + "-" + group);
        }
        config.putIfAbsent(ConsumerConfig.SESSION_TIMEOUT_MS_CONFIG, 30_000);
        config.putIfAbsent(ConsumerConfig.MAX_POLL_INTERVAL_MS_CONFIG, 300_000);
        if (maxPollRecords != null) {
            config.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, maxPollRecords);
        }
        if (batchIntervalMs > 0L) {
            int fetchMaxWaitMs = (int) Math.min(MAX_BATCH_FETCH_WAIT_MS, Math.max(1L, batchIntervalMs));
            int fetchMinBytes = batchIntervalMs <= 5L ? LOW_LATENCY_FETCH_MIN_BYTES : BATCH_FETCH_MIN_BYTES;
            config.putIfAbsent(ConsumerConfig.FETCH_MIN_BYTES_CONFIG, fetchMinBytes);
            config.putIfAbsent(ConsumerConfig.FETCH_MAX_WAIT_MS_CONFIG, fetchMaxWaitMs);
        }
        return new DefaultKafkaConsumerFactory<>(config);
    }

    void configureReliableAcknowledgment(ContainerProperties containerProperties) {
        // 默认 RECORD 逐条同步提交；高吞吐场景可配置为 BATCH 按 poll 批次提交以降低 broker commit 频次。
        ContainerProperties.AckMode ackMode = "BATCH".equalsIgnoreCase(
                queueProperties.getKafka().getSingleConsumerAckMode())
                ? ContainerProperties.AckMode.BATCH
                : ContainerProperties.AckMode.RECORD;
        containerProperties.setAckMode(ackMode);
        containerProperties.setSyncCommits(true);
    }

    void configureFailureHandling(ConcurrentMessageListenerContainer<String, byte[]> container) {
        container.setCommonErrorHandler(createErrorHandler());
    }

    void configureBatchFailureHandling(
            ConcurrentMessageListenerContainer<String, byte[]> container,
            String topic,
            String group) {
        container.setCommonErrorHandler(createBatchErrorHandler(topic, group));
    }

    CommonErrorHandler createBatchErrorHandler(String topic, String group) {
        FixedBackOff backOff = configuredConsumerBackOff();
        if (TopicNames.INGRESS.equals(topic)) {
            return createIngressBatchErrorHandler(topic, group, backOff);
        }
        return createBatchDefaultErrorHandler(backOff);
    }

    IngressBatchErrorHandler createIngressBatchErrorHandler(String topic, String group, FixedBackOff backOff) {
        return new IngressBatchErrorHandler(topic, group, createDeadLetterRecoverer(), backOff);
    }

    DefaultErrorHandler createErrorHandler() {
        return createErrorHandler(configuredConsumerBackOff());
    }

    DefaultErrorHandler createErrorHandler(FixedBackOff backOff) {
        DefaultErrorHandler errorHandler = new DefaultErrorHandler(
                createDeadLetterRecoverer(), backOff);
        errorHandler.setBackOffFunction((record, exception) ->
                isNonRetryableFailure(exception) ? new FixedBackOff(0L, 0L) : null);
        errorHandler.setAckAfterHandle(true);
        errorHandler.setCommitRecovered(true);
        return errorHandler;
    }

    DefaultErrorHandler createBatchDefaultErrorHandler(FixedBackOff backOff) {
        DefaultErrorHandler errorHandler = new DefaultErrorHandler(
                createDeadLetterRecoverer(), backOff);
        errorHandler.setBackOffFunction((record, exception) -> {
            BatchListenerFailedException batchFailure =
                    IngressBatchErrorHandler.extractDirectBatchListenerFailedException(exception);
            return batchFailure != null && isNonRetryableFailure(batchFailure)
                    ? new FixedBackOff(0L, 0L)
                    : null;
        });
        errorHandler.setAckAfterHandle(true);
        errorHandler.setCommitRecovered(true);
        return errorHandler;
    }

    private FixedBackOff configuredConsumerBackOff() {
        QueueProperties.Consumer consumer = queueProperties.getConsumer();
        return new FixedBackOff(
                consumer.getRetryIntervalMillis(),
                Math.max(0, consumer.getMaxAttempts() - 1L));
    }

    private VerifiedDeadLetterPublishingRecoverer createDeadLetterRecoverer() {
        return new VerifiedDeadLetterPublishingRecoverer(kafkaTemplate, this::dltDestination);
    }

    private static boolean containsBatchListenerFailedException(Throwable throwable) {
        Throwable cursor = throwable;
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        while (cursor != null && visited.add(cursor)) {
            if (cursor instanceof BatchListenerFailedException) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    private static boolean isNonRetryableFailure(Throwable throwable) {
        Throwable cursor = throwable;
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        while (cursor != null && visited.add(cursor)) {
            if (cursor instanceof NonRetryableQueueFailure failure && failure.isNonRetryable()) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    TopicPartition dltDestination(ConsumerRecord<?, ?> record, Exception exception) {
        if (record == null || record.topic() == null || record.topic().isBlank() || record.partition() < 0) {
            throw new IllegalArgumentException(
                    "Cannot resolve DLT destination without valid source topic and non-negative partition: " + record);
        }
        return new TopicPartition(record.topic() + ".DLT", record.partition());
    }

    /**
     * 仅表示经确定性解码失败认定的坏载荷异常，供统一 DLT 恢复器立即隔离。
     */
    private static final class MalformedPayloadException extends IllegalArgumentException
            implements NonRetryableQueueFailure {

        private MalformedPayloadException(String message, Throwable cause) {
            super(message, cause);
        }

        @Override
        public boolean isNonRetryable() {
            return true;
        }
    }
}
