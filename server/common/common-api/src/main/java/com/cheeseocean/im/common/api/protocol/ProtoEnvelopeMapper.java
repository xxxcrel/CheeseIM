package com.cheeseocean.im.common.api.protocol;

import com.cheeseocean.im.common.api.dto.dispatch.DispatchPayload;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.protocol.proto.ProtoAuthRequest;
import com.cheeseocean.im.common.api.protocol.proto.ProtoAuthResponse;
import com.cheeseocean.im.common.api.protocol.proto.ProtoChatDeliveryNotify;
import com.cheeseocean.im.common.api.protocol.proto.ProtoChatReadNotify;
import com.cheeseocean.im.common.api.protocol.proto.ProtoChatRevokeNotify;
import com.cheeseocean.im.common.api.protocol.proto.ProtoChatSendAcceptedState;
import com.cheeseocean.im.common.api.protocol.proto.ProtoChatSendAck;
import com.cheeseocean.im.common.api.protocol.proto.ProtoChatTypingNotify;
import com.cheeseocean.im.common.api.protocol.proto.ProtoClientEnvelope;
import com.cheeseocean.im.common.api.protocol.proto.ProtoConnectResponse;
import com.cheeseocean.im.common.api.protocol.proto.ProtoErrorResponse;
import com.cheeseocean.im.common.api.protocol.proto.ProtoForceLogoutNotify;
import com.cheeseocean.im.common.api.protocol.proto.ProtoHeartbeatResponse;
import com.cheeseocean.im.common.api.protocol.proto.ProtoMessage;
import com.cheeseocean.im.common.api.protocol.proto.ProtoServerEnvelope;
import com.cheeseocean.im.common.api.protocol.proto.ProtoServerGoawayNotify;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 统一封装协议层 envelope 与 protobuf 结构之间的转换。
 *
 * @author xxxcrel
 */
public final class ProtoEnvelopeMapper {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private ProtoEnvelopeMapper() {
    }

    public static ClientEnvelope fromProto(ProtoClientEnvelope proto) {
        ClientEnvelope envelope = new ClientEnvelope();
        envelope.setCommand(CommandType.fromCode(proto.getCommand()));
        envelope.setRequestId(proto.getRequestId());
        envelope.setBody(resolveClientBody(proto));
        return envelope;
    }

    public static ProtoServerEnvelope toProto(ServerEnvelope envelope) {
        ProtoServerEnvelope.Builder builder = ProtoServerEnvelope.newBuilder()
                .setCommand(envelope.getCommand().getCode())
                .setRequestId(envelope.getRequestId() == null ? "" : envelope.getRequestId());
        switch (envelope.getCommand()) {
            case CONNECT -> builder.setConnect(toConnectResponse(envelope.getBody()));
            case AUTH -> builder.setAuth(toAuthResponse(envelope.getBody()));
            case HEARTBEAT -> builder.setHeartbeat(toHeartbeatResponse(envelope.getBody()));
            case CHAT_SEND_ACK -> builder.setChatSendAck(toChatSendAck(envelope.getBody()));
            case CHAT_RECV -> builder.setChatMessage(ProtoMessageMapper.toProto(toDispatchPayload(envelope.getBody()).getMsg()));
            case CHAT_READ -> builder.setChatReadNotify(toChatReadNotify(envelope.getBody()));
            case CHAT_REVOKE -> builder.setChatRevokeNotify(toChatRevokeNotify(envelope.getBody()));
            case CHAT_TYPING -> builder.setChatTypingNotify(toChatTypingNotify(envelope.getBody()));
            case CHAT_DELIVERY -> builder.setChatDeliveryNotify(toChatDeliveryNotify(envelope.getBody()));
            case FORCE_LOGOUT -> builder.setForceLogout(toForceLogoutNotify(envelope.getBody()));
            case SERVER_GOAWAY -> builder.setServerGoaway(toServerGoawayNotify(envelope.getBody()));
            case ERROR -> builder.setError(toErrorResponse(envelope.getBody()));
            default -> builder.setError(ProtoErrorResponse.newBuilder()
                    .setCode(500)
                    .setMessage("unsupported envelope command")
                    .build());
        }
        return builder.build();
    }

