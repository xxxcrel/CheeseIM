package com.cheeseocean.im.postmaster.sender;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.event.GroupFanoutEvent;
import com.cheeseocean.im.common.api.protocol.QueueMessageMapper;
import com.cheeseocean.im.common.api.protocol.proto.ProtoQueueMessage;
import com.cheeseocean.im.common.core.constants.TopicNames;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import com.cheeseocean.im.common.core.queue.KeyedMessage;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import com.cheeseocean.im.common.core.queue.QueueProducer;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * DELIVERY 队列生产者。
 *
 * <p>{@link #publish(String, Message)} 保持单聊/通知的"原消息直发"语义；
 * {@link #publishForTargets(List, List)} 用于群写扩散，
 * 通过 protobuf builder 重写 {@code receiverId}，避免 Java 侧深拷贝 {@link Message}。
 *
 * @author xxxcrel
 */
@Component
public class MessageProducer implements QueueProducer<Message> {

    private final QueueAdapter queueAdapter;
    private final ObjectMapper objectMapper;
    private final int maxGroupFanoutWireBytes;

    @Autowired
    public MessageProducer(
            QueueAdapter queueAdapter,
            ObjectMapper objectMapper,
            @Value("${cheeseim.delivery.group-fanout.max-wire-bytes:786432}")
            int maxGroupFanoutWireBytes) {
        this.queueAdapter = queueAdapter;
        this.objectMapper = objectMapper;
        this.maxGroupFanoutWireBytes = Math.max(64 * 1024, maxGroupFanoutWireBytes);
    }

    public MessageProducer(QueueAdapter queueAdapter, ObjectMapper objectMapper) {
        this(queueAdapter, objectMapper, 786432);
    }

    public MessageProducer(QueueAdapter queueAdapter) {
        this(queueAdapter, new ObjectMapper());
    }

    /** 发布紧凑群扩散任务，成员枚举与逐用户投递由独立 consumer 完成。 */
    public void publishGroupFanout(String key, GroupFanoutEvent event) {
        queueAdapter.send(TopicNames.GROUP_FANOUT, key, serializeGroupFanout(event));
    }

    /** 批量发布紧凑群扩散任务，单条回退至单条发布以保持既有行为。 */
    public void publishGroupFanoutBatch(List<KeyedMessage<GroupFanoutEvent>> events) {
        if (events == null || events.isEmpty()) {
            return;
        }
        if (events.size() == 1) {
            KeyedMessage<GroupFanoutEvent> single = events.get(0);
            if (single != null && single.payload() != null) {
                publishGroupFanout(single.key(), single.payload());
            }
            return;
        }
        List<KeyedMessage<byte[]>> payloads = new ArrayList<>(events.size());
        for (KeyedMessage<GroupFanoutEvent> event : events) {
            if (event != null && event.payload() != null) {
                payloads.add(new KeyedMessage<>(event.key(), serializeGroupFanout(event.payload())));
            }
        }
        if (!payloads.isEmpty()) {
            queueAdapter.sendBatch(TopicNames.GROUP_FANOUT, payloads);
        }
    }

    private byte[] serializeGroupFanout(GroupFanoutEvent event) {
        try {
            byte[] payload = objectMapper.writeValueAsBytes(event);
            if (payload.length > maxGroupFanoutWireBytes) {
                throw new IllegalArgumentException(
                        "Serialized group fanout event exceeds max-wire-bytes: " + payload.length);
            }
            return payload;
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Failed to serialize group fanout event", exception);
        }
    }

    @Override
    public void publish(String key, Message data) {
        queueAdapter.send(TopicNames.DELIVERY, key, QueueMessageMapper.toProto(data).toByteArray());
    }

    /** 批量发布普通会话或通知消息，调用方负责提供稳定的 partition key。 */
    public void publishBatch(List<KeyedMessage<Message>> messages) {
        if (messages == null || messages.isEmpty()) {
            return;
        }
        List<KeyedMessage<byte[]>> payloads = new ArrayList<>(messages.size());
        for (KeyedMessage<Message> message : messages) {
            if (message != null && message.payload() != null) {
                payloads.add(new KeyedMessage<>(message.key(),
                        QueueMessageMapper.toProto(message.payload()).toByteArray()));
            }
        }
        queueAdapter.sendBatch(TopicNames.DELIVERY, payloads);
    }

    private static final int MAX_FANOUT_SEND_BATCH = 1_000;

    /**
     * 批量完成普通群写扩散。
     * 每条消息仅转换一次基础 Protobuf 模板，合并跨消息成员切片按有界批次提交队列，避免逐条阻塞 broker 确认。
     */
    public void publishForTargets(List<Message> templates, List<KeyedMessage<String>> targets) {
        if (templates == null || templates.isEmpty() || targets == null || targets.isEmpty()) {
            return;
        }
        List<ProtoQueueMessage> protoTemplates = templates.stream()
                .filter(Objects::nonNull)
                .map(QueueMessageMapper::toProto)
                .toList();
        if (protoTemplates.isEmpty()) {
            return;
        }
        int initialCapacity = Math.min(MAX_FANOUT_SEND_BATCH, protoTemplates.size() * targets.size());
        List<KeyedMessage<byte[]>> payloads = new ArrayList<>(initialCapacity);
        long totalRecords = 0L;
        long totalBytes = 0L;
        for (ProtoQueueMessage template : protoTemplates) {
            for (KeyedMessage<String> target : targets) {
                if (target == null) {
                    continue;
                }
                ProtoQueueMessage copy = template.toBuilder()
                        .setMsg(template.getMsg().toBuilder()
                                .setReceiverId(target.payload() == null ? "" : target.payload()))
                        .build();
                byte[] encoded = copy.toByteArray();
                totalRecords++;
                totalBytes += encoded.length;
                payloads.add(new KeyedMessage<>(target.key(), encoded));
                if (payloads.size() >= MAX_FANOUT_SEND_BATCH) {
                    queueAdapter.sendBatch(TopicNames.DELIVERY, payloads);
                    payloads.clear();
                }
            }
        }
        if (!payloads.isEmpty()) {
            queueAdapter.sendBatch(TopicNames.DELIVERY, payloads);
        }
        ImMetrics.groupFanoutAmplification(totalRecords, totalBytes);
    }
}
