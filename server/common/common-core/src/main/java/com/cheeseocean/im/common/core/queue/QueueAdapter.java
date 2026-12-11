package com.cheeseocean.im.common.core.queue;

import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * 消息队列抽象收发接口（支持 Kafka 与 Chronicle 实现）。
 *
 * @author xxxcrel
 */
public interface QueueAdapter {

    void send(String topic, String key, byte[] message);

    /**
     * 异步发送单条消息，待队列后端确认持久化或 broker ACK 后完成返回 Future。
     *
     * <p>默认实现委托给同步 {@link #send} 并立即返回已完成的 Future；异步原生后端
     * （如 Kafka 非事务直发模式）可覆盖此方法以避免阻塞调用方业务线程。</p>
     */
    default CompletableFuture<Void> sendAsync(String topic, String key, byte[] message) {
        try {
            send(topic, key, message);
            return CompletableFuture.completedFuture(null);
        } catch (RuntimeException exception) {
            return CompletableFuture.failedFuture(exception);
        }
    }

    /**
     * 批量发送同一 topic 的消息。
     *
     * <p>默认实现保持所有现有适配器兼容；具体队列后端可覆盖此方法，复用 producer/appender
     * 的批处理能力。调用方必须提前保证相同 key 的消息顺序。
     */
    default void sendBatch(String topic, List<KeyedMessage<byte[]>> messages) {
        if (messages == null || messages.isEmpty()) {
            return;
        }
        for (KeyedMessage<byte[]> message : messages) {
            if (message != null) {
                send(topic, message.key(), message.payload());
            }
        }
    }

    <T> Subscription subscribe(
            String topic,
            String group,
            int concurrency,
            Class<T> payloadType,
            QueueMessageHandler<T> handler
    );

    /**
     * 订阅原生批次。实现必须在 handler 成功返回前保留消费确认，并保证单批不超过 batchSize。
     */
    default <T> Subscription subscribeBatch(
            String topic, String group, int concurrency, int batchSize, long batchIntervalMs,
            Class<T> payloadType, QueueMessageHandler<List<KeyedMessage<T>>> handler) {
        throw new UnsupportedOperationException("subscribeBatch is not supported by this adapter");
    }
}
