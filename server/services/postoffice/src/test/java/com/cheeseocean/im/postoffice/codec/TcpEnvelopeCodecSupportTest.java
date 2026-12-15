package com.cheeseocean.im.postoffice.codec;

import com.cheeseocean.im.common.api.dto.dispatch.DispatchPayload;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.protocol.ServerEnvelope;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 验证 TCP 编解码快路径在 {@link DispatchPayload} 与 Map 载体下均输出正确帧类型。
 *
 * @author xxxcrel
 */
class TcpEnvelopeCodecSupportTest {

    @Test
    void shouldEncodeChatRecvFromDirectDispatchPayloadWithoutFallback() {
        Message message = new Message();
        message.setServerMsgId("srv-1");
        message.setSenderId("u1");
        message.setReceiverId("u2");
        message.setContent("hello".getBytes());

        DispatchPayload payload = new DispatchPayload();
        payload.setMsg(message);

        byte[] frame = TcpEnvelopeCodecSupport.encode(ServerEnvelope.chatRecv("req-1", payload));

        assertTrue(frame.length >= TcpEnvelopeCodecSupport.HEADER_LENGTH);
        assertEquals(TcpEnvelopeCodecSupport.TCP_RECV_MSG_NOTIFY, frame[3]);
    }

    @Test
    void shouldResolveFriendNotificationSubtypesFromDirectDispatchPayload() {
        Message created = new Message();
        created.setAttributes(Map.of("notificationType", "friend_request_created"));
        DispatchPayload createdPayload = new DispatchPayload();
        createdPayload.setMsg(created);

        byte[] createdFrame = TcpEnvelopeCodecSupport.encode(ServerEnvelope.chatRecv("req-2", createdPayload));
        assertEquals(TcpEnvelopeCodecSupport.TCP_FRIEND_APPLICATION_NOTIFY, createdFrame[3]);

        Message accepted = new Message();
        accepted.setAttributes(Map.of("notificationType", "friend_request_accepted"));
        DispatchPayload acceptedPayload = new DispatchPayload();
        acceptedPayload.setMsg(accepted);

        byte[] acceptedFrame = TcpEnvelopeCodecSupport.encode(ServerEnvelope.chatRecv("req-3", acceptedPayload));
        assertEquals(TcpEnvelopeCodecSupport.TCP_FRIEND_INFO_CHANGE_NOTIFY, acceptedFrame[3]);
    }

    @Test
    void decoderShouldCloseChannelImmediatelyOnInvalidMagic() {
        io.netty.channel.embedded.EmbeddedChannel channel =
                new io.netty.channel.embedded.EmbeddedChannel(new TcpEnvelopeDecoder(1024));
        byte[] garbage = new byte[64];
        java.util.Arrays.fill(garbage, (byte) 0x55);

        channel.writeInbound(io.netty.buffer.Unpooled.wrappedBuffer(garbage));

        assertTrue(!channel.isActive());
    }

    @Test
    void decoderShouldSkipRemainingBytesAndCloseOnceOnUnknownMsgType() {
        io.netty.channel.embedded.EmbeddedChannel channel =
                new io.netty.channel.embedded.EmbeddedChannel(new TcpEnvelopeDecoder(8192));
        java.nio.ByteBuffer frame = java.nio.ByteBuffer.allocate(TcpEnvelopeCodecSupport.HEADER_LENGTH + 4096);
        frame.putShort(TcpEnvelopeCodecSupport.MAGIC);
        frame.put(TcpEnvelopeCodecSupport.VERSION);
        frame.put((byte) 127); // 未知 msgType
        frame.putInt(4096);
        frame.put(new byte[16]);
        frame.putLong(System.currentTimeMillis());
        frame.put(new byte[4096]);

        io.netty.buffer.ByteBuf buf = io.netty.buffer.Unpooled.wrappedBuffer(frame.array());
        channel.writeInbound(buf);

        assertTrue(!channel.isActive());
        assertEquals(0, buf.readableBytes());
    }
}
