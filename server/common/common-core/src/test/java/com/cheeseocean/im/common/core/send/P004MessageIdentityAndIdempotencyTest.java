package com.cheeseocean.im.common.core.send;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.MessageOptions;
import com.cheeseocean.im.common.api.dto.message.SendMessageReq;
import com.cheeseocean.im.common.api.dto.message.SendMessageResp;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.enums.ReceiveOption;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionResult;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionService;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.history.model.MessageIdMapping;
import com.cheeseocean.im.common.core.history.model.MessageSlot;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P0-04 反例测试：覆盖拆分网关无历史库确定性 {@code serverMsgId}、失败重试身份稳定、
 * 远期持久映射恢复、载荷篡改冲突及通知型私聊 canonical 会话映射恢复。
 *
 * @author xxxcrel
 */
class P004MessageIdentityAndIdempotencyTest {

    @Test
    void splitGatewayRetryShouldPreserveDeterministicServerMsgIdWithoutRedisInbox() {
        IngressMessagePublisher publisher = mock(IngressMessagePublisher.class);
        MessageSendPermissionService permissionService = allowAllPermissionService();

        MessageSendPipeline gatewayA = privateSendPipeline(publisher, null, permissionService);
        MessageSendPipeline gatewayB = privateSendPipeline(publisher, null, permissionService);

        SendMessageResp first = gatewayA.sendMessage(privateReq("u1", "u2", "cli-901", "hello"));
        assertTrue(first.isAccepted());
        assertNotNull(first.getServerMsgId());

        SendMessageResp retryOnAnotherNode = gatewayB.sendMessage(privateReq("u1", "u2", "cli-901", "hello"));
        assertTrue(retryOnAnotherNode.isAccepted());
        assertEquals(first.getServerMsgId(), retryOnAnotherNode.getServerMsgId(),
                "跨网关重试必须无需 Redis send-inbox 即可派生同一确定性 serverMsgId");
    }

    @Test
    void publishFailureRetryShouldRecoverSameDeterministicServerMsgId() {
        IngressMessagePublisher publisher = mock(IngressMessagePublisher.class);
        doThrow(new IllegalStateException("queue unavailable"))
                .doNothing()
                .when(publisher).publish(any(Message.class));
        MessageSendPermissionService permissionService = allowAllPermissionService();
        MessageSendPipeline pipeline = privateSendPipeline(publisher, null, permissionService);

        SendMessageReq req1 = privateReq("u1", "u2", "cli-ack-fail", "payload-1");
        assertThrows(IllegalStateException.class, () -> pipeline.sendMessage(req1));
        String firstAttemptServerMsgId = req1.getMsg().getServerMsgId();
        assertNotNull(firstAttemptServerMsgId);

        SendMessageResp retryResp = pipeline.sendMessage(privateReq("u1", "u2", "cli-ack-fail", "payload-1"));
        assertTrue(retryResp.isAccepted());
        assertEquals(firstAttemptServerMsgId, retryResp.getServerMsgId());
    }

