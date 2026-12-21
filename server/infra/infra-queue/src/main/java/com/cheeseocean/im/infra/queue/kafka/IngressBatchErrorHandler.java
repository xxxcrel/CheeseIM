package com.cheeseocean.im.infra.queue.kafka;

import com.cheeseocean.im.common.core.metrics.ImMetrics;
import com.cheeseocean.im.common.core.queue.NonRetryableQueueFailure;
import com.cheeseocean.im.infra.queue.processor.BatchFailureMappingException;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.WakeupException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.KafkaException;
import org.springframework.kafka.listener.BatchListenerFailedException;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.ListenerExecutionFailedException;
import org.springframework.kafka.listener.ListenerUtils;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.util.backoff.BackOff;
import org.springframework.util.backoff.BackOffExecution;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * {@code INGRESS} 批消费位点保护错误处理器。
 *
 * <p>复用 Spring Kafka 原生 {@link ListenerUtils#conditionalSleepWithPoll}、
 * {@link MessageListenerContainer#pausePartition} / {@link MessageListenerContainer#resumePartition}
 * 与 {@link VerifiedDeadLetterPublishingRecoverer}，状态边界划分如下：
 * <ul>
 *   <li><strong>消费线程封闭状态（{@link ThreadLocal}&lt;{@link ThreadRetryContext}&gt;）</strong>：
 *       合并当前重试休眠窗口（用于感知重平衡所有权变化）与逐分区单条重试退避进度，随
 *       {@link #clearThreadState()} / {@link #clearThreadStateFor(Collection)} 自动清理回收；</li>
 *   <li><strong>跨线程故障暂停集合（{@code errorPausedPartitions}）</strong>：仅登记本处理器因重试耗尽
 *       触发保护暂停的分区，用于区分运维主动暂停与故障保护暂停，并在外部直接 {@code resumePartition} 时自愈收敛；</li>
 *   <li><strong>临时重试保活暂停</strong>：仅在 {@link #sleepWithConsumerHeartbeat} 期间通过
 *       {@code consumer.pause/resume} 维持心跳，并在 {@code finally} 精确归还未登记到框架
 *       {@code pausedPartitions} 的分区，由框架 {@code pausePartitionsIfNecessary()} 接管正式登记。</li>
 * </ul>
 * 位点提取、所有权核验与安全回拨委托给无状态协作者 {@link IngressOffsetGuard}。
 */
final class IngressBatchErrorHandler implements CommonErrorHandler {

    private static final Logger log = LoggerFactory.getLogger(IngressBatchErrorHandler.class);

    private final String topic;
    private final String group;
    private final VerifiedDeadLetterPublishingRecoverer dltRecoverer;
    private final BackOff backOff;
    private final IngressOffsetGuard offsetGuard;
    private final ThreadLocal<ThreadRetryContext> threadRetryContext = new ThreadLocal<>();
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
        this.offsetGuard = new IngressOffsetGuard(topic, group, log);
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
        ThreadRetryContext ctx = threadRetryContext.get();
        if (ctx == null) {
            return;
        }
        ctx.recordRetryStates.clear();
        if (ctx.activeWindow != null) {
            // Spring Kafka 在监听线程关闭/清理时调用 clearThreadState()；重平衡撤销与重分配由 consumer.assignment() 及 onPartitionsAssigned 检测。
            ctx.activeWindow.ownershipChanged = true;
        } else {
            threadRetryContext.remove();
        }
    }

    @Override
    public void clearThreadStateFor(Collection<TopicPartition> partitions) {
        if (partitions == null || partitions.isEmpty()) {
            return;
        }
        ThreadRetryContext ctx = threadRetryContext.get();
        if (ctx == null) {
            return;
        }
        for (TopicPartition partition : partitions) {
            ctx.recordRetryStates.remove(partition);
        }
        cleanupThreadContextIfEmpty(ctx);
    }

    @Override
    public void onPartitionsAssigned(
            Consumer<?, ?> consumer,
            Collection<TopicPartition> partitions,
            Runnable publishPause) {
        clearThreadStateFor(partitions);
        ThreadRetryContext ctx = threadRetryContext.get();
        RetryWindow window = ctx == null ? null : ctx.activeWindow;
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

    int errorPausedPartitionCount() {
        return errorPausedPartitions.size();
    }

    boolean hasActivePausedPartitions(MessageListenerContainer container) {
        if (errorPausedPartitions.isEmpty()) {
            return false;
        }
        boolean anyActive = false;
        boolean pruned = false;
        for (TopicPartition tp : new ArrayList<>(errorPausedPartitions)) {
            if (container.isPartitionPauseRequested(tp) || container.isPartitionPaused(tp)) {
                anyActive = true;
            } else if (errorPausedPartitions.remove(tp)) {
                // 已被外部直接通过 container.resumePartition(tp) 恢复的分区自愈清理，避免残余计数与指标虚高。
                pruned = true;
            }
        }
        if (pruned) {
            ImMetrics.ingressPausedPartitions(topic, errorPausedPartitions.size());
            if (errorPausedPartitions.isEmpty()) {
                lastPauseException.set(null);
            }
        }
        return anyActive;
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
            int failedIndex = IngressOffsetGuard.resolveValidatedIndex(data, batchFailure);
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
        List<ConsumerRecord<?, ?>> records = IngressOffsetGuard.flatten(data);
        List<ConsumerRecord<?, ?>> preceding = records.subList(0, failedIndex);
        ConsumerRecord<?, ?> failedRecord = records.get(failedIndex);
        List<ConsumerRecord<?, ?>> trailing = records.subList(failedIndex + 1, records.size());
        TopicPartition failedTp = new TopicPartition(failedRecord.topic(), failedRecord.partition());

        if (!IngressOffsetGuard.ownsPartition(consumer, failedTp)) {
            safeSeekOrProtect(
                    consumer,
                    container,
                    IngressOffsetGuard.firstOffsets(records),
                    Set.of(),
                    1,
                    "OWNERSHIP_LOST_BEFORE_ISOLATION",
                    thrownException);
            return;
        }

        if (!preceding.isEmpty()) {
            Map<TopicPartition, OffsetAndMetadata> precedingCommits =
                    IngressOffsetGuard.filterOwned(consumer, IngressOffsetGuard.highestOffsets(preceding));
            try {
                IngressOffsetGuard.commitOffsets(consumer, container, precedingCommits);
            } catch (RuntimeException commitFailure) {
                Map<TopicPartition, Long> allFirstOffsets = IngressOffsetGuard.firstOffsets(records);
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

        Map<TopicPartition, Long> remainingRecoveryOffsets =
                IngressOffsetGuard.firstOffsets(records.subList(failedIndex, records.size()));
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
            if (!IngressOffsetGuard.ownsPartition(consumer, failedTp)) {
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
        if (!IngressOffsetGuard.ownsPartition(consumer, failedTp)) {
            safeSeekOrProtect(
                    consumer,
                    container,
                    IngressOffsetGuard.firstOffsets(trailing),
                    reassigned,
                    attempts,
                    "OWNERSHIP_LOST_BEFORE_RECOVERED_COMMIT",
                    thrownException);
            return;
        }
        Map<TopicPartition, OffsetAndMetadata> recoveredCommit = Map.of(
                failedTp,
                IngressOffsetGuard.createOffsetAndMetadata(failedRecord.offset() + 1L, failedRecord.leaderEpoch()));
        try {
            IngressOffsetGuard.commitOffsets(consumer, container, recoveredCommit);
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
                    IngressOffsetGuard.firstOffsets(trailing),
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
        ThreadRetryContext ctx = getOrCreateThreadContext();
        RecordRetryState state = ctx.recordRetryStates.get(failedTp);
        if (state == null || state.offset != failedRecord.offset()) {
            state = new RecordRetryState(failedRecord.offset(), backOff.start());
            ctx.recordRetryStates.put(failedTp, state);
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
        Map<TopicPartition, Long> recoveryOffsets = IngressOffsetGuard.firstOffsets(data);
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
            } else if (!IngressOffsetGuard.ownsAllPartitions(consumer, batchPartitions)) {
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
                    int recoveredIndex = IngressOffsetGuard.resolveValidatedIndex(data, recoveredIndexed);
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
                Map<TopicPartition, OffsetAndMetadata> commitTargets =
                        IngressOffsetGuard.filterOwned(consumer, IngressOffsetGuard.highestOffsets(data));
                try {
                    IngressOffsetGuard.commitOffsets(consumer, container, commitTargets);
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
        IngressOffsetGuard.SeekResult seekResult =
                offsetGuard.safeSeekStillOwned(consumer, recoveryOffsets, skipReassigned);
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
            offsetGuard.stopAffectedChildContainers(container, seekResult.seekFailures().keySet());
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
        IngressOffsetGuard.SeekResult seekResult =
                offsetGuard.safeSeekStillOwned(consumer, recoveryOffsets, skipReassigned);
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

    private SleepOutcome sleepWithConsumerHeartbeat(
            long sleepMillis,
            Set<TopicPartition> batchPartitions,
            Map<TopicPartition, Long> recoveryOffsets,
            Consumer<?, ?> consumer,
            MessageListenerContainer container) {
        Set<TopicPartition> assignment = consumer.assignment();
        Set<TopicPartition> prePaused = IngressOffsetGuard.snapshotSet(consumer.paused());
        Set<TopicPartition> toPause = new LinkedHashSet<>();
        if (assignment != null) {
            for (TopicPartition tp : assignment) {
                if (!prePaused.contains(tp)) {
                    toPause.add(tp);
                }
            }
        }
        RetryWindow window = new RetryWindow(batchPartitions, recoveryOffsets.keySet());
        ThreadRetryContext ctx = getOrCreateThreadContext();
        ctx.activeWindow = window;
        boolean hasAssignment = assignment != null && !assignment.isEmpty();
        if (!toPause.isEmpty()) {
            consumer.pause(toPause);
        }
        try {
            if (hasAssignment) {
                ListenerUtils.conditionalSleepWithPoll(
                        () -> container.isRunning()
                                && !container.isPauseRequested()
                                && !IngressOffsetGuard.isAnyPartitionPauseRequested(container, batchPartitions)
                                && isOwnershipIntact(consumer, window),
                        sleepMillis,
                        consumer);
            } else {
                ListenerUtils.stoppableSleep(container, sleepMillis);
            }
        } catch (WakeupException wakeup) {
            offsetGuard.safeSeekStillOwned(consumer, recoveryOffsets, window.reassignedBatchPartitions);
            throw new KafkaException("Woken up during INGRESS retry", KafkaException.Level.WARN, wakeup);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            offsetGuard.safeSeekStillOwned(consumer, recoveryOffsets, window.reassignedBatchPartitions);
            throw new KafkaException("Interrupted during INGRESS retry", KafkaException.Level.WARN, interrupted);
        } finally {
            ctx.activeWindow = null;
            cleanupThreadContextIfEmpty(ctx);
            if (!container.isPauseRequested()) {
                Set<TopicPartition> currentAssignment = consumer.assignment();
                Set<TopicPartition> currentlyPaused = IngressOffsetGuard.snapshotSet(consumer.paused());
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
            offsetGuard.safeSeekStillOwned(consumer, recoveryOffsets, Set.of());
            throw new KafkaException(
                    "Container stopped during INGRESS retry: topic=" + topic + ", group=" + group,
                    KafkaException.Level.WARN,
                    cause);
        }
        if (container.isPauseRequested()
                || IngressOffsetGuard.isAnyPartitionPauseRequested(container, batchPartitions)) {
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

    private ThreadRetryContext getOrCreateThreadContext() {
        ThreadRetryContext ctx = threadRetryContext.get();
        if (ctx == null) {
            ctx = new ThreadRetryContext();
            threadRetryContext.set(ctx);
        }
        return ctx;
    }

    private void cleanupThreadContextIfEmpty(ThreadRetryContext ctx) {
        if (ctx.activeWindow == null && ctx.recordRetryStates.isEmpty()) {
            threadRetryContext.remove();
        }
    }

    private void clearPartitionRetryState(TopicPartition partition) {
        ThreadRetryContext ctx = threadRetryContext.get();
        if (ctx != null) {
            ctx.recordRetryStates.remove(partition);
            cleanupThreadContextIfEmpty(ctx);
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
        return !window.ownershipChanged && IngressOffsetGuard.ownsAllPartitions(consumer, window.batchPartitions);
    }

    private static final class ThreadRetryContext {
        private RetryWindow activeWindow;
        private final Map<TopicPartition, RecordRetryState> recordRetryStates = new HashMap<>();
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
