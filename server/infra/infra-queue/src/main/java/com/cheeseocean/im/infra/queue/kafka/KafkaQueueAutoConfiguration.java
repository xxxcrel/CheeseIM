package com.cheeseocean.im.infra.queue.kafka;

import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.kafka.autoconfigure.KafkaAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.util.StringUtils;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Kafka 队列写入配置。
 *
 * <p>事件经 {@code QueueAdapter} 传递原始字节；这里不提供对象或字符串模板，避免绕过队列序列化契约形成第二条消息路径。</p>
 *
 * @author xxxcrel
 */
@AutoConfiguration(after = KafkaAutoConfiguration.class)
@ConditionalOnProperty(prefix = "cheeseim.queue", name = "type", havingValue = "kafka")
public class KafkaQueueAutoConfiguration {

    @Value("${spring.kafka.bootstrap-servers:localhost:9092}")
    private String bootstrapServers;

    @Value("${cheeseim.queue.kafka.transaction-id-prefix:}")
    private String transactionIdPrefix;

    @Value("${cheeseim.queue.kafka.transactional-send:true}")
    private boolean transactionalSend;

    @Value("${spring.kafka.producer.delivery-timeout-ms:15000}")
    private int producerDeliveryTimeoutMs;

    @Value("${spring.kafka.producer.request-timeout-ms:5000}")
    private int producerRequestTimeoutMs;

    @Value("${spring.kafka.producer.max-block-ms:5000}")
    private long producerMaxBlockMs;

    @Value("${spring.application.name:cheeseim}")
    private String applicationName;

    @Value("${HOSTNAME:local}")
    private String hostname;

    @Value("${spring.kafka.producer.acks:all}")
    private String producerAcks;

    @Value("${spring.kafka.producer.retries:3}")
    private int producerRetries;

    @Value("${spring.kafka.producer.batch-size:65536}")
    private int producerBatchSize;

    @Value("${spring.kafka.producer.linger-ms:5}")
    private int producerLingerMs;

    @Value("${spring.kafka.producer.buffer-memory:67108864}")
    private long producerBufferMemory;

    @Value("${spring.kafka.producer.compression-type:lz4}")
    private String producerCompressionType;

    @Bean
    public ProducerFactory<String, byte[]> byteProducerFactory() {
        String resolvedAcks = StringUtils.hasText(producerAcks) ? producerAcks.trim() : "all";
        boolean idempotent = "all".equalsIgnoreCase(resolvedAcks) || "-1".equals(resolvedAcks);
        Map<String, Object> configProps = new HashMap<>();
        configProps.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        configProps.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        configProps.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class);
        configProps.put(ProducerConfig.ACKS_CONFIG, resolvedAcks);
        configProps.put(ProducerConfig.RETRIES_CONFIG, Math.max(0, producerRetries));
        configProps.put(ProducerConfig.BATCH_SIZE_CONFIG, Math.max(1024, producerBatchSize));
        configProps.put(ProducerConfig.LINGER_MS_CONFIG, Math.max(0, producerLingerMs));
        configProps.put(ProducerConfig.BUFFER_MEMORY_CONFIG, Math.max(1024L * 1024L, producerBufferMemory));
        configProps.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, idempotent);
        int boundedRequestTimeout = Math.max(1_000, producerRequestTimeoutMs);
        int boundedDeliveryTimeout = Math.max(boundedRequestTimeout + Math.max(0, producerLingerMs), producerDeliveryTimeoutMs);
        configProps.put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, boundedRequestTimeout);
        configProps.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, boundedDeliveryTimeout);
        configProps.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, Math.max(1_000L, producerMaxBlockMs));
        if (StringUtils.hasText(producerCompressionType)) {
            configProps.put(ProducerConfig.COMPRESSION_TYPE_CONFIG, producerCompressionType.trim());
        }
        DefaultKafkaProducerFactory<String, byte[]> producerFactory = new DefaultKafkaProducerFactory<>(configProps);
        if (transactionalSend) {
            producerFactory.setTransactionIdPrefix(resolveTransactionIdPrefix());
        }
        return producerFactory;
    }

    private String resolveTransactionIdPrefix() {
        if (StringUtils.hasText(transactionIdPrefix)) {
            return transactionIdPrefix;
        }
        // transaction.id 必须在同一 Kafka 集群的并行 JVM 间唯一，不能只依赖可能重复的 hostname。
        return applicationName + "-" + hostname + "-" + UUID.randomUUID() + "-queue-";
    }

    @Bean
    public KafkaTemplate<String, byte[]> byteKafkaTemplate() {
        KafkaTemplate<String, byte[]> template = new KafkaTemplate<>(byteProducerFactory());
        // 单条消息依赖 Kafka 幂等 producer，不应被批量事务配置强制要求事务上下文。
        template.setAllowNonTransactional(true);
        return template;
    }
}