    @Test
    void notificationFlaggedPrivateMessageShouldRecoverDurableMappingUnderCanonicalNotificationConversation() {
        IngressMessagePublisher publisher = mock(IngressMessagePublisher.class);
        MessageHistoryRepository historyRepo = mock(MessageHistoryRepository.class);

        MessageIdMapping stored = new MessageIdMapping();
        stored.setConversationId("n:u2");
        stored.setSenderId("u1");
        stored.setClientMsgId("cli-notify-1");
        stored.setServerMsgId("msg_persisted_notify_1");
        stored.setSeq(15L);
        stored.setSendTime(1_000_000L);

        MessageSlot slot = new MessageSlot();
        slot.setSeq(15L);
        slot.setSessionType(ChatType.PRIVATE.getCode());
        slot.setContentType(ContentType.SYSTEM_NOTIFY.getCode());
        slot.setReceiverId("u2");
        slot.setContent("sys notice".getBytes(StandardCharsets.UTF_8));

        when(historyRepo.findMappingByClientMessageId("n:u2", "u1", "cli-notify-1")).thenReturn(stored);
        when(historyRepo.findSlot("n:u2", 15L)).thenReturn(slot);

        MessageSendPipeline pipeline = privateSendPipeline(publisher, historyRepo, null);

        Message msg = new Message();
        msg.setSenderId("u1");
        msg.setReceiverId("u2");
        msg.setClientMsgId("cli-notify-1");
        msg.setChatType(ChatType.PRIVATE);
        msg.setContentType(ContentType.SYSTEM_NOTIFY);
        msg.setContent("sys notice".getBytes(StandardCharsets.UTF_8));
        SendMessageReq req = new SendMessageReq(msg);
        SendMessageResp resp = pipeline.sendMessage(req);
        assertTrue(resp.isAccepted());
        assertEquals("msg_persisted_notify_1", resp.getServerMsgId());
        assertEquals(1_000_000L, msg.getSendTime());
        verify(publisher, never()).publish(any(Message.class));

        // 同身份异内容在持久映射恢复时必须判冲突且清空 serverMsgId
        Message tampered = new Message();
        tampered.setSenderId("u1");
        tampered.setReceiverId("u2");
        tampered.setClientMsgId("cli-notify-1");
        tampered.setChatType(ChatType.PRIVATE);
        tampered.setContentType(ContentType.SYSTEM_NOTIFY);
        tampered.setContent("tampered notice".getBytes(StandardCharsets.UTF_8));
        SendMessageReq tamperedReq = new SendMessageReq(tampered);

        SendMessageResp conflictResp = pipeline.sendMessage(tamperedReq);
        assertFalse(conflictResp.isAccepted());
        assertEquals(ErrorCode.IDEMPOTENCY_CONFLICT.getCode(), conflictResp.getErrorCode());
        assertNull(tampered.getServerMsgId());
    }

    @Test
    void modifiedAttributesWithSameIdentityShouldRejectAsConflictInDurableMapping() {
        IngressMessagePublisher publisher = mock(IngressMessagePublisher.class);
        MessageHistoryRepository historyRepo = mock(MessageHistoryRepository.class);
        MessageSendPermissionService permissionService = allowAllPermissionService();
        MessageSendPipeline pipeline = privateSendPipeline(publisher, historyRepo, permissionService);

        SendMessageReq firstReq = privateReq("u1", "u2", "cli-attr-1", "hello");
        firstReq.getMsg().setAttributes(Map.of("tag", "v1"));
        SendMessageResp firstResp = pipeline.sendMessage(firstReq);
        assertTrue(firstResp.isAccepted());
        String originalFingerprint = firstReq.getMsg().getPayloadFingerprint();
        assertNotNull(originalFingerprint);

        // 持久映射带 payloadFingerprint 时改 attributes 必须触发冲突且清空 serverMsgId
        MessageIdMapping mappingWithFingerprint = new MessageIdMapping();
        mappingWithFingerprint.setConversationId("s:u1:u2");
        mappingWithFingerprint.setSenderId("u1");
        mappingWithFingerprint.setClientMsgId("cli-attr-1");
        mappingWithFingerprint.setServerMsgId(firstResp.getServerMsgId());
        mappingWithFingerprint.setSeq(10L);
        mappingWithFingerprint.setSendTime(1_000_000L);
        mappingWithFingerprint.setPayloadFingerprint(originalFingerprint);
        when(historyRepo.findMappingByClientMessageId("s:u1:u2", "u1", "cli-attr-1"))
                .thenReturn(mappingWithFingerprint);

        SendMessageReq durableFpTampered = privateReq("u1", "u2", "cli-attr-1", "hello");
        durableFpTampered.getMsg().setAttributes(Map.of("tag", "v2"));
        SendMessageResp durableFpConflict = pipeline.sendMessage(durableFpTampered);
        assertFalse(durableFpConflict.isAccepted());
        assertEquals(ErrorCode.IDEMPOTENCY_CONFLICT.getCode(), durableFpConflict.getErrorCode());
        assertNull(durableFpTampered.getMsg().getServerMsgId());

        // 持久映射无 payloadFingerprint 时回退 MessageSlot 也必须校验 attributes
        MessageIdMapping legacyMapping = new MessageIdMapping();
        legacyMapping.setConversationId("s:u1:u2");
        legacyMapping.setSenderId("u1");
        legacyMapping.setClientMsgId("cli-attr-1");
        legacyMapping.setServerMsgId(firstResp.getServerMsgId());
        legacyMapping.setSeq(10L);
        legacyMapping.setSendTime(1_000_000L);
        MessageSlot slot = new MessageSlot();
        slot.setSeq(10L);
        slot.setSessionType(ChatType.PRIVATE.getCode());
        slot.setContentType(ContentType.TEXT.getCode());
        slot.setReceiverId("u2");
        slot.setContent("hello".getBytes(StandardCharsets.UTF_8));
        slot.setAttributes(Map.of("tag", "v1"));
        when(historyRepo.findMappingByClientMessageId("s:u1:u2", "u1", "cli-attr-1"))
                .thenReturn(legacyMapping);
        when(historyRepo.findSlot("s:u1:u2", 10L)).thenReturn(slot);

        SendMessageReq legacyTampered = privateReq("u1", "u2", "cli-attr-1", "hello");
        legacyTampered.getMsg().setAttributes(Map.of("tag", "v2"));
        SendMessageResp legacyConflict = pipeline.sendMessage(legacyTampered);
        assertFalse(legacyConflict.isAccepted());
        assertEquals(ErrorCode.IDEMPOTENCY_CONFLICT.getCode(), legacyConflict.getErrorCode());
        assertNull(legacyTampered.getMsg().getServerMsgId());
    }

