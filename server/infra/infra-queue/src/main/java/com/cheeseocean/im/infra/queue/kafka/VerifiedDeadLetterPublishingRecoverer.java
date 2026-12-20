package com.cheeseocean.im.infra.queue.kafka;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.TopicPartition;
import org.springframework.kafka.KafkaException;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.support.SendResult;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiFunction;

/**
 * 强校验目标分区与 broker ACK 确认的死信发布恢复器。
 *
 * <p>关闭 {@code verifyPartition} 防止元数据缺失时将目标分区静默降级为 {@code null}；
 * 开启 {@code failIfSendResultIsError} 并在同步等待 ACK 后核对目标 topic 与分区一致。</p>
 */
final class VerifiedDeadLetterPublishingRecoverer extends DeadLetterPublishingRecoverer {

    VerifiedDeadLetterPublishingRecoverer(
            KafkaOperations<?, ?> template,
            BiFunction<ConsumerRecord<?, ?>, Exception, TopicPartition> destinationResolver) {
        super(template, destinationResolver);
        setFailIfSendResultIsError(true);
        setVerifyPartition(false);
    }

    @Override
    protected void verifySendResult(
            KafkaOperations<Object, Object> template,
            ProducerRecord<Object, Object> outRecord,
            CompletableFuture<SendResult<Object, Object>> sendResultFuture,
            ConsumerRecord<?, ?> inRecord) {
        String expectedDltTopic = inRecord.topic() + ".DLT";
        int expectedPartition = inRecord.partition();
        if (!expectedDltTopic.equals(outRecord.topic())
                || !Objects.equals(expectedPartition, outRecord.partition())) {
            throw new KafkaException(
                    "DLT target mismatch: expected=" + expectedDltTopic + "-" + expectedPartition
                            + ", actual=" + outRecord.topic() + "-" + outRecord.partition()
                            + ", originalOffset=" + inRecord.offset());
        }
        if (sendResultFuture == null) {
            throw new KafkaException(
                    "Dead-letter publication returned null future for " + inRecord.topic()
                            + "-" + inRecord.partition() + "@" + inRecord.offset());
        }
        Duration timeout = determineSendTimeout(template);
        try {
            SendResult<Object, Object> result =
                    sendResultFuture.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (result == null) {
                throw new KafkaException(
                        "Dead-letter publication returned null SendResult for " + inRecord.topic()
                                + "-" + inRecord.partition() + "@" + inRecord.offset());
            }
            RecordMetadata metadata = result.getRecordMetadata();
            if (metadata == null
                    || !expectedDltTopic.equals(metadata.topic())
                    || metadata.partition() != expectedPartition) {
                String acked = metadata == null
                        ? "null"
                        : metadata.topic() + "-" + metadata.partition();
                throw new KafkaException(
                        "DLT broker ACK destination mismatch: expected=" + expectedDltTopic + "-" + expectedPartition
                                + ", acked=" + acked
                                + ", originalOffset=" + inRecord.offset());
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new KafkaException(
                    "Interrupted waiting for DLT broker ACK: " + inRecord.topic()
                            + "-" + inRecord.partition() + "@" + inRecord.offset(),
                    interrupted);
        } catch (ExecutionException | TimeoutException failure) {
            Throwable cause = failure instanceof ExecutionException && failure.getCause() != null
                    ? failure.getCause()
                    : failure;
            throw new KafkaException(
                    "Dead-letter publication failed for " + inRecord.topic()
                            + "-" + inRecord.partition() + "@" + inRecord.offset(),
                    cause);
        }
    }
}
