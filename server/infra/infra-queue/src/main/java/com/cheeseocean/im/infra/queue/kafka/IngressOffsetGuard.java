package com.cheeseocean.im.infra.queue.kafka;

import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.consumer.OffsetCommitCallback;
import org.apache.kafka.common.TopicPartition;
import org.slf4j.Logger;
import org.springframework.kafka.listener.BatchListenerFailedException;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.MessageListenerContainer;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * {@code INGRESS} 批消费错误恢复使用的无状态位点、所有权与安全回拨协作者。
 *
 * <p>集中维护偏移量提取、当前分配所有权核验、逐分区安全回拨与回拨失败子容器急停，
 * 使 {@link IngressBatchErrorHandler} 专注错误分类、有限重试与三类暂停状态协调。</p>
 */
final class IngressOffsetGuard {

    private final String topic;
    private final String group;
    private final Logger log;

    IngressOffsetGuard(String topic, String group, Logger log) {
        this.topic = topic;
        this.group = group;
        this.log = log;
    }

    /**
     * 逐分区安全回拨仍合法持有的分区：已失去所有权或已重分配的分区跳过；仍持有但回拨抛异常的分区记录到
     * {@link SeekResult#seekFailures()}，绝不静默放行高位消费。
     */
    SeekResult safeSeekStillOwned(
            Consumer<?, ?> consumer,
            Map<TopicPartition, Long> targetOffsets,
            Set<TopicPartition> skipReassigned) {
        Map<TopicPartition, Long> ownedOffsets = new LinkedHashMap<>();
        Map<TopicPartition, Exception> seekFailures = new LinkedHashMap<>();
        if (targetOffsets.isEmpty()) {
            return new SeekResult(ownedOffsets, seekFailures);
        }
        Set<TopicPartition> assignment = consumer.assignment();
        if (assignment == null || assignment.isEmpty()) {
            return new SeekResult(ownedOffsets, seekFailures);
        }
        for (Map.Entry<TopicPartition, Long> entry : targetOffsets.entrySet()) {
            TopicPartition tp = entry.getKey();
            if (!assignment.contains(tp)) {
                continue;
            }
            ownedOffsets.put(tp, entry.getValue());
            if (skipReassigned.contains(tp)) {
                continue;
            }
            try {
                consumer.seek(tp, entry.getValue());
            } catch (Exception seekException) {
                Set<TopicPartition> afterAssignment = consumer.assignment();
                if (afterAssignment != null && afterAssignment.contains(tp)) {
                    seekFailures.put(tp, seekException);
                    log.error("Failed to seek still-assigned INGRESS partition {} to offset {}: topic={}, group={}",
                            tp, entry.getValue(), topic, group, seekException);
                } else {
                    ownedOffsets.remove(tp);
                    log.warn("Skipped seek for partition {} revoked concurrently: topic={}, group={}",
                            tp, topic, group);
                }
            }
        }
        return new SeekResult(ownedOffsets, seekFailures);
    }

    void stopAffectedChildContainers(
            MessageListenerContainer container,
            Collection<TopicPartition> failedPartitions) {
        Set<MessageListenerContainer> children = Collections.newSetFromMap(new IdentityHashMap<>());
        for (TopicPartition tp : failedPartitions) {
            MessageListenerContainer child = container.getContainerFor(tp.topic(), tp.partition());
            if (child != null && child != container) {
                children.add(child);
            }
        }
        for (MessageListenerContainer child : children) {
            try {
                child.stopAbnormally(() -> {
                });
            } catch (RuntimeException stopEx) {
                log.error("Failed to stop affected child container after seek failure: topic={}, group={}",
                        topic, group, stopEx);
            }
        }
    }

    static int resolveValidatedIndex(
            ConsumerRecords<?, ?> data,
            BatchListenerFailedException batchFailure) {
        ConsumerRecord<?, ?> targetRecord = batchFailure.getRecord();
        if (targetRecord != null) {
            int index = 0;
            for (ConsumerRecord<?, ?> record : data) {
                if (record.topic().equals(targetRecord.topic())
                        && record.partition() == targetRecord.partition()
                        && record.offset() == targetRecord.offset()) {
                    return index;
                }
                index++;
            }
            return -1;
        }
        int index = batchFailure.getIndex();
        return (index >= 0 && index < data.count()) ? index : -1;
    }

    static boolean ownsPartition(Consumer<?, ?> consumer, TopicPartition partition) {
        Set<TopicPartition> assignment = consumer.assignment();
        return assignment != null && assignment.contains(partition);
    }

