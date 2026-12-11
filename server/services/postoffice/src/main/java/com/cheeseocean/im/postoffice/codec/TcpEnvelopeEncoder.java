package com.cheeseocean.im.postoffice.codec;

import com.cheeseocean.im.common.api.protocol.ServerEnvelope;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.MessageToByteEncoder;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import org.slf4j.Logger;

/**
 * TCP 二进制帧编码器，将 {@link ServerEnvelope} 编码为字节流。无实例状态，支持全连接 {@code @Sharable} 单例复用。
 *
 * @author xxxcrel
 */
@ChannelHandler.Sharable
public class TcpEnvelopeEncoder extends MessageToByteEncoder<ServerEnvelope> {

    private static final Logger logger = CommonLoggers.POSTOFFICE;

    @Override
    protected void encode(ChannelHandlerContext ctx, ServerEnvelope msg, ByteBuf out) throws Exception {
        try {
            byte[] messageBytes = TcpEnvelopeCodecSupport.encode(msg);
            out.writeBytes(messageBytes);

            logger.debug("Encoded TCP message: command={}, requestId={}",
                    msg.getCommand(), msg.getRequestId());

        } catch (Exception e) {
            logger.error("Failed to encode TCP message to {}", ctx.channel().remoteAddress(), e);
            throw e;
        }
    }
}