    /**
     * 将 {@link ProtoServerEnvelope} 还原为领域 {@link ServerEnvelope}，供网关内部直推通道无损解码控制通知。
     */
    public static ServerEnvelope fromProto(ProtoServerEnvelope proto) {
        if (proto == null) {
            return null;
        }
        CommandType command = CommandType.fromCode(proto.getCommand());
        String requestId = proto.getRequestId().isEmpty() ? null : proto.getRequestId();
        Object body = switch (proto.getPayloadCase()) {
            case CONNECT -> {
                Map<String, Object> map = new LinkedHashMap<>();
                map.put("connId", proto.getConnect().getConnId());
                map.put("message", proto.getConnect().getMessage());
                yield map;
            }
            case AUTH -> {
                Map<String, Object> map = new LinkedHashMap<>();
                map.put("userId", proto.getAuth().getUserId());
                map.put("message", proto.getAuth().getMessage());
                yield map;
            }
            case HEARTBEAT -> proto.getHeartbeat().getMessage();
            case CHAT_SEND_ACK -> {
                Map<String, Object> map = new LinkedHashMap<>();
                map.put("serverMsgID", proto.getChatSendAck().getServerMsgId());
                map.put("clientMsgID", proto.getChatSendAck().getClientMsgId());
                map.put("sendTime", proto.getChatSendAck().getSendTime());
                map.put("acceptedAt", proto.getChatSendAck().getAcceptedAt());
                yield map;
            }
            case CHAT_MESSAGE -> {
                DispatchPayload payload = new DispatchPayload();
                payload.setMsg(ProtoMessageMapper.fromProto(proto.getChatMessage()));
                yield payload;
            }
            case CHAT_READ_NOTIFY -> {
                ProtoChatReadNotify notify = proto.getChatReadNotify();
                Map<String, Object> map = new LinkedHashMap<>();
                map.put("conversationId", notify.getConversationId());
                map.put("readerId", notify.getReaderId());
                map.put("readSeq", notify.getReadSeq());
                map.put("updatedAt", notify.getUpdatedAt());
                yield map;
            }
            case CHAT_REVOKE_NOTIFY -> {
                ProtoChatRevokeNotify notify = proto.getChatRevokeNotify();
                Map<String, Object> map = new LinkedHashMap<>();
                map.put("conversationId", notify.getConversationId());
                map.put("serverMsgId", notify.getServerMsgId());
                map.put("operatorUserId", notify.getOperatorUserId());
                map.put("operatorName", notify.getOperatorName());
                map.put("targetSenderId", notify.getTargetSenderId());
                map.put("targetSenderName", notify.getTargetSenderName());
                map.put("revokedAt", notify.getRevokedAt());
                map.put("mutationVersion", notify.getMutationVersion());
                yield map;
            }
            case CHAT_TYPING_NOTIFY -> {
                ProtoChatTypingNotify notify = proto.getChatTypingNotify();
                Map<String, Object> map = new LinkedHashMap<>();
                map.put("conversationId", notify.getConversationId());
                map.put("senderId", notify.getSenderId());
                map.put("action", notify.getAction());
                map.put("expiresAt", notify.getExpiresAt());
                yield map;
            }
            case CHAT_DELIVERY_NOTIFY -> {
                ProtoChatDeliveryNotify notify = proto.getChatDeliveryNotify();
                Map<String, Object> map = new LinkedHashMap<>();
                map.put("conversationId", notify.getConversationId());
                map.put("recipientId", notify.getRecipientId());
                map.put("deviceId", notify.getDeviceId());
                map.put("deliveredSeq", notify.getDeliveredSeq());
                map.put("updatedAt", notify.getUpdatedAt());
                yield map;
            }
            case FORCE_LOGOUT -> {
                ProtoForceLogoutNotify notify = proto.getForceLogout();
                Map<String, Object> map = new LinkedHashMap<>();
                map.put("reason", notify.getReason());
                map.put("sessionId", notify.getSessionId());
                map.put("deviceId", notify.getDeviceId());
                map.put("occurredAt", notify.getOccurredAt());
                yield map;
            }
            case SERVER_GOAWAY -> {
                ProtoServerGoawayNotify notify = proto.getServerGoaway();
                Map<String, Object> map = new LinkedHashMap<>();
                map.put("reason", notify.getReason());
                map.put("reconnectDelayMinMs", notify.getReconnectDelayMinMs());
                map.put("reconnectDelayMaxMs", notify.getReconnectDelayMaxMs());
                map.put("deadlineInMs", notify.getDeadlineInMs());
                map.put("endpointHints", new ArrayList<>(notify.getEndpointHintsList()));
                yield map;
            }
            case ERROR -> {
                Map<String, Object> map = new LinkedHashMap<>();
                map.put("code", proto.getError().getCode());
                map.put("message", proto.getError().getMessage());
                yield map;
            }
            case PAYLOAD_NOT_SET -> null;
        };
        return ServerEnvelope.of(command, requestId, body);
    }

