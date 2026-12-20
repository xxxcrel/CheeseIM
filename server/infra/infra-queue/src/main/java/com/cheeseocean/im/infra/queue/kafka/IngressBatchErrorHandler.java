package com.cheeseocean.im.infra.queue.kafka;

import com.cheeseocean.im.common.core.metrics.ImMetrics;
import com.cheeseocean.im.common.core.queue.NonRetryableQueueFailure;
import com.cheeseocean.im.infra.queue.processor.BatchFailureMappingException;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.consumer.OffsetCommitCallback;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.WakeupException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.KafkaException;
import org.springframework.kafka.listener.BatchListenerFailedException;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.ListenerExecutionFailedException;
import org.springframework.kafka.listener.ListenerUtils;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.util.backoff.BackOff;
import org.springframework.util.backoff.BackOffExecution;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * {@code INGRESS} 批消费位点保护错误处理器。
 *
 * <p>复用 Spring Kafka 原生 {@link ListenerUtils#conditionalSleepWithPoll}、
 * {@link MessageListenerContainer#pausePartition} / {@link MessageListenerContainer#resumePartition}
 * 与 {@link VerifiedDeadLetterPublishingRecoverer}，强制约束以下不变量：
 * <ul>
 *   <li>{@link #isAckAfterHandle()} 恒为 {@code false}，错误路径永不隐式提交整批位点；</li>
 *   <li>仅当位置明确、前序已安全提交且消费端仍合法持有目标分区时，才隔离单条确定性坏记录，
 *       且必须获得 {@code <topic>.DLT} 同分区 broker ACK 后才推进该条位点；</li>
 *   <li>无索引系统异常、映射异常、DLT 发布失败或可重试单条耗尽时，执行有界重试并仅暂停受影响分区，
 *       不阻断同容器健康分区消费；</li>
 *   <li>重平衡撤销或重分配分区时，绝不对失去所有权的旧批次继续执行业务、发布 DLT 或提交位点，
 *       且逐分区安全回拨仍合法持有的分区；无法证明回拨安全时立即停止受影响子容器强制重载位点；</li>
 *   <li>重试休眠结束时精确恢复非外部暂停的当前已分配分区（含重平衡新分配分区），
 *       绝不错误解除控制面暂停或运维单独暂停的分区。</li>
 * </ul>
 */
final class IngressBatchErrorHandler implements CommonErrorHandler {

    private static final Logger log = LoggerFactory.getLogger(IngressBatchErrorHandler.class);

    private final String topic;
    private final String group;
    private final VerifiedDeadLetterPublishingRecoverer dltRecoverer;
    private final BackOff backOff;
    private final Map<Thread, RetryWindow> activeRetries = new ConcurrentHashMap<>();
    private final Map<Thread, Map<TopicPartition, RecordRetryState>> retryStates = new ConcurrentHashMap<>();
    private final Set<TopicPartition> errorPausedPartitions = ConcurrentHashMap.newKeySet();
    private final AtomicReference<IngressBatchConsumptionPausedException> lastPauseException = new AtomicReference<>();

    IngressBatchErrorHandler(
            String topic,
            String group,
            VerifiedDeadLetterPublishingRecoverer dltRecoverer,
            BackOff backOff) {
        this.topic = topic;
        this.group = group;
        this.dltRecoverer = dltRecoverer;
        this.backOff = backOff;
    }

    @Override
    public boolean seeksAfterHandling() {
        return true;
    }

    @Override
    public boolean isAckAfterHandle() {
        return false;
    }

    @Override
    public void clearThreadState() {
        retryStates.remove(Thread.currentThread());
        RetryWindow window = activeRetries.get(Thread.currentThread());
        if (window != null) {
            // Spring Kafka 在监听线程关闭/清理时调用 clearThreadState()；重平衡撤销与重分配由 consumer.assignment() 及 onPartitionsAssigned 检测。
            window.ownershipChanged = true;
        }
    }

    @Override
    public void clearThreadStateFor(Collection<TopicPartition> partitions) {
        if (partitions == null || partitions.isEmpty()) {
            return;
        }
        Map<TopicPartition, RecordRetryState> perPartition = retryStates.get(Thread.currentThread());
        if (perPartition == null) {
            return;
        }
        for (TopicPartition partition : partitions) {
            perPartition.remove(partition);
        }
        if (perPartition.isEmpty()) {
            retryStates.remove(Thread.currentThread());
        }
    }

    @Override
    public void onPartitionsAssigned(
            Consumer<?, ?> consumer,
            Collection<TopicPartition> partitions,
            Runnable publishPause) {
        clearThreadStateFor(partitions);
        RetryWindow window = activeRetries.get(Thread.currentThread());
        if (window == null) {
            return;
        }
        if (partitions != null) {
            for (TopicPartition tp : partitions) {
                if (window.batchPartitions.contains(tp)) {
                    window.ownershipChanged = true;
                }
                if (window.recoveryPartitions.contains(tp)) {
                    window.reassignedBatchPartitions.add(tp);
                }
            }
        }
        Set<TopicPartition> assignment = consumer.assignment();
        if (assignment != null && !assignment.isEmpty()) {
            consumer.pause(assignment);
        }
        if (publishPause != null) {
            publishPause.run();
        }
    }

    IngressBatchConsumptionPausedException lastPauseException() {
        return lastPauseException.get();
    }

    boolean hasActivePausedPartitions(MessageListenerContainer container) {
        if (errorPausedPartitions.isEmpty()) {
            return false;
        }
        for (TopicPartition tp : errorPausedPartitions) {
            if (container.isPartitionPauseRequested(tp) || container.isPartitionPaused(tp)) {
                return true;
            }
        }
        return false;
    }

    void resumePausedPartitions(MessageListenerContainer container) {
        if (errorPausedPartitions.isEmpty()) {
            return;
        }
        List<TopicPartition> toResume = new ArrayList<>(errorPausedPartitions);
        for (TopicPartition tp : toResume) {
            errorPausedPartitions.remove(tp);
            container.resumePartition(tp);
        }
        lastPauseException.set(null);
        ImMetrics.ingressPausedPartitions(topic, errorPausedPartitions.size());
    }

    @Override
    public void handleBatch(
            Exception thrownException,
            ConsumerRecords<?, ?> data,
            Consumer<?, ?> consumer,
            MessageListenerContainer container,
            Runnable invokeListener) {
        if (data == null || data.isEmpty()) {
            log.error("INGRESS batch error handler invoked with empty records: topic={}, group={}",
                    topic, group, thrownException);
            return;
        }
        BatchListenerFailedException batchFailure = extractDirectBatchListenerFailedException(thrownException);
        if (batchFailure != null) {
            int failedIndex = resolveValidatedIndex(data, batchFailure);
            if (failedIndex >= 0) {
                handleIndexedFailure(thrownException, batchFailure, failedIndex, data, consumer, container);
                return;
            }
            log.warn("INGRESS batch received out-of-bounds or unknown failed record; treating as mapping failure: "
                            + "topic={}, group={}, reportedIndex={}, batchCount={}",
                    topic, group, batchFailure.getIndex(), data.count(), batchFailure);
        }
        handleUnindexedOrMappingFailure(thrownException, data, consumer, container, invokeListener);
    }

    @Override
    public void handleOtherException(
            Exception thrownException,
            Consumer<?, ?> consumer,
            MessageListenerContainer container,
            boolean batchListener) {
        throw new IllegalStateException(
                "Unexpected Kafka consumer exception: topic=" + topic + ", group=" + group,
                thrownException);
    }

    private void handleIndexedFailure(
            Exception thrownException,
            BatchListenerFailedException batchFailure,
            int failedIndex,
            ConsumerRecords<?, ?> data,
            Consumer<?, ?> consumer,
            MessageListenerContainer container) {
        List<ConsumerRecord<?, ?>> records = flatten(data);
        List<ConsumerRecord<?, ?>> preceding = records.subList(0, failedIndex);
        ConsumerRecord<?, ?> failedRecord = records.get(failedIndex);
        List<ConsumerRecord<?, ?>> trailing = records.subList(failedIndex + 1, records.size());
        TopicPartition failedTp = new TopicPartition(failedRecord.topic(), failedRecord.partition());

        if (!ownsPartition(consumer, failedTp)) {
            safeSeekOrProtect(
                    consumer,
                    container,
                    firstOffsets(records),
                    Set.of(),
                    1,
                    "OWNERSHIP_LOST_BEFORE_ISOLATION",
                    thrownException);
            return;
        }

        if (!preceding.isEmpty()) {
            Map<TopicPartition, OffsetAndMetadata> precedingCommits = filterOwned(consumer, highestOffsets(preceding));
            try {
                commitOffsets(consumer, container, precedingCommits);
            } catch (RuntimeException commitFailure) {
                Map<TopicPartition, Long> allFirstOffsets = firstOffsets(records);
                pauseAffectedPartitions(
                        allFirstOffsets,
                        allFirstOffsets.keySet(),
                        Set.of(),
                        consumer,
                        container,
                        1,
                        "PRECEDING_OFFSET_COMMIT_FAILED",
                        commitFailure);
                return;
            }
        }

        Map<TopicPartition, Long> remainingRecoveryOffsets = firstOffsets(records.subList(failedIndex, records.size()));
        if (isNonRetryableFailure(batchFailure)) {
            recoverDeterministicRecordToDlt(
                    failedRecord,
                    failedTp,
                    trailing,
                    remainingRecoveryOffsets,
                    thrownException,
                    consumer,
                    container);
            return;
        }

        handleRetryableIndexedRecord(
                failedRecord,
                failedTp,
                remainingRecoveryOffsets,
                thrownException,
                consumer,
                container);
    }

    private void recoverDeterministicRecordToDlt(
            ConsumerRecord<?, ?> failedRecord,
            TopicPartition failedTp,
            List<ConsumerRecord<?, ?>> trailing,
            Map<TopicPartition, Long> remainingRecoveryOffsets,
            Exception thrownException,
            Consumer<?, ?> consumer,
            MessageListenerContainer container) {
        BackOffExecution execution = backOff.start();
        int attempts = 0;
        RuntimeException lastDltFailure;
        Set<TopicPartition> reassigned = new LinkedHashSet<>();

        while (true) {
            if (!ownsPartition(consumer, failedTp)) {
                safeSeekOrProtect(
                        consumer,
                        container,
                        remainingRecoveryOffsets,
                        reassigned,
                        attempts,
                        "OWNERSHIP_LOST_DURING_DLT_RETRY",
                        thrownException);
                return;
            }
            attempts++;
            try {
                dltRecoverer.accept(failedRecord, consumer, thrownException);
                lastDltFailure = null;
                break;
            } catch (RuntimeException dltFailure) {
                lastDltFailure = dltFailure;
                log.warn("DLT publish failed for deterministic INGRESS record: topic={}, group={}, partition={}, "
                                + "offset={}, attempt={}",
                        topic, group, failedRecord.partition(), failedRecord.offset(), attempts, dltFailure);
                long nextDelay = execution.nextBackOff();
                if (nextDelay == BackOffExecution.STOP) {
                    break;
                }
                if (nextDelay > 0L) {
                    SleepOutcome outcome = sleepWithConsumerHeartbeat(
                            nextDelay, Set.of(failedTp), remainingRecoveryOffsets, consumer, container);
                    reassigned.addAll(outcome.reassignedPartitions());
                    if (!outcome.ownershipIntact()) {
                        clearPartitionRetryState(failedTp);
                        safeSeekOrProtect(
                                consumer,
                                container,
                                remainingRecoveryOffsets,
                                reassigned,
                                attempts,
                                "OWNERSHIP_LOST_DURING_DLT_RETRY",
                                dltFailure);
                        return;
                    }
                }
                ensureContainerActive(
                        remainingRecoveryOffsets, Set.of(failedTp), consumer, container, attempts, dltFailure);
            }
        }

        if (lastDltFailure != null) {
            pauseAffectedPartitions(
                    remainingRecoveryOffsets,
                    Set.of(failedTp),
                    reassigned,
                    consumer,
                    container,
                    attempts,
                    "DLT_PUBLISH_FAILED",
                    lastDltFailure);
            return;
        }

        clearPartitionRetryState(failedTp);
        if (!ownsPartition(consumer, failedTp)) {
            safeSeekOrProtect(
                    consumer,
                    container,
                    firstOffsets(trailing),
                    reassigned,
                    attempts,
                    "OWNERSHIP_LOST_BEFORE_RECOVERED_COMMIT",
                    thrownException);
            return;
        }
        Map<TopicPartition, OffsetAndMetadata> recoveredCommit = Map.of(
                failedTp,
                createOffsetAndMetadata(failedRecord.offset() + 1L, failedRecord.leaderEpoch()));
        try {
            commitOffsets(consumer, container, recoveredCommit);
        } catch (RuntimeException commitFailure) {
            pauseAffectedPartitions(
                    remainingRecoveryOffsets,
                    Set.of(failedTp),
                    reassigned,
                    consumer,
                    container,
                    attempts,
                    "RECOVERED_OFFSET_COMMIT_FAILED",
                    commitFailure);
            return;
        }

        if (!trailing.isEmpty()) {
            safeSeekOrProtect(
                    consumer,
                    container,
                    firstOffsets(trailing),
                    reassigned,
                    attempts,
                    "TRAILING_SEEK_FAILED",
                    thrownException);
            throw new KafkaException(
                    "Seek to current after deterministic INGRESS record DLT recovery: topic=" + topic
                            + ", group=" + group
                            + ", partition=" + failedRecord.partition()
                            + ", offset=" + failedRecord.offset(),
                    KafkaException.Level.WARN,
                    thrownException);
        }
    }

    private void handleRetryableIndexedRecord(
            ConsumerRecord<?, ?> failedRecord,
            TopicPartition failedTp,
            Map<TopicPartition, Long> remainingRecoveryOffsets,
            Exception thrownException,
            Consumer<?, ?> consumer,
            MessageListenerContainer container) {
        Map<TopicPartition, RecordRetryState> perPartition = retryStates.computeIfAbsent(
                Thread.currentThread(),
                ignored -> new HashMap<>());
        RecordRetryState state = perPartition.get(failedTp);
        if (state == null || state.offset != failedRecord.offset()) {
            state = new RecordRetryState(failedRecord.offset(), backOff.start());
            perPartition.put(failedTp, state);
        }
        state.attempts++;
        long nextDelay = state.backOffExecution.nextBackOff();
        if (nextDelay != BackOffExecution.STOP) {
            Set<TopicPartition> reassigned = Set.of();
            if (nextDelay > 0L) {
                SleepOutcome outcome = sleepWithConsumerHeartbeat(
                        nextDelay, Set.of(failedTp), remainingRecoveryOffsets, consumer, container);
                reassigned = outcome.reassignedPartitions();
            }
            safeSeekOrProtect(
                    consumer,
                    container,
                    remainingRecoveryOffsets,
                    reassigned,
                    state.attempts,
                    "RETRY_SEEK_FAILED",
                    thrownException);
            throw new KafkaException(
                    "INGRESS record in bounded retry: topic=" + topic
                            + ", group=" + group
                            + ", partition=" + failedRecord.partition()
                            + ", offset=" + failedRecord.offset()
                            + ", attempt=" + state.attempts,
                    KafkaException.Level.WARN,
                    thrownException);
        }

        clearPartitionRetryState(failedTp);
        pauseAffectedPartitions(
                remainingRecoveryOffsets,
                Set.of(failedTp),
                Set.of(),
                consumer,
                container,
                state.attempts,
                "RETRYABLE_RECORD_EXHAUSTED",
                thrownException);
    }

    private void handleUnindexedOrMappingFailure(
            Exception thrownException,
            ConsumerRecords<?, ?> data,
            Consumer<?, ?> consumer,
            MessageListenerContainer container,
            Runnable invokeListener) {
        Map<TopicPartition, Long> recoveryOffsets = firstOffsets(data);
        Set<TopicPartition> batchPartitions = data.partitions();
        BackOffExecution execution = backOff.start();
        int attempts = 1;
        Exception lastFailure = thrownException;

        while (true) {
            long nextDelay = execution.nextBackOff();
            if (nextDelay == BackOffExecution.STOP) {
                break;
            }
            ensureContainerActive(
                    recoveryOffsets, batchPartitions, consumer, container, attempts, lastFailure);
            if (nextDelay > 0L) {
                SleepOutcome outcome = sleepWithConsumerHeartbeat(
                        nextDelay, batchPartitions, recoveryOffsets, consumer, container);
                if (!outcome.ownershipIntact()) {
                    // 重平衡撤销或重分配了本批分区：绝不对旧批次再执行业务，安全回拨仍持有分区后退出本轮。
                    clearThreadStateFor(batchPartitions);
                    safeSeekOrProtect(
                            consumer,
                            container,
                            recoveryOffsets,
                            outcome.reassignedPartitions(),
                            attempts,
                            "REBALANCE_OWNERSHIP_CHANGED",
                            lastFailure);
                    return;
                }
                ensureContainerActive(
                        recoveryOffsets, batchPartitions, consumer, container, attempts, lastFailure);
            } else if (!ownsAllPartitions(consumer, batchPartitions)) {
                clearThreadStateFor(batchPartitions);
                safeSeekOrProtect(
                        consumer,
                        container,
                        recoveryOffsets,
                        Set.of(),
                        attempts,
                        "REBALANCE_OWNERSHIP_CHANGED",
                        lastFailure);
                return;
            }

            attempts++;
            boolean retrySucceeded = false;
            try {
                invokeListener.run();
                retrySucceeded = true;
            } catch (RuntimeException retryFailure) {
                lastFailure = retryFailure;
                BatchListenerFailedException recoveredIndexed =
                        extractDirectBatchListenerFailedException(retryFailure);
                if (recoveredIndexed != null) {
                    int recoveredIndex = resolveValidatedIndex(data, recoveredIndexed);
                    if (recoveredIndex >= 0) {
                        handleIndexedFailure(
                                retryFailure,
                                recoveredIndexed,
                                recoveredIndex,
                                data,
                                consumer,
                                container);
                        return;
                    }
                }
            }
            if (retrySucceeded) {
                clearThreadStateFor(batchPartitions);
                Map<TopicPartition, OffsetAndMetadata> commitTargets = filterOwned(consumer, highestOffsets(data));
                try {
                    commitOffsets(consumer, container, commitTargets);
                } catch (RuntimeException commitFailure) {
                    pauseAffectedPartitions(
                            recoveryOffsets,
                            recoveryOffsets.keySet(),
                            Set.of(),
                            consumer,
                            container,
                            attempts,
                            "RETRY_COMMIT_FAILED",
                            commitFailure);
                }
                return;
            }
        }

        pauseAffectedPartitions(
                recoveryOffsets,
                recoveryOffsets.keySet(),
                Set.of(),
                consumer,
                container,
                attempts,
                classifyUnindexedReason(lastFailure),
                lastFailure);
    }

    private void pauseAffectedPartitions(
            Map<TopicPartition, Long> recoveryOffsets,
            Set<TopicPartition> partitionsToPause,
            Set<TopicPartition> skipReassigned,
            Consumer<?, ?> consumer,
            MessageListenerContainer container,
            int attempts,
            String reason,
            Throwable cause) {
        SeekResult seekResult = safeSeekStillOwned(consumer, recoveryOffsets, skipReassigned);
        Map<TopicPartition, Long> pausedOffsets = new LinkedHashMap<>();
        for (Map.Entry<TopicPartition, Long> entry : seekResult.ownedOffsets().entrySet()) {
            if (partitionsToPause.isEmpty() || partitionsToPause.contains(entry.getKey())) {
                pausedOffsets.put(entry.getKey(), entry.getValue());
            }
        }
        // 若仍有其他分区回拨失败，也一并纳入保护范围。
        for (TopicPartition failedSeekTp : seekResult.seekFailures().keySet()) {
            Long offset = recoveryOffsets.get(failedSeekTp);
            if (offset != null) {
                pausedOffsets.putIfAbsent(failedSeekTp, offset);
            }
        }
        if (pausedOffsets.isEmpty()) {
            log.warn("All affected INGRESS partitions lost ownership before pause: topic={}, group={}, reason={}",
                    topic, group, reason, cause);
            return;
        }
        for (TopicPartition tp : pausedOffsets.keySet()) {
            errorPausedPartitions.add(tp);
            container.pausePartition(tp);
        }
        if (!seekResult.seekFailures().isEmpty()) {
            stopAffectedChildContainers(container, seekResult.seekFailures().keySet());
        }
        ImMetrics.ingressPartitionPaused(topic, reason, errorPausedPartitions.size());

        IngressBatchConsumptionPausedException pauseException = new IngressBatchConsumptionPausedException(
                topic,
                group,
                pausedOffsets,
                attempts,
                reason,
                cause);
        lastPauseException.set(pauseException);
        log.error(
                "Paused affected INGRESS partitions after bounded retries exhausted: topic={}, group={}, attempts={}, "
                        + "reason={}, recoveryPositions={}",
                topic,
                group,
                attempts,
                reason,
                pauseException.formattedRecoveryPositions(),
                cause);
        throw pauseException;
    }

    private void safeSeekOrProtect(
            Consumer<?, ?> consumer,
            MessageListenerContainer container,
            Map<TopicPartition, Long> recoveryOffsets,
            Set<TopicPartition> skipReassigned,
            int attempts,
            String reason,
            Throwable cause) {
        SeekResult seekResult = safeSeekStillOwned(consumer, recoveryOffsets, skipReassigned);
        if (!seekResult.seekFailures().isEmpty()) {
            Throwable failure = seekResult.seekFailures().values().iterator().next();
            if (cause != null && cause != failure) {
                failure.addSuppressed(cause);
            }
            pauseAffectedPartitions(
                    recoveryOffsets,
                    seekResult.seekFailures().keySet(),
                    skipReassigned,
                    consumer,
                    container,
                    attempts,
                    reason + "_SEEK_FAILED",
                    failure);
        }
    }

    /**
     * 逐分区安全回拨仍合法持有的分区：已失去所有权或已重分配的分区跳过；仍持有但回拨抛异常的分区记录到
     * {@link SeekResult#seekFailures()}，绝不静默放行高位消费。
     */
    private SeekResult safeSeekStillOwned(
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

    private SleepOutcome sleepWithConsumerHeartbeat(
            long sleepMillis,
            Set<TopicPartition> batchPartitions,
            Map<TopicPartition, Long> recoveryOffsets,
            Consumer<?, ?> consumer,
            MessageListenerContainer container) {
        Set<TopicPartition> assignment = consumer.assignment();
        Set<TopicPartition> prePaused = snapshotSet(consumer.paused());
        Set<TopicPartition> toPause = new LinkedHashSet<>();
        if (assignment != null) {
            for (TopicPartition tp : assignment) {
                if (!prePaused.contains(tp)) {
                    toPause.add(tp);
                }
            }
        }
        RetryWindow window = new RetryWindow(batchPartitions, recoveryOffsets.keySet());
        activeRetries.put(Thread.currentThread(), window);
        boolean hasAssignment = assignment != null && !assignment.isEmpty();
        if (!toPause.isEmpty()) {
            consumer.pause(toPause);
        }
        try {
            if (hasAssignment) {
                ListenerUtils.conditionalSleepWithPoll(
                        () -> container.isRunning()
                                && !container.isPauseRequested()
                                && !isAnyPartitionPauseRequested(container, batchPartitions)
                                && isOwnershipIntact(consumer, window),
                        sleepMillis,
                        consumer);
            } else {
                ListenerUtils.stoppableSleep(container, sleepMillis);
            }
        } catch (WakeupException wakeup) {
            safeSeekStillOwned(consumer, recoveryOffsets, window.reassignedBatchPartitions);
            throw new KafkaException("Woken up during INGRESS retry", KafkaException.Level.WARN, wakeup);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            safeSeekStillOwned(consumer, recoveryOffsets, window.reassignedBatchPartitions);
            throw new KafkaException("Interrupted during INGRESS retry", KafkaException.Level.WARN, interrupted);
        } finally {
            activeRetries.remove(Thread.currentThread());
            if (!container.isPauseRequested()) {
                Set<TopicPartition> currentAssignment = consumer.assignment();
                Set<TopicPartition> currentlyPaused = snapshotSet(consumer.paused());
                if (currentAssignment != null && !currentAssignment.isEmpty() && !currentlyPaused.isEmpty()) {
                    Set<TopicPartition> toResume = new LinkedHashSet<>();
                    for (TopicPartition tp : currentAssignment) {
                        // 仅保留休眠前已暂停及已登记在框架 pausedPartitions 中的分区；
                        // 休眠期间新增的 pausePartition 请求须先归还临时暂停，由下一次 poll 前的 pausePartitionsIfNecessary 正式登记，避免 resumePartition 失效。
                        if (currentlyPaused.contains(tp)
                                && !container.isPartitionPaused(tp)
                                && !prePaused.contains(tp)) {
                            toResume.add(tp);
                        }
                    }
                    if (!toResume.isEmpty()) {
                        consumer.resume(toResume);
                    }
                }
            }
        }
        return new SleepOutcome(
                isOwnershipIntact(consumer, window),
                Set.copyOf(window.reassignedBatchPartitions));
    }

    private void ensureContainerActive(
            Map<TopicPartition, Long> recoveryOffsets,
            Set<TopicPartition> batchPartitions,
            Consumer<?, ?> consumer,
            MessageListenerContainer container,
            int attempts,
            Throwable cause) {
        if (!container.isRunning()) {
            safeSeekStillOwned(consumer, recoveryOffsets, Set.of());
            throw new KafkaException(
                    "Container stopped during INGRESS retry: topic=" + topic + ", group=" + group,
                    KafkaException.Level.WARN,
                    cause);
        }
        if (container.isPauseRequested() || isAnyPartitionPauseRequested(container, batchPartitions)) {
            safeSeekOrProtect(
                    consumer,
                    container,
                    recoveryOffsets,
                    Set.of(),
                    attempts,
                    "CONTAINER_PAUSED_DURING_RETRY",
                    cause);
            throw new KafkaException(
                    "Container or partition pause requested during INGRESS retry: topic=" + topic + ", group=" + group,
                    KafkaException.Level.WARN,
                    cause);
        }
    }

    private void stopAffectedChildContainers(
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

    private void clearPartitionRetryState(TopicPartition partition) {
        Map<TopicPartition, RecordRetryState> perPartition = retryStates.get(Thread.currentThread());
        if (perPartition != null) {
            perPartition.remove(partition);
            if (perPartition.isEmpty()) {
                retryStates.remove(Thread.currentThread());
            }
        }
    }

    static BatchListenerFailedException extractDirectBatchListenerFailedException(Throwable throwable) {
        Throwable cursor = throwable;
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        while (cursor instanceof ListenerExecutionFailedException && visited.add(cursor)) {
            cursor = cursor.getCause();
        }
        return cursor instanceof BatchListenerFailedException batchFailure ? batchFailure : null;
    }

    private static int resolveValidatedIndex(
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

    static boolean isNonRetryableFailure(Throwable throwable) {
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

    private static String classifyUnindexedReason(Throwable throwable) {
        Throwable cursor = throwable;
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        while (cursor != null && visited.add(cursor)) {
            if (cursor instanceof BatchFailureMappingException || cursor instanceof BatchListenerFailedException) {
                return "BATCH_INDEX_MAPPING_FAILED";
            }
            cursor = cursor.getCause();
        }
        return "UNINDEXED_SYSTEM_FAILURE";
    }

    private static boolean isOwnershipIntact(Consumer<?, ?> consumer, RetryWindow window) {
        return !window.ownershipChanged && ownsAllPartitions(consumer, window.batchPartitions);
    }

    private static boolean ownsPartition(Consumer<?, ?> consumer, TopicPartition partition) {
        Set<TopicPartition> assignment = consumer.assignment();
        return assignment != null && assignment.contains(partition);
    }

    private static boolean ownsAllPartitions(Consumer<?, ?> consumer, Collection<TopicPartition> partitions) {
        Set<TopicPartition> assignment = consumer.assignment();
        return assignment != null && assignment.containsAll(partitions);
    }

    private static boolean isAnyPartitionPauseRequested(
            MessageListenerContainer container,
            Collection<TopicPartition> partitions) {
        for (TopicPartition tp : partitions) {
            if (container.isPartitionPauseRequested(tp)) {
                return true;
            }
        }
        return false;
    }

    private static Map<TopicPartition, OffsetAndMetadata> filterOwned(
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

    private static Set<TopicPartition> snapshotSet(Set<TopicPartition> raw) {
        if (raw == null || raw.isEmpty()) {
            return Set.of();
        }
        return new LinkedHashSet<>(raw);
    }

    private static List<ConsumerRecord<?, ?>> flatten(ConsumerRecords<?, ?> data) {
        List<ConsumerRecord<?, ?>> flat = new ArrayList<>(data.count());
        for (ConsumerRecord<?, ?> record : data) {
            flat.add(record);
        }
        return flat;
    }

    private static Map<TopicPartition, Long> firstOffsets(ConsumerRecords<?, ?> data) {
        Map<TopicPartition, Long> offsets = new LinkedHashMap<>();
        for (TopicPartition tp : data.partitions()) {
            List<? extends ConsumerRecord<?, ?>> records = data.records(tp);
            if (!records.isEmpty()) {
                offsets.put(tp, records.get(0).offset());
            }
        }
        return offsets;
    }

    private static Map<TopicPartition, Long> firstOffsets(List<ConsumerRecord<?, ?>> records) {
        Map<TopicPartition, Long> offsets = new LinkedHashMap<>();
        for (ConsumerRecord<?, ?> record : records) {
            TopicPartition tp = new TopicPartition(record.topic(), record.partition());
            offsets.putIfAbsent(tp, record.offset());
        }
        return offsets;
    }

    private static Map<TopicPartition, OffsetAndMetadata> highestOffsets(ConsumerRecords<?, ?> data) {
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

    private static Map<TopicPartition, OffsetAndMetadata> highestOffsets(List<ConsumerRecord<?, ?>> records) {
        Map<TopicPartition, OffsetAndMetadata> offsets = new LinkedHashMap<>();
        for (ConsumerRecord<?, ?> record : records) {
            TopicPartition tp = new TopicPartition(record.topic(), record.partition());
            offsets.put(tp, createOffsetAndMetadata(record.offset() + 1L, record.leaderEpoch()));
        }
        return offsets;
    }

    private static OffsetAndMetadata createOffsetAndMetadata(long offset, Optional<Integer> leaderEpoch) {
        return new OffsetAndMetadata(offset, leaderEpoch, "");
    }

    private static void commitOffsets(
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

    private static final class RetryWindow {

        private final Set<TopicPartition> batchPartitions;
        private final Set<TopicPartition> recoveryPartitions;
        private final Set<TopicPartition> reassignedBatchPartitions = new LinkedHashSet<>();
        private boolean ownershipChanged;

        private RetryWindow(Set<TopicPartition> batchPartitions, Set<TopicPartition> recoveryPartitions) {
            this.batchPartitions = batchPartitions;
            this.recoveryPartitions = recoveryPartitions;
        }
    }

    private record SleepOutcome(
            boolean ownershipIntact,
            Set<TopicPartition> reassignedPartitions) {
    }

    private record SeekResult(
            Map<TopicPartition, Long> ownedOffsets,
            Map<TopicPartition, Exception> seekFailures) {
    }

    private static final class RecordRetryState {

        private final long offset;
        private final BackOffExecution backOffExecution;
        private int attempts;

        private RecordRetryState(long offset, BackOffExecution backOffExecution) {
            this.offset = offset;
            this.backOffExecution = backOffExecution;
        }
    }
}
