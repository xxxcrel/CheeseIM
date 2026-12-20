package com.cheeseocean.im.infra.queue.kafka;

import org.apache.kafka.common.TopicPartition;
import org.springframework.kafka.KafkaException;

import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * {@code INGRESS} 批消费在有界重试耗尽后暂停容器时抛出的可定位异常。
 *
 * <p>携带受影响的 {@code topic}、{@code group} 以及各分区未提交恢复位点（{@code recoveryOffsets}），
 * 供故障告警与人工/控制面恢复定位。</p>
 */
public final class IngressBatchConsumptionPausedException extends KafkaException {

    private final String topic;
    private final String group;
    private final Map<TopicPartition, Long> recoveryOffsets;
    private final int attempts;
    private final String reason;

    public IngressBatchConsumptionPausedException(
            String topic,
            String group,
            Map<TopicPartition, Long> recoveryOffsets,
            int attempts,
            String reason,
            Throwable cause) {
        super(buildMessage(topic, group, recoveryOffsets, attempts, reason), Level.ERROR, cause);
        this.topic = topic;
        this.group = group;
        this.recoveryOffsets = Collections.unmodifiableMap(sortedCopy(recoveryOffsets));
        this.attempts = attempts;
        this.reason = reason;
    }

    public String getTopic() {
        return topic;
    }

    public String getGroup() {
        return group;
    }

    public Map<TopicPartition, Long> getRecoveryOffsets() {
        return recoveryOffsets;
    }

    public int getAttempts() {
        return attempts;
    }

    public String getReason() {
        return reason;
    }

    public String formattedRecoveryPositions() {
        return formatRecoveryPositions(recoveryOffsets);
    }

    private static Map<TopicPartition, Long> sortedCopy(Map<TopicPartition, Long> raw) {
        Map<TopicPartition, Long> sorted = new LinkedHashMap<>();
        if (raw == null || raw.isEmpty()) {
            return sorted;
        }
        raw.entrySet().stream()
                .sorted(Comparator
                        .comparing((Map.Entry<TopicPartition, Long> e) -> e.getKey().topic())
                        .thenComparingInt(e -> e.getKey().partition()))
                .forEach(entry -> sorted.put(entry.getKey(), entry.getValue()));
        return sorted;
    }

    private static String buildMessage(
            String topic,
            String group,
            Map<TopicPartition, Long> recoveryOffsets,
            int attempts,
            String reason) {
        return "Paused INGRESS batch consumer after bounded retries exhausted: topic=" + topic
                + ", group=" + group
                + ", attempts=" + attempts
                + ", recoveryPositions=" + formatRecoveryPositions(sortedCopy(recoveryOffsets))
                + ", reason=" + reason;
    }

    private static String formatRecoveryPositions(Map<TopicPartition, Long> recoveryOffsets) {
        return recoveryOffsets.entrySet().stream()
                .map(entry -> "partition=" + entry.getKey().partition() + "@offset=" + entry.getValue())
                .collect(Collectors.joining(", ", "[", "]"));
    }
}
