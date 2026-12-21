package com.cheeseocean.im.infra.queue.kafka;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.HashMap;
import java.util.Map;

/**
 * Kafka 主链路 topic 与 DLT 的部署契约。
 *
 * <p>支持按 topic 独立声明分区数（{@code topicPartitions}），使热点主题（如 delivery/ingress/group-fanout）
 * 独立扩容至 64/128 分区，同时保证每个 {@code .DLT} 主题自动继承其主主题分区数以维持同分区投递契约。</p>
 *
 * @author xxxcrel
 */
@Data
@ConfigurationProperties(prefix = "cheeseim.queue.kafka.topics")
public class KafkaTopicProperties {
    private boolean autoCreateEnabled;
    private int partitions = 12;
    private Map<String, Integer> topicPartitions = new HashMap<>();
    private short replicationFactor = 3;
    private long retentionMs = 604_800_000L;
    private int minInSyncReplicas = 2;

    /**
     * 解析指定主 topic 或其 {@code .DLT} topic 应遵循的分区数契约。
     */
    public int partitionsFor(String topicName) {
        if (topicName == null || topicName.isBlank()) {
            return partitions;
        }
        String baseName = topicName.endsWith(".DLT")
                ? topicName.substring(0, topicName.length() - 4)
                : topicName;
        Integer override = topicPartitions.get(baseName);
        return override != null ? override : partitions;
    }
}
