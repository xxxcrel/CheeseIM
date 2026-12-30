package com.cheeseocean.im.common.api.protocol;

import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageReq;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchPayload;
import com.cheeseocean.im.common.api.dto.dispatch.GatewayPushFrame;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.user.KickoffCommand;
import com.cheeseocean.im.common.api.protocol.proto.ProtoDispatchMessageReq;
import com.cheeseocean.im.common.api.protocol.proto.ProtoDispatchPayload;
import com.cheeseocean.im.common.api.protocol.proto.ProtoGatewayPushBatchItemResult;
import com.cheeseocean.im.common.api.protocol.proto.ProtoGatewayPushFrame;
import com.cheeseocean.im.common.api.protocol.proto.ProtoKickoffCommand;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * 服务端内部直连推流帧 {@link GatewayPushFrame} 与二进制 Protobuf 模型之间的无损编解码器。
 *
 * <p>仅用于 {@code postmaster} / {@code postoffice} 间 {@code :5149} 内部通道，消除热路径 JSON 序列化开销。</p>
 *
 * @author xxxcrel
 */
public final class ProtoGatewayPushFrameMapper {

    private ProtoGatewayPushFrameMapper() {
    }

    public static byte[] toBytes(GatewayPushFrame frame) {
        return toProto(frame).toByteArray();
    }

    public static GatewayPushFrame parse(byte[] bytes) throws IOException {
        if (bytes == null || bytes.length == 0) {
            throw new IOException("Empty gateway push frame payload");
        }
        return fromProto(ProtoGatewayPushFrame.parseFrom(bytes));
    }

    public static ProtoGatewayPushFrame toProto(GatewayPushFrame frame) {
        ProtoGatewayPushFrame.Builder builder = ProtoGatewayPushFrame.newBuilder();
        if (frame == null) {
            return builder.build();
        }
        builder.setRequestId(frame.getRequestId());
        builder.setFrameType(frame.getFrameType());
        if (frame.getAuthToken() != null) {
            builder.setAuthToken(frame.getAuthToken());
        }
        if (frame.getDeliveryReq() != null) {
            builder.setDeliveryReq(toProtoDeliveryReq(frame.getDeliveryReq()));
        }
        if (frame.getDeliveryBatch() != null && !frame.getDeliveryBatch().isEmpty()) {
            for (DispatchMessageReq req : frame.getDeliveryBatch()) {
                if (req != null) {
                    builder.addDeliveryBatch(toProtoDeliveryReq(req));
                }
            }
        }
        if (frame.getKickoffCommand() != null) {
            builder.setKickoffCommand(toProtoKickoff(frame.getKickoffCommand()));
        }
        if (frame.getStatusCode() != null) {
            builder.setStatusCode(frame.getStatusCode());
        }
        if (frame.getMessage() != null) {
            builder.setMessage(frame.getMessage());
        }
        if (frame.getBatchResults() != null && !frame.getBatchResults().isEmpty()) {
            for (GatewayPushFrame.BatchItemResult item : frame.getBatchResults()) {
                ProtoGatewayPushBatchItemResult.Builder itemBuilder =
                        ProtoGatewayPushBatchItemResult.newBuilder();
                if (item != null) {
                    if (item.getStatusCode() != null) {
                        itemBuilder.setStatusCode(item.getStatusCode());
                    }
                    if (item.getMessage() != null) {
                        itemBuilder.setMessage(item.getMessage());
                    }
                }
                builder.addBatchResults(itemBuilder.build());
            }
        }
        return builder.build();
    }

    public static GatewayPushFrame fromProto(ProtoGatewayPushFrame proto) {
        GatewayPushFrame frame = new GatewayPushFrame();
        if (proto == null) {
            return frame;
        }
        frame.setRequestId(proto.getRequestId());
        frame.setFrameType(proto.getFrameType());
        frame.setAuthToken(emptyToNull(proto.getAuthToken()));
        if (proto.hasDeliveryReq()) {
            frame.setDeliveryReq(fromProtoDeliveryReq(proto.getDeliveryReq()));
        }
        if (proto.getDeliveryBatchCount() > 0) {
            List<DispatchMessageReq> batch = new ArrayList<>(proto.getDeliveryBatchCount());
            for (ProtoDispatchMessageReq req : proto.getDeliveryBatchList()) {
                batch.add(fromProtoDeliveryReq(req));
            }
            frame.setDeliveryBatch(batch);
        }
        if (proto.hasKickoffCommand()) {
            frame.setKickoffCommand(fromProtoKickoff(proto.getKickoffCommand()));
        }
        if (proto.hasStatusCode()) {
            frame.setStatusCode(proto.getStatusCode());
        }
        frame.setMessage(emptyToNull(proto.getMessage()));
        if (proto.getBatchResultsCount() > 0) {
            List<GatewayPushFrame.BatchItemResult> results = new ArrayList<>(proto.getBatchResultsCount());
            for (ProtoGatewayPushBatchItemResult item : proto.getBatchResultsList()) {
                GatewayPushFrame.BatchItemResult mapped = new GatewayPushFrame.BatchItemResult();
                if (item.hasStatusCode()) {
                    mapped.setStatusCode(item.getStatusCode());
                }
                mapped.setMessage(emptyToNull(item.getMessage()));
                results.add(mapped);
            }
            frame.setBatchResults(results);
        }
        return frame;
    }