    @Test
    void dynamicDndRewriteShouldPreserveOriginalStaticPayloadFingerprintAcrossDurableRecovery() {
        IngressMessagePublisher publisher = mock(IngressMessagePublisher.class);
        MessageHistoryRepository historyRepo = mock(MessageHistoryRepository.class);
        MessageSendPermissionService dndPermission = mock(MessageSendPermissionService.class);
        MessageSendPermissionResult dndResult = new MessageSendPermissionResult();
        dndResult.setBlockedByReceiver(false);
        dndResult.setGlobalReceiveOption(ReceiveOption.DO_NOT_DISTURB.getCode());
        dndResult.setConversationReceiveOption(ReceiveOption.RECEIVE.getCode());
        when(dndPermission.check(any())).thenReturn(dndResult);

        MessageSendPipeline pipeline = privateSendPipeline(publisher, historyRepo, dndPermission);

        SendMessageReq firstReq = privateReq("u1", "u2", "cli-dnd-1", "hello");
        firstReq.getMsg().setPayloadFingerprint("spoofed-client-fingerprint");
        firstReq.getMsg().setMembershipVersion(999L);
        firstReq.getMsg().setSendTime(42L);
        firstReq.getMsg().setCreateTime(43L);
        SendMessageResp firstResp = pipeline.sendMessage(firstReq);
        assertTrue(firstResp.isAccepted());
        assertFalse(firstReq.getMsg().getOptions().getNeedOfflinePush());
        assertEquals(0L, firstReq.getMsg().getMembershipVersion());
        assertTrue(firstReq.getMsg().getSendTime() > 42L);
        assertEquals(firstReq.getMsg().getSendTime(), firstReq.getMsg().getCreateTime());

        Message expectedStaticMsg = privateReq("u1", "u2", "cli-dnd-1", "hello").getMsg();
        MessageOptionPolicy.fillDefaultOptions(expectedStaticMsg);
        String expectedStaticFingerprint = MessageSendFingerprint.payload(expectedStaticMsg);
        assertEquals(expectedStaticFingerprint, firstReq.getMsg().getPayloadFingerprint());
        assertEquals("s:u1:u2", firstReq.getMsg().getConversationId());

        // 同静态载荷重试命中持久映射后，直接复用既有 serverMsgId 与 sendTime，不再重复发布队列
        MessageIdMapping mapping = new MessageIdMapping();
        mapping.setConversationId("s:u1:u2");
        mapping.setSenderId("u1");
        mapping.setClientMsgId("cli-dnd-1");
        mapping.setServerMsgId(firstResp.getServerMsgId());
        mapping.setSeq(21L);
        mapping.setSendTime(2_000_000L);
        mapping.setPayloadFingerprint(firstReq.getMsg().getPayloadFingerprint());
        when(historyRepo.findMappingByClientMessageId("s:u1:u2", "u1", "cli-dnd-1"))
                .thenReturn(mapping);

        SendMessageReq retryReq = privateReq("u1", "u2", "cli-dnd-1", "hello");
        SendMessageResp retryResp = pipeline.sendMessage(retryReq);
        assertTrue(retryResp.isAccepted());
        assertEquals(firstResp.getServerMsgId(), retryResp.getServerMsgId());
        assertEquals(2_000_000L, retryReq.getMsg().getSendTime());
        assertEquals(2_000_000L, retryReq.getMsg().getCreateTime());
        verify(publisher, times(1)).publish(any(Message.class));
    }

