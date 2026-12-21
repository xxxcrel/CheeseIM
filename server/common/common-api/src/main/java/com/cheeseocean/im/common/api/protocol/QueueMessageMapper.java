package com.cheeseocean.im.common.api.protocol;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.protocol.proto.ProtoQueueMessage;
import com.google.protobuf.InvalidProtocolBufferException;

/**
 * 内部队列消息转换器，保留网关接收时间。
 */
public final class QueueMessageMapper {

    private QueueMessageMapper() {
    }

    public static ProtoQueueMessage toProto(Message message) {
        ProtoQueueMessage.Builder builder = ProtoQueueMessage.newBuilder()
                .setMsg(ProtoMessageMapper.toProto(message))
                .setGatewayRecvAtMs(message.getGatewayRecvAtMs())
                .setMembershipVersion(message.getMembershipVersion());
        if (message.getPayloadFingerprint() != null && !message.getPayloadFingerprint().isBlank()) {
            builder.setPayloadFingerprint(message.getPayloadFingerprint());
        }
        return builder.build();
    }

    public static Message fromProto(ProtoQueueMessage proto) {
        if (!proto.hasMsg()) {
            throw new IllegalArgumentException("Queue message missing msg");
        }
        Message message = ProtoMessageMapper.fromProto(proto.getMsg());
        message.setGatewayRecvAtMs(proto.getGatewayRecvAtMs());
        message.setMembershipVersion(proto.getMembershipVersion());
        if (!proto.getPayloadFingerprint().isEmpty()) {
            message.setPayloadFingerprint(proto.getPayloadFingerprint());
        }
        return message;
    }

    public static Message parse(byte[] body) throws InvalidProtocolBufferException {
        try {
            return fromProto(ProtoQueueMessage.parseFrom(body));
        } catch (IllegalArgumentException e) {
            throw new InvalidProtocolBufferException(e);
        }
    }
}