    private static ProtoDispatchMessageReq toProtoDeliveryReq(DispatchMessageReq req) {
        ProtoDispatchMessageReq.Builder builder = ProtoDispatchMessageReq.newBuilder();
        if (req.getUserId() != null) {
            builder.setUserId(req.getUserId());
        }
        if (req.getConnectionIds() != null && !req.getConnectionIds().isEmpty()) {
            for (String connId : req.getConnectionIds()) {
                if (connId != null) {
                    builder.addConnectionIds(connId);
                }
            }
        }
        if (req.getPayload() != null) {
            builder.setPayload(toProtoPayload(req.getPayload()));
        }
        return builder.build();
    }

    private static DispatchMessageReq fromProtoDeliveryReq(ProtoDispatchMessageReq proto) {
        DispatchMessageReq req = new DispatchMessageReq();
        req.setUserId(emptyToNull(proto.getUserId()));
        if (proto.getConnectionIdsCount() > 0) {
            req.setConnectionIds(new ArrayList<>(proto.getConnectionIdsList()));
        }
        if (proto.hasPayload()) {
            req.setPayload(fromProtoPayload(proto.getPayload()));
        }
        return req;
    }

    private static ProtoDispatchPayload toProtoPayload(DispatchPayload payload) {
        ProtoDispatchPayload.Builder builder = ProtoDispatchPayload.newBuilder();
        if (payload.getMsg() != null) {
            builder.setMsg(ProtoMessageMapper.toProto(payload.getMsg()));
            if (payload.getMsg().getGatewayRecvAtMs() > 0L) {
                builder.setGatewayRecvAtMs(payload.getMsg().getGatewayRecvAtMs());
            }
        }
        if (payload.getEnvelope() != null) {
            builder.setEnvelope(ProtoEnvelopeMapper.toProto(payload.getEnvelope()));
        }
        if (payload.getDeliveryId() != null) {
            builder.setDeliveryId(payload.getDeliveryId());
        }
        return builder.build();
    }

    private static DispatchPayload fromProtoPayload(ProtoDispatchPayload proto) {
        DispatchPayload payload = new DispatchPayload();
        if (proto.hasMsg()) {
            Message msg =
                    ProtoMessageMapper.fromProto(proto.getMsg());
            if (proto.getGatewayRecvAtMs() > 0L) {
                msg.setGatewayRecvAtMs(proto.getGatewayRecvAtMs());
            }
            payload.setMsg(msg);
        }
        if (proto.hasEnvelope()) {
            payload.setEnvelope(ProtoEnvelopeMapper.fromProto(proto.getEnvelope()));
        }
        payload.setDeliveryId(emptyToNull(proto.getDeliveryId()));
        return payload;
    }

    private static ProtoKickoffCommand toProtoKickoff(KickoffCommand command) {
        ProtoKickoffCommand.Builder builder = ProtoKickoffCommand.newBuilder();
        if (command.getUserId() != null) {
            builder.setUserId(command.getUserId());
        }
        if (command.getSessionId() != null) {
            builder.setSessionId(command.getSessionId());
        }
        if (command.getDeviceId() != null) {
            builder.setDeviceId(command.getDeviceId());
        }
        if (command.getConnectionId() != null) {
            builder.setConnectionId(command.getConnectionId());
        }
        if (command.getLoginLeaseGeneration() != null) {
            builder.setLoginLeaseGeneration(command.getLoginLeaseGeneration());
        }
        if (command.getReason() != null) {
            builder.setReason(command.getReason());
        }
        return builder.build();
    }

    private static KickoffCommand fromProtoKickoff(ProtoKickoffCommand proto) {
        KickoffCommand command = new KickoffCommand();
        command.setUserId(emptyToNull(proto.getUserId()));
        command.setSessionId(emptyToNull(proto.getSessionId()));
        command.setDeviceId(emptyToNull(proto.getDeviceId()));
        command.setConnectionId(emptyToNull(proto.getConnectionId()));
        if (proto.hasLoginLeaseGeneration()) {
            command.setLoginLeaseGeneration(proto.getLoginLeaseGeneration());
        }
        command.setReason(emptyToNull(proto.getReason()));
        return command;
    }

    private static String emptyToNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }
}