    @Test
    void missingRoutingOrIdentityShouldRejectWithInvalidParamWithoutPublishing() {
        IngressMessagePublisher publisher = mock(IngressMessagePublisher.class);
        MessageSendPipeline pipeline = privateSendPipeline(publisher, null, null);

        Message missingReceiver = new Message();
        missingReceiver.setSenderId("u1");
        missingReceiver.setClientMsgId("cli-bad-1");
        missingReceiver.setChatType(ChatType.PRIVATE);
        missingReceiver.setContentType(ContentType.TEXT);
        SendMessageResp missingReceiverResp = pipeline.sendMessage(new SendMessageReq(missingReceiver));
        assertFalse(missingReceiverResp.isAccepted());
        assertEquals(ErrorCode.INVALID_PARAM.getCode(), missingReceiverResp.getErrorCode());

        Message missingGroup = new Message();
        missingGroup.setSenderId("u1");
        missingGroup.setClientMsgId("cli-bad-2");
        missingGroup.setChatType(ChatType.GROUP);
        missingGroup.setContentType(ContentType.TEXT);
        SendMessageResp missingGroupResp = pipeline.sendMessage(new SendMessageReq(missingGroup));
        assertFalse(missingGroupResp.isAccepted());
        assertEquals(ErrorCode.INVALID_PARAM.getCode(), missingGroupResp.getErrorCode());

        Message missingChatType = new Message();
        missingChatType.setSenderId("u1");
        missingChatType.setReceiverId("u2");
        missingChatType.setClientMsgId("cli-bad-3");
        missingChatType.setContentType(ContentType.TEXT);
        SendMessageResp missingChatTypeResp = pipeline.sendMessage(new SendMessageReq(missingChatType));
        assertFalse(missingChatTypeResp.isAccepted());
        assertEquals(ErrorCode.INVALID_PARAM.getCode(), missingChatTypeResp.getErrorCode());

        verify(publisher, never()).publish(any(Message.class));
    }

    @Test
    void durableRecoveryFactoryShouldRequireMessageHistoryRepository() {
        IngressMessagePublisher publisher = mock(IngressMessagePublisher.class);

        assertThrows(NullPointerException.class, () -> MessageSendPipeline.forDurableRecovery(
                publisher, null, null, null, null, null));
        assertNotNull(MessageSendPipeline.forGateway(
                publisher, null, null, null, null));
    }

