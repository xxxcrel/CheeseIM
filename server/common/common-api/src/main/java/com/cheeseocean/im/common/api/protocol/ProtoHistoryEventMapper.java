package com.cheeseocean.im.common.api.protocol;

import com.cheeseocean.im.common.api.event.HistoryEvent;
import com.cheeseocean.im.common.api.protocol.proto.ProtoQueueHistoryEvent;
import com.google.protobuf.InvalidProtocolBufferException;

import java.util.stream.Collectors;

/**
 * {@code HistoryEvent} 与 protobuf 历史事件模型之间的转换器。
 *
 * @author xxxcrel
 */
public final class ProtoHistoryEventMapper {

    private ProtoHistoryEventMapper() {
    }

    public static ProtoQueueHistoryEvent toProto(HistoryEvent event) {
        ProtoQueueHistoryEvent.Builder builder = ProtoQueueHistoryEvent.newBuilder();
        if (event == null) {
            return builder.build();
        }
        if (event.getConversationId() != null) {
            builder.setConversationId(event.getConversationId());
        }
        if (event.getLastMaxSeq() != null) {
            builder.setLastMaxSeq(event.getLastMaxSeq());
        }
        if (event.getBeginSeq() != null) {
            builder.setBeginSeq(event.getBeginSeq());
        }
        if (event.getEndSeq() != null) {
            builder.setEndSeq(event.getEndSeq());
        }
        if (event.getMessages() != null && !event.getMessages().isEmpty()) {
            builder.addAllMessages(event.getMessages().stream()
                    .map(QueueMessageMapper::toProto)
                    .collect(Collectors.toList()));
        }
        return builder.build();
    }

    public static HistoryEvent fromProto(ProtoQueueHistoryEvent proto) {
        HistoryEvent event = new HistoryEvent();
        if (proto == null) {
            return event;
        }
        event.setConversationId(emptyToNull(proto.getConversationId()));
        if (proto.getLastMaxSeq() != 0L) {
            event.setLastMaxSeq(proto.getLastMaxSeq());
        }
        if (proto.getBeginSeq() != 0L) {
            event.setBeginSeq(proto.getBeginSeq());
        }
        if (proto.getEndSeq() != 0L) {
            event.setEndSeq(proto.getEndSeq());
        }
        if (proto.getMessagesCount() > 0) {
            event.setMessages(proto.getMessagesList().stream()
                    .map(QueueMessageMapper::fromProto)
                    .collect(Collectors.toList()));
        }
        return event;
    }

    public static HistoryEvent parse(byte[] body) throws InvalidProtocolBufferException {
        try {
            return fromProto(ProtoQueueHistoryEvent.parseFrom(body));
        } catch (IllegalArgumentException e) {
            throw new InvalidProtocolBufferException(e);
        }
    }

    private static String emptyToNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }
}
