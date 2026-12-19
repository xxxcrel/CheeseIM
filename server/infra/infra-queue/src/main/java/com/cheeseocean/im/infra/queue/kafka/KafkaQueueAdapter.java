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
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import com.cheeseocean.im.common.core.queue.BatchMessageProcessingException;
import com.cheeseocean.im.common.core.queue.KeyedMessage;
import com.cheeseocean.im.common.core.queue.NonRetryableQueueFailure;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import com.cheeseocean.im.common.core.queue.QueueMessageHandler;
import com.cheeseocean.im.common.core.queue.Subscription;
import com.cheeseocean.im.infra.queue.config.QueueProperties;
import com.cheeseocean.im.infra.queue.processor.InFlightTracker;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.CooperativeStickyAssignor;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.kafka.autoconfigure.KafkaConfigBuilder;
import org.springframework.boot.kafka.autoconfigure.KafkaProperties;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.BatchListenerFailedException;
import org.springframework.kafka.listener.BatchMessageListener;
import org.springframework.kafka.listener.ConcurrentMessageListenerContainer;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.MessageListener;
import org.springframework.kafka.support.SendResult;
import org.springframework.util.backoff.FixedBackOff;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 基于 Kafka 的队列收发适配器实现。
 *
 * @author xxxcrel
 */
public class KafkaQueueAdapter implements QueueAdapter {

    private static final Logger log = LoggerFactory.getLogger(KafkaQueueAdapter.class);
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
        return new KafkaControlledSubscription(group, topic, container, inFlight);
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
                List<KeyedMessage<T>> batch = new ArrayList<>(records.size());
                List<Integer> originalIndices = new ArrayList<>(records.size());
                for (int i = 0; i < records.size(); i++) {
                    ConsumerRecord<String, byte[]> record = records.get(i);
                    try {
                        batch.add(new KeyedMessage<>(record.key(), deserialize(record.value(), payloadType)));
                        originalIndices.add(i);
                    } catch (Exception e) {
                        // 单条反序列化失败直接旁路发送至 .DLT，避免在 handler 未执行前抛 BatchListenerFailedException 误提交前序记录。
                        publishMalformedRecordToDlt(record, e);
                    }
                }
                if (batch.isEmpty()) {
                    return;
                }
                try {
                    handler.handle(batch);
                } catch (BatchListenerFailedException e) {
                    throw e;
                } catch (Exception e) {
                    BatchMessageProcessingException indexed = BatchMessageProcessingException.unwrap(e);
                    if (indexed != null) {
                        int localIndex = indexed.getFailedIndex();
                        int mappedIndex = (localIndex >= 0 && localIndex < originalIndices.size())
                                ? originalIndices.get(localIndex)
                                : Math.min(Math.max(0, localIndex), Math.max(0, records.size() - 1));
                        throw new BatchListenerFailedException(indexed.getMessage(), indexed, mappedIndex);
                    }
                    throw new IllegalStateException("Failed to process Kafka queue batch", e);
                }
            } finally {
                inFlight.exit();
            }
        });
        ConcurrentMessageListenerContainer<String, byte[]> container =
                new ConcurrentMessageListenerContainer<>(consumerFactory(group, batchSize, batchIntervalMs), properties);
        configureFailureHandling(container);
        container.setConcurrency(Math.max(1, concurrency));
        container.start();
        return new KafkaControlledSubscription(group, topic, container, inFlight);
    }

    private static final class KafkaControlledSubscription implements Subscription {

        private final String listenerId;
        private final String topic;
        private final ConcurrentMessageListenerContainer<String, byte[]> container;
        private final InFlightTracker inFlight;
        private final AtomicBoolean paused = new AtomicBoolean(false);

        private KafkaControlledSubscription(
                String listenerId,
                String topic,
                ConcurrentMessageListenerContainer<String, byte[]> container,
                InFlightTracker inFlight) {
            this.listenerId = listenerId;
            this.topic = topic;
            this.container = container;
            this.inFlight = inFlight;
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
            if (paused.compareAndSet(true, false)) {
                container.resume();
            }
        }

        @Override
        public boolean isPaused() {
            return paused.get() || container.isPauseRequested();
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

    private void publishMalformedRecordToDlt(ConsumerRecord<String, byte[]> record, Exception cause) {
        TopicPartition dltDest = dltDestination(record, cause);
        ProducerRecord<String, byte[]> dltRecord =
                new ProducerRecord<>(
                        dltDest.topic(),
                        dltDest.partition() >= 0 ? dltDest.partition() : null,
                        record.key(),
                        record.value());
        try {
            kafkaTemplate.send(dltRecord).get(10, TimeUnit.SECONDS);
            log.warn("Routed malformed batch record directly to DLT: topic={}, partition={}, offset={}",
                    record.topic(), record.partition(), record.offset(), cause);
        } catch (Exception dltException) {
            if (dltException instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new IllegalStateException(
                    "Failed to publish malformed Kafka record to DLT: topic=" + record.topic()
                            + ", offset=" + record.offset(),
                    dltException);
        }
    }

    private static final int LOW_LATENCY_FETCH_MIN_BYTES = 4 * 1024;
    private static final int BATCH_FETCH_MIN_BYTES = 32 * 1024;
    private static final int MAX_BATCH_FETCH_WAIT_MS = 500;

    private ConsumerFactory<String, byte[]> consumerFactory(String group) {
        return consumerFactory(group, null, 0L);
    }

    private ConsumerFactory<String, byte[]> consumerFactory(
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

    DefaultErrorHandler createErrorHandler() {
        QueueProperties.Consumer consumer = queueProperties.getConsumer();
        return createErrorHandler(new FixedBackOff(
                consumer.getRetryIntervalMillis(),
                Math.max(0, consumer.getMaxAttempts() - 1L)));
    }

    DefaultErrorHandler createErrorHandler(FixedBackOff backOff) {
        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(
                kafkaTemplate, this::dltDestination);
        // DLT broker ACK 失败时继续抛出，不能在毒消息尚未可靠落入 DLT 时推进原 topic offset。
        recoverer.setFailIfSendResultIsError(true);
        DefaultErrorHandler errorHandler = new DefaultErrorHandler(
                recoverer, backOff);
        errorHandler.setBackOffFunction((record, exception) ->
                isNonRetryableFailure(exception) ? new FixedBackOff(0L, 0L) : null);
        errorHandler.setAckAfterHandle(true);
        errorHandler.setCommitRecovered(true);
        return errorHandler;
    }

    private static boolean isNonRetryableFailure(Throwable throwable) {
        Throwable cursor = throwable;
        while (cursor != null) {
            if (cursor instanceof NonRetryableQueueFailure failure && failure.isNonRetryable()) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    TopicPartition dltDestination(ConsumerRecord<?, ?> record, Exception exception) {
        return new TopicPartition(record.topic() + ".DLT", record.partition());
    }
}