    @Test
    void asyncSendShouldPopulateAuthoritativeFieldsBeforeBrokerAckAndCompleteOnCompletionExecutor() {
        IngressMessagePublisher publisher = mock(IngressMessagePublisher.class);
        MessageSendPermissionService permission = allowAllPermissionService();
        MessageSendPipeline pipeline = privateSendPipeline(publisher, null, permission);

        ExecutorService completionPool = Executors.newSingleThreadExecutor(r -> new Thread(r, "card07-completion"));
        try {
            // 1. 延迟 Future：服务端权威字段在 publish 前已就位，broker ACK 回调切到 completionExecutor
            CompletableFuture<Void> delayedAck = new CompletableFuture<>();
            when(publisher.publishAsync(any(Message.class))).thenReturn(delayedAck);
            SendMessageReq inFlightReq = privateReq("u1", "u2", "cli-async-thread", "hello");
            AtomicReference<String> callbackThread = new AtomicReference<>();
            CompletableFuture<SendMessageResp> future = pipeline.sendMessageAsync(inFlightReq, completionPool)
                    .whenComplete((resp, err) -> callbackThread.set(Thread.currentThread().getName()));
            assertFalse(future.isDone());
            assertNotNull(inFlightReq.getMsg().getServerMsgId());
            assertNotNull(inFlightReq.getMsg().getPayloadFingerprint());
            assertEquals("s:u1:u2", inFlightReq.getMsg().getConversationId());
            assertEquals(0L, inFlightReq.getMsg().getMembershipVersion());
            assertTrue(inFlightReq.getMsg().getSendTime() > 0L);

            delayedAck.complete(null);
            SendMessageResp completed = future.join();
            assertTrue(completed.isAccepted());
            assertEquals(inFlightReq.getMsg().getServerMsgId(), completed.getServerMsgId());
            assertEquals("card07-completion", callbackThread.get());

            // 2. 异步发布失败应透传原始异常
            when(publisher.publishAsync(any(Message.class)))
                    .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("broker rejected")));
            CompletionException ex = assertThrows(CompletionException.class,
                    () -> pipeline.sendMessageAsync(privateReq("u1", "u2", "cli-async-fail", "hello"), completionPool).join());
            assertEquals("broker rejected", ex.getCause().getMessage());

            // 3. gateway 与 durableRecovery 对等效首次发送产出一致业务决策与确定性 serverMsgId
            MessageHistoryRepository emptyHistory = mock(MessageHistoryRepository.class);
            MessageSendPipeline gateway = privateSendPipeline(publisher, null, permission);
            MessageSendPipeline durable = privateSendPipeline(publisher, emptyHistory, permission);
            SendMessageResp gwResp = gateway.sendMessage(privateReq("u1", "u2", "cli-equiv-1", "same"));
            SendMessageResp drResp = durable.sendMessage(privateReq("u1", "u2", "cli-equiv-1", "same"));
            assertEquals(gwResp.isAccepted(), drResp.isAccepted());
            assertEquals(gwResp.getServerMsgId(), drResp.getServerMsgId());
        } finally {
            completionPool.shutdownNow();
        }
    }

    private static MessageSendPipeline privateSendPipeline(
            IngressMessagePublisher publisher,
            MessageHistoryRepository history,
            MessageSendPermissionService permission) {
        if (history == null) {
            return MessageSendPipeline.forGateway(
                    publisher, permission == null ? null : () -> permission, null, null, null);
        }
        return MessageSendPipeline.forDurableRecovery(
                publisher, history, permission == null ? null : () -> permission, null, null, null);
    }

    private static SendMessageReq privateReq(String senderId, String receiverId, String clientMsgId, String text) {
        Message msg = new Message();
        msg.setSenderId(senderId);
        msg.setReceiverId(receiverId);
        msg.setClientMsgId(clientMsgId);
        msg.setChatType(ChatType.PRIVATE);
        msg.setContentType(ContentType.TEXT);
        msg.setContent(text.getBytes(StandardCharsets.UTF_8));
        MessageOptions options = new MessageOptions();
        options.setNeedHistory(true);
        options.setNeedOnlinePush(true);
        options.setNeedOfflinePush(true);
        msg.setOptions(options);
        return new SendMessageReq(msg);
    }

    private static MessageSendPermissionService allowAllPermissionService() {
        MessageSendPermissionService service = mock(MessageSendPermissionService.class);
        MessageSendPermissionResult result = new MessageSendPermissionResult();
        result.setBlockedByReceiver(false);
        result.setGlobalReceiveOption(ReceiveOption.RECEIVE.getCode());
        result.setConversationReceiveOption(ReceiveOption.RECEIVE.getCode());
        when(service.check(any())).thenReturn(result);
        return service;
    }
}
