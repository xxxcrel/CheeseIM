package com.cheeseocean.im.postoffice.codec;

import com.cheeseocean.im.common.api.protocol.ClientEnvelope;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.ByteToMessageDecoder;
import org.slf4j.Logger;

import java.nio.charset.StandardCharsets;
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

    private static final Logger log = CommonLoggers.POSTOFFICE;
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
                log.warn("event=tcp_invalid_magic magic=0x{} expected=0x{} remote={}",
                        Integer.toHexString(magic & 0xFFFF),
                        Integer.toHexString(TcpEnvelopeCodecSupport.MAGIC & 0xFFFF),
                        ctx.channel().remoteAddress());
                in.skipBytes(in.readableBytes());
                ctx.close();
                return;
            }

            byte version = in.readByte();
            if (version != TcpEnvelopeCodecSupport.VERSION) {
                log.warn("event=tcp_unsupported_version version={} expected={} remote={}",
                        version, TcpEnvelopeCodecSupport.VERSION, ctx.channel().remoteAddress());
                in.skipBytes(in.readableBytes());
                ctx.close();
                return;
            }

            byte msgType = in.readByte();
            int dataLength = in.readInt();

            if (dataLength < 0 || dataLength > maxDataLength) {
                log.warn("event=tcp_invalid_data_length length={} maxAllowed={} remote={}",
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

            byte[] operationIdBytes = new byte[16];
            in.readBytes(operationIdBytes);
            String operationId = new String(operationIdBytes, StandardCharsets.UTF_8).trim();

            in.skipBytes(8);

            byte[] dataBytes = new byte[dataLength];
            if (dataLength > 0) {
                in.readBytes(dataBytes);
            }

            ClientEnvelope envelope = TcpEnvelopeCodecSupport.decode(msgType, operationId, dataBytes);
            out.add(envelope);

            log.debug("event=tcp_message_decoded msgType={} operationId={} command={}",
                    msgType, operationId, envelope.getCommand());

        } catch (Exception e) {
            log.warn("event=tcp_frame_decode_failed remote={} exception={}",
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
        log.error("event=tcp_decoder_exception remote={}",
                ctx.channel().remoteAddress(), SafeLogSanitizer.sanitizeThrowable(cause));
        ctx.close();
    }
}
