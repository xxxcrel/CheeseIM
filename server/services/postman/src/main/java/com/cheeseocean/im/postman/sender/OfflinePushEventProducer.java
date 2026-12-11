package com.cheeseocean.im.postman.sender;

import com.cheeseocean.im.common.api.event.OfflinePushEvent;
import com.cheeseocean.im.common.api.protocol.ProtoOfflinePushEventMapper;
import com.cheeseocean.im.common.core.constants.TopicNames;
import com.cheeseocean.im.common.core.queue.KeyedMessage;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import com.cheeseocean.im.common.core.queue.QueueProducer;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * {@code OFFLINE_PUSH} 队列生产者：将 {@link OfflinePushEvent} 序列化为 protobuf 字节后经
 * {@link QueueAdapter} 投递至独立离线推送服务 {@code postbox}。
 *
 * @author xxxcrel
 */
@Component
public class OfflinePushEventProducer implements QueueProducer<OfflinePushEvent> {

    private final QueueAdapter queueAdapter;

    public OfflinePushEventProducer(QueueAdapter queueAdapter) {
        this.queueAdapter = queueAdapter;
    }

    @Override
    public void publish(String key, OfflinePushEvent data) {
        queueAdapter.send(TopicNames.OFFLINE_PUSH, key, ProtoOfflinePushEventMapper.toProto(data).toByteArray());
    }

    public void publishBatch(List<KeyedMessage<OfflinePushEvent>> events) {
        if (events == null || events.isEmpty()) {
            return;
        }
        if (events.size() == 1) {
            KeyedMessage<OfflinePushEvent> single = events.get(0);
            if (single != null && single.payload() != null) {
                publish(single.key(), single.payload());
            }
            return;
        }
        List<KeyedMessage<byte[]>> payloads = new ArrayList<>(events.size());
        for (KeyedMessage<OfflinePushEvent> event : events) {
            if (event != null && event.payload() != null) {
                payloads.add(new KeyedMessage<>(
                        event.key(),
                        ProtoOfflinePushEventMapper.toProto(event.payload()).toByteArray()));
            }
        }
        if (!payloads.isEmpty()) {
            queueAdapter.sendBatch(TopicNames.OFFLINE_PUSH, payloads);
        }
    }
}