    private static byte[] resolveClientBody(ProtoClientEnvelope proto) {
        return switch (proto.getPayloadCase()) {
            case AUTH -> proto.getAuth().toByteArray();
            case CHAT_MESSAGE -> proto.getChatMessage().toByteArray();
            case CHAT_READ -> proto.getChatRead().toByteArray();
            case CHAT_REVOKE -> proto.getChatRevoke().toByteArray();
            case CHAT_TYPING -> proto.getChatTyping().toByteArray();
            case CHAT_DELIVERY_ACK -> proto.getChatDeliveryAck().toByteArray();
            case PAYLOAD_NOT_SET -> null;
        };
    }

    private static ProtoAuthResponse toAuthResponse(Object body) {
        Map<?, ?> map = OBJECT_MAPPER.convertValue(body, Map.class);
        return ProtoAuthResponse.newBuilder()
                .setUserId(stringValue(firstNonNull(map.get("userID"), map.get("userId"))))
                .setMessage(stringValue(map.get("message")))
                .build();
    }

    private static ProtoConnectResponse toConnectResponse(Object body) {
        if (body == null) {
            return ProtoConnectResponse.getDefaultInstance();
        }
        if (body instanceof String message) {
            return ProtoConnectResponse.newBuilder()
                    .setMessage(message)
                    .build();
        }
        Map<?, ?> map = OBJECT_MAPPER.convertValue(body, Map.class);
        return ProtoConnectResponse.newBuilder()
                .setConnId(stringValue(firstNonNull(map.get("connId"), map.get("connID"))))
                .setMessage(stringValue(firstNonNull(map.get("message"), map.get("msg"))))
                .build();
    }

    private static ProtoHeartbeatResponse toHeartbeatResponse(Object body) {
        return ProtoHeartbeatResponse.newBuilder()
                .setMessage(body == null ? "" : String.valueOf(body))
                .build();
    }

    private static ProtoChatSendAck toChatSendAck(Object body) {
        Map<?, ?> map = asMap(body);
        ProtoChatSendAck.Builder builder = ProtoChatSendAck.newBuilder();
        Object serverMsgId = firstNonNull(map.get("serverMsgID"), map.get("serverMsgId"));
        Object clientMsgId = firstNonNull(map.get("clientMsgID"), map.get("clientMsgId"));
        Object sendTime = map.get("sendTime");
        Object acceptedAt = map.get("acceptedAt");
        if (serverMsgId != null) {
            builder.setServerMsgId(String.valueOf(serverMsgId));
        }
        if (clientMsgId != null) {
            builder.setClientMsgId(String.valueOf(clientMsgId));
        }
        if (sendTime instanceof Number number) {
            builder.setSendTime(number.longValue());
        }
        if (acceptedAt instanceof Number number) {
            builder.setAcceptedAt(number.longValue());
        }
        builder.setAcceptedState(ProtoChatSendAcceptedState.CHAT_SEND_BROKER_ACCEPTED);
        return builder.build();
    }

    private static ProtoErrorResponse toErrorResponse(Object body) {
        Map<?, ?> map = asMap(body);
        ProtoErrorResponse.Builder builder = ProtoErrorResponse.newBuilder();
        Object code = map.get("code");
        if (code instanceof Number number) {
            builder.setCode(number.intValue());
        }
        Object message = map.get("message");
        if (message != null) {
            builder.setMessage(String.valueOf(message));
        }
        return builder.build();
    }

    private static ProtoChatReadNotify toChatReadNotify(Object body) {
        Map<?, ?> map = asMap(body);
        return ProtoChatReadNotify.newBuilder()
                .setConversationId(stringValue(map.get("conversationId")))
                .setReaderId(stringValue(map.get("readerId")))
                .setReadSeq(longValue(map.get("readSeq")))
                .setUpdatedAt(longValue(map.get("updatedAt")))
                .build();
    }

