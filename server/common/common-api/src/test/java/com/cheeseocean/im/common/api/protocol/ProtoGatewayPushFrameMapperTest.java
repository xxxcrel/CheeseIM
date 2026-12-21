package com.cheeseocean.im.common.api.protocol;

import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageReq;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchPayload;
import com.cheeseocean.im.common.api.dto.dispatch.GatewayPushFrame;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.user.KickoffCommand;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.GatewayPushFrameType;
import com.cheeseocean.im.common.api.enums.GatewayPushStatus;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * 验证 {@link ProtoGatewayPushFrameMapper} 对单推、批推、控制通知与踢线帧的无损二进制往返编解码。
 *
 * @author xxxcrel
 */
class ProtoGatewayPushFrameMapperTest {

    @Test
    void shouldRoundTripBatchDeliveryWithChatMessageAndControlEnvelope() throws Exception {
        Message msg = new Message();
        msg.setClientMsgId("cli-1");
        msg.setServerMsgId("srv-1");
        msg.setSenderId("u1");
        msg.setReceiverId("u2");
        msg.setChatType(ChatType.PRIVATE);
        msg.setContentType(ContentType.TEXT);
        msg.setContent("hello-proto".getBytes(StandardCharsets.UTF_8));
        msg.setSeq(42L);
        msg.setSendTime(1_700_000_000_000L);
        msg.setGatewayRecvAtMs(1_700_000_000_100L);

        DispatchPayload chatPayload = new DispatchPayload();
        chatPayload.setDeliveryId("srv-1");
        chatPayload.setMsg(msg);
        DispatchMessageReq chatReq = new DispatchMessageReq();
        chatReq.setUserId("u2");
        chatReq.setConnectionIds(List.of("conn-a", "conn-b"));
        chatReq.setPayload(chatPayload);

        ServerEnvelope readNotify = ServerEnvelope.of(CommandType.CHAT_READ, "evt-read-1", Map.of(
                "conversationId", "s:u1:u2",
                "readerId", "u2",
                "readSeq", 42L,
                "updatedAt", 1_700_000_001_000L));
        DispatchPayload controlPayload = new DispatchPayload();
        controlPayload.setDeliveryId("evt-read-1");
        controlPayload.setEnvelope(readNotify);
        DispatchMessageReq controlReq = new DispatchMessageReq();
        controlReq.setUserId("u1");
        controlReq.setConnectionIds(List.of("conn-c"));
        controlReq.setPayload(controlPayload);

        GatewayPushFrame batchFrame = GatewayPushFrame.deliveryBatchRequest(
                99L, "shared-secret", List.of(chatReq, controlReq));
        byte[] encoded = ProtoGatewayPushFrameMapper.toBytes(batchFrame);
        GatewayPushFrame decoded = ProtoGatewayPushFrameMapper.parse(encoded);

        assertEquals(99L, decoded.getRequestId());
        assertEquals(GatewayPushFrameType.DELIVERY_BATCH_REQ.getCode(), decoded.getFrameType());
        assertEquals("shared-secret", decoded.getAuthToken());
        assertNotNull(decoded.getDeliveryBatch());
        assertEquals(2, decoded.getDeliveryBatch().size());

        DispatchMessageReq decodedChat = decoded.getDeliveryBatch().get(0);
        assertEquals("u2", decodedChat.getUserId());
        assertEquals(List.of("conn-a", "conn-b"), decodedChat.getConnectionIds());
        assertEquals("srv-1", decodedChat.getPayload().getDeliveryId());
        assertEquals(42L, decodedChat.getPayload().getMsg().getSeq());
        assertEquals(1_700_000_000_100L, decodedChat.getPayload().getMsg().getGatewayRecvAtMs());
        assertArrayEquals("hello-proto".getBytes(StandardCharsets.UTF_8),
                decodedChat.getPayload().getMsg().getContent());

        DispatchMessageReq decodedControl = decoded.getDeliveryBatch().get(1);
        assertEquals("u1", decodedControl.getUserId());
        assertEquals("evt-read-1", decodedControl.getPayload().getDeliveryId());
        assertEquals(CommandType.CHAT_READ, decodedControl.getPayload().getEnvelope().getCommand());
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) decodedControl.getPayload().getEnvelope().getBody();
        assertEquals("s:u1:u2", body.get("conversationId"));
        assertEquals(42L, body.get("readSeq"));
    }

    @Test
    void shouldRoundTripKickoffAndBatchResponse() throws Exception {
        KickoffCommand kickoff = new KickoffCommand();
        kickoff.setUserId("u9");
        kickoff.setSessionId("sess-9");
        kickoff.setDeviceId("ios-9");
        kickoff.setConnectionId("conn-9");
        kickoff.setLoginLeaseGeneration(17L);
        kickoff.setReason("new-login");

        GatewayPushFrame kickoffDecoded = ProtoGatewayPushFrameMapper.parse(
                ProtoGatewayPushFrameMapper.toBytes(GatewayPushFrame.kickoffRequest(7L, "tok", kickoff)));
        assertEquals(7L, kickoffDecoded.getRequestId());
        assertEquals(GatewayPushFrameType.KICKOFF_REQ.getCode(), kickoffDecoded.getFrameType());
        assertEquals(17L, kickoffDecoded.getKickoffCommand().getLoginLeaseGeneration());
        assertEquals("conn-9", kickoffDecoded.getKickoffCommand().getConnectionId());
        assertEquals("new-login", kickoffDecoded.getKickoffCommand().getReason());

        GatewayPushFrame batchResp = GatewayPushFrame.deliveryBatchResponse(88L, List.of(
                new GatewayPushFrame.BatchItemResult(GatewayPushStatus.DELIVERED, "OK"),
                new GatewayPushFrame.BatchItemResult(GatewayPushStatus.NO_CONN, "missing")));
        GatewayPushFrame batchRespDecoded = ProtoGatewayPushFrameMapper.parse(
                ProtoGatewayPushFrameMapper.toBytes(batchResp));
        assertEquals(88L, batchRespDecoded.getRequestId());
        assertEquals(GatewayPushFrameType.DELIVERY_BATCH_RESP.getCode(), batchRespDecoded.getFrameType());
        assertEquals(2, batchRespDecoded.getBatchResults().size());
        assertEquals(GatewayPushStatus.DELIVERED.getCode(), batchRespDecoded.getBatchResults().get(0).getStatusCode());
        assertEquals(GatewayPushStatus.NO_CONN.getCode(), batchRespDecoded.getBatchResults().get(1).getStatusCode());
    }
}
