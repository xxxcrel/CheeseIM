package com.cheeseocean.im.postoffice.codec;

import com.cheeseocean.im.common.api.protocol.ServerEnvelope;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.MessageToByteEncoder;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
import org.slf4j.Logger;

/**
 * TCP 二进制帧编码器，将 {@link ServerEnvelope} 编码为字节流。无实例状态，支持全连接 {@code @Sharable} 单例复用。
 *
 * @author xxxcrel
 */
@ChannelHandler.Sharable
public class TcpEnvelopeEncoder extends MessageToByteEncoder<ServerEnvelope> {

    private static final Logger log = CommonLoggers.POSTOFFICE;

    @Override
    protected void encode(ChannelHandlerContext ctx, ServerEnvelope msg, ByteBuf out) throws Exception {
        try {
            byte[] messageBytes = TcpEnvelopeCodecSupport.encode(msg);
            out.writeBytes(messageBytes);

            log.debug("event=tcp_message_encoded command={} requestId={}",
                    msg.getCommand(), msg.getRequestId());

        } catch (Exception e) {
            log.error("event=tcp_message_encode_failed remote={}",
                    ctx.channel().remoteAddress(), SafeLogSanitizer.sanitizeThrowable(e));
            throw e;
        }
    }
}
