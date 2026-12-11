package com.cheeseocean.im.infra.queue.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/**
 * 消息队列基础设施配置属性。
 *
 * @author xxxcrel
 */
@Data
@ConfigurationProperties(prefix = "cheeseim.queue")
public class QueueProperties {

    private String type = "chronicle";
    private String dataDir = "data/queue";
    private int pollIntervalMillis = 100;
    private Consumer consumer = new Consumer();
    private Chronicle chronicle = new Chronicle();
    private Kafka kafka = new Kafka();
    private Map<String, Listener> listeners = new HashMap<>();

    public void setConsumer(Consumer consumer) {
        this.consumer = consumer == null ? new Consumer() : consumer;
    }

    public void setChronicle(Chronicle chronicle) {
        this.chronicle = chronicle == null ? new Chronicle() : chronicle;
    }

    public void setKafka(Kafka kafka) {
        this.kafka = kafka == null ? new Kafka() : kafka;
    }

    public void setListeners(Map<String, Listener> listeners) {
        this.listeners = listeners == null ? new HashMap<>() : new HashMap<>(listeners);
    }

    /**
     * 以稳定 consumer group 作为运维配置键；未配置项回退到注解声明的业务默认值。
     */
    public ListenerSettings resolveListener(
            String group,
            int defaultConcurrency,
            int defaultBatchSize,
            long defaultBatchIntervalMillis) {
        Listener listener = listeners.get(group);
        return new ListenerSettings(
                positive(listener == null ? null : listener.getConcurrency(), defaultConcurrency),
                positive(listener == null ? null : listener.getBatchSize(), defaultBatchSize),
                positive(listener == null ? null : listener.getBatchIntervalMillis(), defaultBatchIntervalMillis));
    }

    public Path topicDir(String topic) {
        return Path.of(dataDir).resolve(topic);
    }

    /**
     * 返回指定 topic 分片的物理目录；单分片模式保持既有 topic 根目录兼容。
     */
    public Path partitionDir(String topic, int partition) {
        if (chronicle.getPartitions() <= 1) {
            return topicDir(topic);
        }
        return topicDir(topic).resolve("p" + Math.max(0, partition));
    }

    private static int positive(Integer configured, int fallback) {
        return configured == null ? Math.max(1, fallback) : Math.max(1, configured);
    }

    private static long positive(Long configured, long fallback) {
        return configured == null ? Math.max(1L, fallback) : Math.max(1L, configured);
    }

    /** Chronicle 单机队列分片与本地消费并发配置。 */
    @Data
    public static class Chronicle {

        /** 每个 topic 的本地分片数；默认为 1 保持兼容，调大后按 key 哈希保序并行消费。 */
        private int partitions = 1;

        public void setPartitions(int partitions) {
            this.partitions = Math.max(1, partitions);
        }
    }

    /** Kafka 吞吐与投递模式开关，默认保持强事务与单条 ACK 兼容既有行为。 */
    @Data
    public static class Kafka {

        /** 是否对每次 send/sendBatch 开启 Kafka 2PC 事务；高吞吐场景配合上下游幂等可关闭以消除事务协调器瓶颈。 */
        private boolean transactionalSend = true;
        /** 单条监听器的提交粒度：RECORD（默认逐条同步提交）或 BATCH（按 poll 批提交）。 */
        private String singleConsumerAckMode = "RECORD";

        public void setSingleConsumerAckMode(String singleConsumerAckMode) {
            this.singleConsumerAckMode = singleConsumerAckMode == null ? "RECORD" : singleConsumerAckMode;
        }
    }

    /** 两种队列后端共享的消费失败策略。maxAttempts 包含首次执行。 */
    @Data
    public static class Consumer {

        private int maxAttempts = 3;
        private long retryIntervalMillis = 1_000L;

        public void setMaxAttempts(int maxAttempts) {
            this.maxAttempts = Math.max(1, maxAttempts);
        }

        public void setRetryIntervalMillis(long retryIntervalMillis) {
            this.retryIntervalMillis = Math.max(0L, retryIntervalMillis);
        }
    }

    /** 单个稳定 consumer group 的吞吐参数；group 身份本身禁止由环境变量漂移。 */
    @Data
    public static class Listener {

        private Integer concurrency;
        private Integer batchSize;
        private Long batchIntervalMillis;
    }

    public record ListenerSettings(int concurrency, int batchSize, long batchIntervalMillis) {
    }
}
