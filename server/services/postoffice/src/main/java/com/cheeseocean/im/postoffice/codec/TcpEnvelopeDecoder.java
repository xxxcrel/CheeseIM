package com.cheeseocean.im.postoffice.codec;

import com.cheeseocean.im.common.api.protocol.ClientEnvelope;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.ByteToMessageDecoder;
import org.slf4j.Logger;

import java.util.List;

/**
 * TCP 二进制帧解码器，将字节流按固定 32 字节帧头 + 负载长度解码为 {@link ClientEnvelope}。
 *
 * <pre>
 * +--------+--------+--------+--------+--------+--------+--------+--------+
 * | Magic  | Version| CommandType| Length |  OperationID (16 bytes)       |
 * +--------+--------+--------+--------+--------+--------+--------+--------+
 * |                    Timestamp (8 bytes)                               |
 * +--------+--------+--------+--------+--------+--------+--------+--------+
 * |                    Data (Length bytes)                               |
 * +--------+--------+--------+--------+--------+--------+--------+--------+
 * </pre>
 *
 * @author xxxcrel
 */
public class TcpEnvelopeDecoder extends ByteToMessageDecoder {

    private static final Logger logger = CommonLoggers.POSTOFFICE;
    private final int maxDataLength;

    public TcpEnvelopeDecoder(int maxDataLength) {
        this.maxDataLength = Math.max(1, maxDataLength);
    }

    @Override
    protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) throws Exception {
        try {
            if (in.readableBytes() < TcpEnvelopeCodecSupport.HEADER_LENGTH) {
                return;
            }

            in.markReaderIndex();

            short magic = in.readShort();
            if (magic != TcpEnvelopeCodecSupport.MAGIC) {
                logger.warn("Invalid magic number: 0x{}, expected: 0x{}, closing channel {}",
                        Integer.toHexString(magic & 0xFFFF),
                        Integer.toHexString(TcpEnvelopeCodecSupport.MAGIC & 0xFFFF),
                        ctx.channel().remoteAddress());
                in.skipBytes(in.readableBytes());
                ctx.close();
                return;
            }

            byte version = in.readByte();
            if (version != TcpEnvelopeCodecSupport.VERSION) {
                logger.warn("Unsupported protocol version: {}, expected: {}, closing channel {}",
                        version, TcpEnvelopeCodecSupport.VERSION, ctx.channel().remoteAddress());
                in.skipBytes(in.readableBytes());
                ctx.close();
                return;
            }

            byte msgType = in.readByte();
            int dataLength = in.readInt();

            if (dataLength < 0 || dataLength > maxDataLength) {
                logger.warn("Invalid data length: {}, max allowed: {}, closing channel {}",
                        dataLength, maxDataLength, ctx.channel().remoteAddress());
                in.skipBytes(in.readableBytes());
                ctx.close();
                return;
            }

            int totalLength = TcpEnvelopeCodecSupport.HEADER_LENGTH + dataLength;
            // 已读取前 8 字节（Magic/Version/CommandType/Length），校验剩余帧头与负载是否完整到达。
            if (in.readableBytes() < totalLength - 8) {
                in.resetReaderIndex();
                return;
            }

            byte[] operationIDBytes = new byte[16];
            in.readBytes(operationIDBytes);
            String operationID = new String(operationIDBytes, "UTF-8").trim();

            long timestamp = in.readLong();

            byte[] dataBytes = new byte[dataLength];
            if (dataLength > 0) {
                in.readBytes(dataBytes);
            }

            ClientEnvelope envelope = TcpEnvelopeCodecSupport.decode(msgType, operationID, dataBytes);
            out.add(envelope);

            logger.debug("Decoded TCP message: msgType={}, operationID={}, command={}",
                    msgType, operationID, envelope.getCommand());

        } catch (Exception e) {
            logger.warn("event=tcp_frame_decode_failed remote={} exception={}",
                    ctx.channel().remoteAddress(), SafeLogSanitizer.exceptionSummary(e));

            in.resetReaderIndex();
            if (in.readableBytes() > 0) {
                in.skipBytes(in.readableBytes());
            }

            ctx.close();
        }
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
        logger.error("event=tcp_decoder_exception remote={}",
                ctx.channel().remoteAddress(), SafeLogSanitizer.sanitizeThrowable(cause));
        ctx.close();
    }
}
