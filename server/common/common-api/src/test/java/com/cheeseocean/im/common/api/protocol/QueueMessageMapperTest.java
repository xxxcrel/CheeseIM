package com.cheeseocean.im.common.api.protocol;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.event.HistoryEvent;
import com.cheeseocean.im.common.api.protocol.proto.ProtoQueueHistoryEvent;
import com.cheeseocean.im.common.api.protocol.proto.ProtoQueueMessage;
import com.google.protobuf.InvalidProtocolBufferException;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class QueueMessageMapperTest {

    @Test
    void shouldRoundTripQueueAndHistoryWithoutChangingClientPayload() throws Exception {
        Message message = new Message();
        message.setClientMsgId("client-1");
        message.setAttributes(Map.of("gatewayRecvAtMs", "spoof"));
        message.setGatewayRecvAtMs(123456789L);
        message.setMembershipVersion(7L);
        ProtoQueueMessage wire = QueueMessageMapper.toProto(message);

        Message decoded = QueueMessageMapper.parse(wire.toByteArray());
        assertEquals(123456789L, decoded.getGatewayRecvAtMs());
        assertEquals(7L, decoded.getMembershipVersion());
        assertEquals(message.getAttributes(), decoded.getAttributes());
        assertEquals(0L, ProtoEnvelopeMapper.parseMessage(wire.getMsg().toByteArray()).getGatewayRecvAtMs());
        assertEquals(0L, ProtoEnvelopeMapper.parseMessage(wire.getMsg().toByteArray()).getMembershipVersion());
        assertEquals(ProtoMessageMapper.toProto(message), wire.getMsg());
        assertEquals(ProtoMessageMapper.toProto(message), ProtoMessageMapper.toProto(decoded));

        HistoryEvent event = new HistoryEvent();
        event.setMessages(List.of(message));
        HistoryEvent decodedEvent = ProtoHistoryEventMapper.parse(ProtoHistoryEventMapper.toProto(event).toByteArray());
        assertEquals(123456789L, decodedEvent.getMessages().getFirst().getGatewayRecvAtMs());
        assertEquals(7L, decodedEvent.getMessages().getFirst().getMembershipVersion());
    }

    @Test
    void shouldPreserveZeroTimestamp() throws Exception {
        Message message = new Message();
        assertEquals(0L, QueueMessageMapper.parse(QueueMessageMapper.toProto(message).toByteArray()).getGatewayRecvAtMs());
    }

    @Test
    void shouldRejectMissingMessage() {
        ProtoQueueMessage wire = ProtoQueueMessage.newBuilder().setGatewayRecvAtMs(123L).build();
        assertThrows(IllegalArgumentException.class, () -> QueueMessageMapper.fromProto(wire));
        assertThrows(InvalidProtocolBufferException.class, () -> QueueMessageMapper.parse(wire.toByteArray()));
        ProtoQueueHistoryEvent history = ProtoQueueHistoryEvent.newBuilder().addMessages(wire).build();
        assertThrows(InvalidProtocolBufferException.class, () -> ProtoHistoryEventMapper.parse(history.toByteArray()));
    }
}
