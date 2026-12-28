package com.cheeseocean.im.common.api.protocol;

import com.cheeseocean.im.common.api.business.domain.ConversationControlEvent;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchPayload;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.ControlEventTypeEnum;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.enums.GroupSendPermissionCode;
import com.cheeseocean.im.common.api.protocol.proto.ProtoServerEnvelope;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 群消息入站后拒绝通知协议契约测试。
 *
 * @author xxxcrel
 */
class MessageSendRejectedProtocolTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void enumCodesShouldMatchFrozenContract() {
        assertEquals(7004, ContentType.MESSAGE_SEND_REJECTED.getCode());
        assertEquals(ContentType.MESSAGE_SEND_REJECTED, ContentType.fromCode(7004));

        assertEquals(7, ControlEventTypeEnum.MESSAGE_SEND_REJECTED.getCode());
        assertEquals(ControlEventTypeEnum.MESSAGE_SEND_REJECTED, ControlEventTypeEnum.fromCode(7));
        assertThrows(IllegalArgumentException.class, () -> ControlEventTypeEnum.fromCode(6));
    }

    @Test
    void permissionErrorCodeMappingShouldCoverAllCases() {
        assertEquals(ErrorCode.GROUP_NOT_FOUND,
                MessageSendRejectedProtocol.mapErrorCode(GroupSendPermissionCode.GROUP_NOT_FOUND));
        assertEquals(ErrorCode.GROUP_UNAVAILABLE,
                MessageSendRejectedProtocol.mapErrorCode(GroupSendPermissionCode.GROUP_DISBANDED));
        assertEquals(ErrorCode.GROUP_UNAVAILABLE,
                MessageSendRejectedProtocol.mapErrorCode(GroupSendPermissionCode.GROUP_BANNED));
        assertEquals(ErrorCode.GROUP_NOT_MEMBER,
                MessageSendRejectedProtocol.mapErrorCode(GroupSendPermissionCode.NOT_MEMBER));
        assertEquals(ErrorCode.GROUP_MEMBER_MUTED,
                MessageSendRejectedProtocol.mapErrorCode(GroupSendPermissionCode.MEMBER_MUTED));
        assertEquals(ErrorCode.INVALID_PARAM,
                MessageSendRejectedProtocol.mapErrorCode(GroupSendPermissionCode.INVALID_REQUEST));
        assertEquals(ErrorCode.GROUP_PERMISSION_DENIED,
                MessageSendRejectedProtocol.mapErrorCode(GroupSendPermissionCode.ALLOWED));
        assertEquals(ErrorCode.GROUP_PERMISSION_DENIED,
                MessageSendRejectedProtocol.mapErrorCode(null));
    }

    @Test
    void controlEventToEnvelopeShouldMatchWireFormatAndProtoRoundTrip() throws Exception {
        long rejectedAt = 1735368000000L;
        String eventId = MessageSendRejectedProtocol.eventId("srv-42");
        assertEquals("send-rejected:srv-42", eventId);

        Map<String, Object> payloadMap = MessageSendRejectedProtocol.buildPayloadMap(
                "g:crew", "srv-42", "cli-42", "u1",
                GroupSendPermissionCode.NOT_MEMBER, null, rejectedAt);
        String payloadJson = objectMapper.writeValueAsString(payloadMap);

        ConversationControlEvent event = new ConversationControlEvent();
        event.setEventId(eventId);
        event.setConversationId("g:crew");
        event.setType(ControlEventTypeEnum.MESSAGE_SEND_REJECTED);
        event.setTargetUserIds(List.of("u1"));
        event.setPayload(payloadJson);
        event.setCreatedAt(rejectedAt);

        ServerEnvelope envelope = MessageSendRejectedProtocol.toEnvelope(event, objectMapper);
        assertEquals(CommandType.CHAT_RECV, envelope.getCommand());
        assertEquals(eventId, envelope.getRequestId());

        DispatchPayload dispatchPayload = assertInstanceOf(DispatchPayload.class, envelope.getBody());
        assertEquals(eventId, dispatchPayload.getDeliveryId());
        Message msg = dispatchPayload.getMsg();
        assertEquals(eventId, msg.getServerMsgId());
        assertEquals("cli-42", msg.getClientMsgId());
        assertEquals("u1", msg.getSenderId());
        assertEquals(ChatType.GROUP, msg.getChatType());
        assertEquals("crew", msg.getGroupId());
        assertEquals(ContentType.MESSAGE_SEND_REJECTED, msg.getContentType());
        assertEquals(payloadJson, new String(msg.getContent(), StandardCharsets.UTF_8));
        assertEquals(rejectedAt, msg.getSendTime());
        assertEquals(rejectedAt, msg.getCreateTime());
        assertFalse(msg.getOptions().getNeedHistory());
        assertFalse(msg.getOptions().getNeedUnreadCount());
        assertTrue(msg.getOptions().getNeedOnlinePush());
        assertFalse(msg.getOptions().getNeedOfflinePush());
        assertTrue(msg.getOptions().getNotification());

        ProtoServerEnvelope proto = ProtoEnvelopeMapper.toProto(envelope);
        ServerEnvelope decoded = ProtoEnvelopeMapper.fromProto(proto);
        assertEquals(CommandType.CHAT_RECV, decoded.getCommand());
        assertEquals(eventId, decoded.getRequestId());
        Message decodedMsg = assertInstanceOf(DispatchPayload.class, decoded.getBody()).getMsg();
        assertEquals(ContentType.MESSAGE_SEND_REJECTED, decodedMsg.getContentType());
        assertEquals("crew", decodedMsg.getGroupId());
        assertEquals("cli-42", decodedMsg.getClientMsgId());
        assertEquals(payloadJson, new String(decodedMsg.getContent(), StandardCharsets.UTF_8));
    }
}
