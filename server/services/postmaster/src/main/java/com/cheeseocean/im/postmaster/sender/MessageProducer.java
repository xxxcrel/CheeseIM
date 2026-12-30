package com.cheeseocean.im.postmaster.sender;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.event.GroupFanoutEvent;
import com.cheeseocean.im.common.core.constants.TopicNames;
import com.cheeseocean.im.common.core.metrics.ImMetrics;
import com.cheeseocean.im.common.core.queue.KeyedMessage;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import com.cheeseocean.im.common.core.queue.QueueProducer;
import com.cheeseocean.im.postmaster.delivery.OnlineDeliveryDispatcher;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 消息投递协调器：
 * <ul>
 *   <li>普通会话/通知及群写扩散成员消息不再经 {@code DELIVERY} 队列中转，直接交由
 *       {@link OnlineDeliveryDispatcher} 批量查路由并按网关节点合帧直推；</li>
 *   <li>大群扩散任务仍通过 {@link QueueAdapter} 投递至 {@link TopicNames#GROUP_FANOUT}。</li>
 * </ul>
 *
 * @author xxxcrel
 */
@Component
public class MessageProducer implements QueueProducer<Message> {

    private final QueueAdapter queueAdapter;
    private final ObjectMapper objectMapper;
    private final OnlineDeliveryDispatcher onlineDeliveryDispatcher;
    private final int maxGroupFanoutWireBytes;

    public MessageProducer(
            QueueAdapter queueAdapter,
            ObjectMapper objectMapper,
            OnlineDeliveryDispatcher onlineDeliveryDispatcher,
            @Value("${cheeseim.delivery.group-fanout.max-wire-bytes:786432}")
            int maxGroupFanoutWireBytes) {
        this.queueAdapter = queueAdapter;
        this.objectMapper = objectMapper;
        this.onlineDeliveryDispatcher = onlineDeliveryDispatcher;
        this.maxGroupFanoutWireBytes = Math.max(64 * 1024, maxGroupFanoutWireBytes);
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
        if (data == null) {
            return;
        }
        onlineDeliveryDispatcher.deliverBatch(List.of(data));
    }

    /** 批量异步直推普通会话或通知消息，避免阻塞 ingress 历史写库线程。 */
    public void publishBatch(List<KeyedMessage<Message>> messages) {
        if (messages == null || messages.isEmpty()) {
            return;
        }
        List<Message> batch = new ArrayList<>(messages.size());
        for (KeyedMessage<Message> message : messages) {
            if (message != null && message.payload() != null) {
                batch.add(message.payload());
            }
        }
        if (!batch.isEmpty()) {
            onlineDeliveryDispatcher.deliverBatchAsync(batch);
        }
    }

    /**
     * 批量完成普通群写扩散：提取有效成员 ID 后交由
     * {@link OnlineDeliveryDispatcher#deliverGroupBatch(List, List)} 单次查路由并复用至全批消息。
     */
    public void publishForTargets(List<Message> templates, List<KeyedMessage<String>> targets) {
        if (templates == null || templates.isEmpty() || targets == null || targets.isEmpty()) {
            return;
        }
        List<Message> validTemplates = templates.stream()
                .filter(template -> template != null)
                .toList();
        if (validTemplates.isEmpty()) {
            return;
        }
        List<String> memberIds = new ArrayList<>(targets.size());
        for (KeyedMessage<String> target : targets) {
            if (target == null) {
                continue;
            }
            String memberId = target.payload() == null ? "" : target.payload();
            if (!memberId.isBlank()) {
                memberIds.add(memberId);
            }
        }
        if (memberIds.isEmpty()) {
            return;
        }
        long templateBytes = 0L;
        for (Message template : validTemplates) {
            templateBytes += template.getContent() == null ? 0L : template.getContent().length;
        }
        onlineDeliveryDispatcher.deliverGroupBatch(validTemplates, memberIds);
        long totalRecords = (long) validTemplates.size() * memberIds.size();
        long totalBytes = templateBytes * memberIds.size();
        ImMetrics.groupFanoutAmplification(totalRecords, totalBytes);
    }
}