    static boolean ownsAllPartitions(Consumer<?, ?> consumer, Collection<TopicPartition> partitions) {
        Set<TopicPartition> assignment = consumer.assignment();
        return assignment != null && assignment.containsAll(partitions);
    }

    static boolean isAnyPartitionPauseRequested(
            MessageListenerContainer container,
            Collection<TopicPartition> partitions) {
        for (TopicPartition tp : partitions) {
            if (container.isPartitionPauseRequested(tp)) {
                return true;
            }
        }
        return false;
    }

    static Map<TopicPartition, OffsetAndMetadata> filterOwned(
            Consumer<?, ?> consumer,
            Map<TopicPartition, OffsetAndMetadata> raw) {
        if (raw.isEmpty()) {
            return raw;
        }
        Set<TopicPartition> assignment = consumer.assignment();
        if (assignment == null || assignment.isEmpty()) {
            return Map.of();
        }
        Map<TopicPartition, OffsetAndMetadata> filtered = new LinkedHashMap<>(raw.size());
        for (Map.Entry<TopicPartition, OffsetAndMetadata> entry : raw.entrySet()) {
            if (assignment.contains(entry.getKey())) {
                filtered.put(entry.getKey(), entry.getValue());
            }
        }
        return filtered;
    }

    static Set<TopicPartition> snapshotSet(Set<TopicPartition> raw) {
        if (raw == null || raw.isEmpty()) {
            return Set.of();
        }
        return new LinkedHashSet<>(raw);
    }

    static List<ConsumerRecord<?, ?>> flatten(ConsumerRecords<?, ?> data) {
        List<ConsumerRecord<?, ?>> flat = new ArrayList<>(data.count());
        for (ConsumerRecord<?, ?> record : data) {
            flat.add(record);
        }
        return flat;
    }

    static Map<TopicPartition, Long> firstOffsets(ConsumerRecords<?, ?> data) {
        Map<TopicPartition, Long> offsets = new LinkedHashMap<>();
        for (TopicPartition tp : data.partitions()) {
            List<? extends ConsumerRecord<?, ?>> records = data.records(tp);
            if (!records.isEmpty()) {
                offsets.put(tp, records.get(0).offset());
            }
        }
        return offsets;
    }

    static Map<TopicPartition, Long> firstOffsets(List<ConsumerRecord<?, ?>> records) {
        Map<TopicPartition, Long> offsets = new LinkedHashMap<>();
        for (ConsumerRecord<?, ?> record : records) {
            TopicPartition tp = new TopicPartition(record.topic(), record.partition());
            offsets.putIfAbsent(tp, record.offset());
        }
        return offsets;
    }

    static Map<TopicPartition, OffsetAndMetadata> highestOffsets(ConsumerRecords<?, ?> data) {
        Map<TopicPartition, OffsetAndMetadata> offsets = new LinkedHashMap<>();
        for (TopicPartition tp : data.partitions()) {
            List<? extends ConsumerRecord<?, ?>> records = data.records(tp);
            if (!records.isEmpty()) {
                ConsumerRecord<?, ?> last = records.get(records.size() - 1);
                offsets.put(tp, createOffsetAndMetadata(last.offset() + 1L, last.leaderEpoch()));
            }
        }
        return offsets;
    }

    static Map<TopicPartition, OffsetAndMetadata> highestOffsets(List<ConsumerRecord<?, ?>> records) {
        Map<TopicPartition, OffsetAndMetadata> offsets = new LinkedHashMap<>();
        for (ConsumerRecord<?, ?> record : records) {
            TopicPartition tp = new TopicPartition(record.topic(), record.partition());
            offsets.put(tp, createOffsetAndMetadata(record.offset() + 1L, record.leaderEpoch()));
        }
        return offsets;
    }

    static OffsetAndMetadata createOffsetAndMetadata(long offset, Optional<Integer> leaderEpoch) {
        return new OffsetAndMetadata(offset, leaderEpoch, "");
    }

    static void commitOffsets(
            Consumer<?, ?> consumer,
            MessageListenerContainer container,
            Map<TopicPartition, OffsetAndMetadata> offsets) {
        if (offsets.isEmpty()) {
            return;
        }
        ContainerProperties properties = container.getContainerProperties();
        if (properties == null || properties.isSyncCommits()) {
            Duration timeout = properties == null
                    ? Duration.ofSeconds(60)
                    : properties.getSyncCommitTimeout();
            consumer.commitSync(offsets, timeout);
        } else {
            OffsetCommitCallback callback = properties.getCommitCallback();
            consumer.commitAsync(offsets, callback);
        }
    }

    record SeekResult(
            Map<TopicPartition, Long> ownedOffsets,
            Map<TopicPartition, Exception> seekFailures) {
    }
}
