package com.cheeseocean.im.postmaster.sender;

import com.cheeseocean.im.common.api.event.HistoryEvent;
import com.cheeseocean.im.common.api.protocol.ProtoHistoryEventMapper;
import com.cheeseocean.im.common.core.constants.TopicNames;
import com.cheeseocean.im.common.core.queue.KeyedMessage;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import com.cheeseocean.im.common.core.queue.QueueProducer;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 历史落库事件生产者，支持单条与批量提交到 {@link TopicNames#HISTORY}。
 *
 * @author xxxcrel
 */
@Component
public class HistoryEventProducer implements QueueProducer<HistoryEvent> {

    private final QueueAdapter queueAdapter;

    public HistoryEventProducer(QueueAdapter queueAdapter) {
        this.queueAdapter = queueAdapter;
    }

    @Override
    public void publish(String key, HistoryEvent data) {
        queueAdapter.send(TopicNames.HISTORY, key, ProtoHistoryEventMapper.toProto(data).toByteArray());
    }

    public void publishBatch(List<KeyedMessage<HistoryEvent>> events) {
        if (events == null || events.isEmpty()) {
            return;
        }
        if (events.size() == 1) {
            KeyedMessage<HistoryEvent> single = events.get(0);
            if (single != null && single.payload() != null) {
                publish(single.key(), single.payload());
            }
            return;
        }
        List<KeyedMessage<byte[]>> payloads = new ArrayList<>(events.size());
        for (KeyedMessage<HistoryEvent> event : events) {
            if (event != null && event.payload() != null) {
                payloads.add(new KeyedMessage<>(
                        event.key(),
                        ProtoHistoryEventMapper.toProto(event.payload()).toByteArray()));
            }
        }
        if (!payloads.isEmpty()) {
            queueAdapter.sendBatch(TopicNames.HISTORY, payloads);
        }
    }
}