    private static ProtoChatRevokeNotify toChatRevokeNotify(Object body) {
        Map<?, ?> map = asMap(body);
        return ProtoChatRevokeNotify.newBuilder()
                .setConversationId(stringValue(map.get("conversationId")))
                .setServerMsgId(stringValue(map.get("serverMsgId")))
                .setOperatorUserId(stringValue(map.get("operatorUserId")))
                .setOperatorName(stringValue(map.get("operatorName")))
                .setTargetSenderId(stringValue(map.get("targetSenderId")))
                .setTargetSenderName(stringValue(map.get("targetSenderName")))
                .setRevokedAt(longValue(map.get("revokedAt")))
                .setMutationVersion(longValue(map.get("mutationVersion")))
                .build();
    }

    private static ProtoChatTypingNotify toChatTypingNotify(Object body) {
        Map<?, ?> map = asMap(body);
        return ProtoChatTypingNotify.newBuilder()
                .setConversationId(stringValue(map.get("conversationId")))
                .setSenderId(stringValue(map.get("senderId")))
                .setAction((int) longValue(map.get("action")))
                .setExpiresAt(longValue(map.get("expiresAt")))
                .build();
    }

    private static ProtoChatDeliveryNotify toChatDeliveryNotify(Object body) {
        Map<?, ?> map = asMap(body);
        return ProtoChatDeliveryNotify.newBuilder()
                .setConversationId(stringValue(map.get("conversationId")))
                .setRecipientId(stringValue(map.get("recipientId")))
                .setDeviceId(stringValue(map.get("deviceId")))
                .setDeliveredSeq(longValue(map.get("deliveredSeq")))
                .setUpdatedAt(longValue(map.get("updatedAt")))
                .build();
    }

    private static ProtoForceLogoutNotify toForceLogoutNotify(Object body) {
        Map<?, ?> map = asMap(body);
        return ProtoForceLogoutNotify.newBuilder()
                .setReason(stringValue(map.get("reason")))
                .setSessionId(stringValue(map.get("sessionId")))
                .setDeviceId(stringValue(map.get("deviceId")))
                .setOccurredAt(longValue(map.get("occurredAt")))
                .build();
    }

    private static ProtoServerGoawayNotify toServerGoawayNotify(Object body) {
        Map<?, ?> map = asMap(body);
        ProtoServerGoawayNotify.Builder builder = ProtoServerGoawayNotify.newBuilder()
                .setReason((int) longValue(map.get("reason")))
                .setReconnectDelayMinMs(longValue(map.get("reconnectDelayMinMs")))
                .setReconnectDelayMaxMs(longValue(map.get("reconnectDelayMaxMs")))
                .setDeadlineInMs(longValue(map.get("deadlineInMs")));
        Object hints = map.get("endpointHints");
        if (hints instanceof Collection<?> collection) {
            List<String> list = new ArrayList<>(collection.size());
            for (Object item : collection) {
                if (item != null) {
                    String text = String.valueOf(item).trim();
                    if (!text.isEmpty()) {
                        list.add(text);
                    }
                }
            }
            builder.addAllEndpointHints(list);
        }
        return builder.build();
    }

    private static Map<?, ?> asMap(Object body) {
        if (body instanceof Map<?, ?> map) {
            return map;
        }
        return OBJECT_MAPPER.convertValue(body, Map.class);
    }

    private static DispatchPayload toDispatchPayload(Object body) {
        if (body instanceof DispatchPayload payload) {
            return payload;
        }
        return OBJECT_MAPPER.convertValue(body, DispatchPayload.class);
    }

    public static ProtoAuthRequest parseAuthRequest(byte[] body) throws IOException {
        return ProtoAuthRequest.parseFrom(body);
    }

    public static Message parseMessage(byte[] body) throws IOException {
        return ProtoMessageMapper.fromProto(ProtoMessage.parseFrom(body));
    }

    private static Object firstNonNull(Object first, Object second) {
        return first != null ? first : second;
    }

    private static String stringValue(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static long longValue(Object value) {
        return value instanceof Number number ? number.longValue() : 0L;
    }
}
