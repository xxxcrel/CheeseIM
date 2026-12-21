package com.cheeseocean.im.common.core.send;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.protocol.QueueMessageMapper;
import com.cheeseocean.im.common.core.constants.TopicNames;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import com.cheeseocean.im.common.core.util.ConversationIdUtil;

import java.util.concurrent.CompletableFuture;

/**
 * 入口消息发布器，按规范会话分区 key 将消息写入 {@link TopicNames#INGRESS}。
 *
 * @author xxxcrel
 */
public class IngressMessagePublisher {

    private final QueueAdapter queueAdapter;

    public IngressMessagePublisher(QueueAdapter queueAdapter) {
        this.queueAdapter = queueAdapter;
    }

    /**
     * 按规范持久身份分区 key 写入 {@link TopicNames#INGRESS}。
     */
    public void publish(Message message) {
        String key = ConversationIdUtil.buildIngressPartitionKey(message);
        queueAdapter.send(TopicNames.INGRESS, key, QueueMessageMapper.toProto(message).toByteArray());
    }

    /**
     * 异步按规范持久身份分区 key 写入 {@link TopicNames#INGRESS}，待 broker ACK 后完成 Future，不阻塞调用方分片线程。
     */
    public CompletableFuture<Void> publishAsync(Message message) {
        String key = ConversationIdUtil.buildIngressPartitionKey(message);
        return queueAdapter.sendAsync(TopicNames.INGRESS, key, QueueMessageMapper.toProto(message).toByteArray());
    }
}
