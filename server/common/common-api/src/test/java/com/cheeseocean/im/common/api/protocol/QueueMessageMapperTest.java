package com.cheeseocean.im.common.api.protocol;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.protocol.proto.ProtoQueueMessage;
import com.google.protobuf.InvalidProtocolBufferException;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class QueueMessageMapperTest {

    @Test
    void shouldRoundTripQueueMessageWithoutChangingClientPayload() throws Exception {
        Message message = new Message();
        message.setClientMsgId("client-1");
        message.setAttributes(Map.of("gatewayRecvAtMs", "spoof"));
        message.setGatewayRecvAtMs(123456789L);
        message.setMembershipVersion(7L);
        message.setPayloadFingerprint("fp-sha256-1");
        ProtoQueueMessage wire = QueueMessageMapper.toProto(message);

        Message decoded = QueueMessageMapper.parse(wire.toByteArray());
        assertEquals(123456789L, decoded.getGatewayRecvAtMs());
        assertEquals(7L, decoded.getMembershipVersion());
        assertEquals("fp-sha256-1", decoded.getPayloadFingerprint());
        assertEquals(message.getAttributes(), decoded.getAttributes());
        assertEquals(0L, ProtoEnvelopeMapper.parseMessage(wire.getMsg().toByteArray()).getGatewayRecvAtMs());
        assertEquals(0L, ProtoEnvelopeMapper.parseMessage(wire.getMsg().toByteArray()).getMembershipVersion());
        assertNull(ProtoEnvelopeMapper.parseMessage(wire.getMsg().toByteArray()).getPayloadFingerprint());
        assertEquals(ProtoMessageMapper.toProto(message), wire.getMsg());
        assertEquals(ProtoMessageMapper.toProto(message), ProtoMessageMapper.toProto(decoded));
    }

    @Test
    void shouldPreserveZeroTimestamp() throws Exception {
        Message message = new Message();
        Message decoded = QueueMessageMapper.parse(QueueMessageMapper.toProto(message).toByteArray());
        assertEquals(0L, decoded.getGatewayRecvAtMs());
        assertNull(decoded.getPayloadFingerprint());
    }

    @Test
    void shouldIgnoreBlankPayloadFingerprintWhenEncoding() throws Exception {
        Message message = new Message();
        message.setPayloadFingerprint("   ");
        ProtoQueueMessage wire = QueueMessageMapper.toProto(message);
        assertEquals("", wire.getPayloadFingerprint());
        assertNull(QueueMessageMapper.parse(wire.toByteArray()).getPayloadFingerprint());
    }

    @Test
    void shouldRejectMissingMessage() {
        ProtoQueueMessage wire = ProtoQueueMessage.newBuilder().setGatewayRecvAtMs(123L).build();
        assertThrows(IllegalArgumentException.class, () -> QueueMessageMapper.fromProto(wire));
        assertThrows(InvalidProtocolBufferException.class, () -> QueueMessageMapper.parse(wire.toByteArray()));
    }
}
