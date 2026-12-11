package com.cheeseocean.im.common.core.send;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.protocol.ProtoMessageMapper;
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
     * 单聊与通知共享同一分区 key，进入同一消费批次由 postmaster 按 canonical 身份分流。
     */
    public void publish(Message message) {
        String key = ConversationIdUtil.buildQueueKey(
                message.getChatType(), message.getSenderId(), message.getReceiverId(), message.getGroupId());
        queueAdapter.send(TopicNames.INGRESS, key, ProtoMessageMapper.toProto(message).toByteArray());
    }

    /**
     * 异步写入 {@link TopicNames#INGRESS}，待 broker ACK 后完成 Future，不阻塞调用方分片线程。
     */
    public CompletableFuture<Void> publishAsync(Message message) {
        String key = ConversationIdUtil.buildQueueKey(
                message.getChatType(), message.getSenderId(), message.getReceiverId(), message.getGroupId());
        return queueAdapter.sendAsync(TopicNames.INGRESS, key, ProtoMessageMapper.toProto(message).toByteArray());
    }
}
