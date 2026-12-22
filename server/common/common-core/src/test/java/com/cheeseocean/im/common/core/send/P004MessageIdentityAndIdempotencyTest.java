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
import com.cheeseocean.im.common.core.store.idempotency.message.MessageSendInboxStore;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P0-04 反例测试：覆盖拆分网关无历史库且发送收件箱过期/丢键、Broker ACK 后受理标记失败、
 * 双网关同身份竞争及通知型私聊 canonical 会话持久映射恢复。
 *
 * @author xxxcrel
 */
class P004MessageIdentityAndIdempotencyTest {

    @Test
    void splitGatewayRetryAfterSendInboxExpiryShouldPreserveDeterministicServerMsgId() {
        InMemorySendInboxStore inboxStore = new InMemorySendInboxStore();
        IngressMessagePublisher publisher = mock(IngressMessagePublisher.class);
        MessageSendPermissionService permissionService = allowAllPermissionService();

        // 拆分部署网关不装配 MessageHistoryRepository
        MessageSendPipeline gatewayA = privateSendPipeline(publisher, inboxStore, null, permissionService);
        MessageSendPipeline gatewayB = privateSendPipeline(publisher, inboxStore, null, permissionService);

        SendMessageResp first = gatewayA.sendMessage(privateReq("u1", "u2", "cli-901", "hello"));
        assertTrue(first.isAccepted());
        assertNotNull(first.getServerMsgId());

        // 模拟 901 秒后 Redis send-inbox 过期或切主丢键
        inboxStore.clearAll();

        SendMessageResp retryAfterExpiry = gatewayB.sendMessage(privateReq("u1", "u2", "cli-901", "hello"));
        assertTrue(retryAfterExpiry.isAccepted());
        assertEquals(first.getServerMsgId(), retryAfterExpiry.getServerMsgId(),
                "拆分网关在 send-inbox 过期/丢键后重试必须复用同一稳定 serverMsgId");
    }

    @Test
    void brokerAckFollowedByMarkAcceptedFailureAndKeyLossShouldRecoverSameServerMsgId() {
        InMemorySendInboxStore inboxStore = new InMemorySendInboxStore();
        AtomicBoolean failMarkAccepted = new AtomicBoolean(true);
        MessageSendInboxStore flakyInbox = new MessageSendInboxStore() {
            @Override
            public Claim claim(String key, String payloadFingerprint, String proposedServerMsgId,
                               String ownerToken, long nowMillis) {
                return inboxStore.claim(key, payloadFingerprint, proposedServerMsgId, ownerToken, nowMillis);
            }

            @Override
            public boolean bindEffectiveOfflinePush(String key, String ownerToken, boolean needOfflinePush) {
                return inboxStore.bindEffectiveOfflinePush(key, ownerToken, needOfflinePush);
            }

            @Override
            public Acceptance markAccepted(String key, String payloadFingerprint, String serverMsgId, long acceptedAt) {
                if (failMarkAccepted.compareAndSet(true, false)) {
                    // 模拟 broker ACK 后 Redis 切主/丢键导致 markAccepted 失败
                    inboxStore.clearAll();
                    throw new IllegalStateException("redis failover during markAccepted");
                }
                return inboxStore.markAccepted(key, payloadFingerprint, serverMsgId, acceptedAt);
            }

            @Override
            public void release(String key, String ownerToken) {
                inboxStore.release(key, ownerToken);
            }
        };

        IngressMessagePublisher publisher = mock(IngressMessagePublisher.class);
        MessageSendPermissionService permissionService = allowAllPermissionService();
        MessageSendPipeline pipeline = privateSendPipeline(publisher, flakyInbox, null, permissionService);

        SendMessageReq req1 = privateReq("u1", "u2", "cli-ack-fail", "payload-1");
        assertThrows(IllegalStateException.class, () -> pipeline.sendMessage(req1));
        String firstAttemptServerMsgId = req1.getMsg().getServerMsgId();
        assertNotNull(firstAttemptServerMsgId);

        // 客户端重试，必须恢复与首次发布到 broker 相同的 serverMsgId
        SendMessageResp retryResp = pipeline.sendMessage(privateReq("u1", "u2", "cli-ack-fail", "payload-1"));
        assertTrue(retryResp.isAccepted());
        assertEquals(firstAttemptServerMsgId, retryResp.getServerMsgId());
    }

    @Test
    void notificationFlaggedPrivateMessageShouldRecoverDurableMappingUnderCanonicalNotificationConversation() {
        InMemorySendInboxStore inboxStore = new InMemorySendInboxStore();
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

        MessageSendPipeline pipeline = privateSendPipeline(publisher, inboxStore, historyRepo, null);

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

        // 同身份异内容在持久映射恢复时必须判冲突
        inboxStore.clearAll();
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
    }

    @Test
    void modifiedAttributesWithSameIdentityShouldRejectAsConflictInInboxAndDurableMapping() {
        InMemorySendInboxStore inboxStore = new InMemorySendInboxStore();
        IngressMessagePublisher publisher = mock(IngressMessagePublisher.class);
        MessageHistoryRepository historyRepo = mock(MessageHistoryRepository.class);
        MessageSendPermissionService permissionService = allowAllPermissionService();
        MessageSendPipeline pipeline = privateSendPipeline(publisher, inboxStore, historyRepo, permissionService);

        SendMessageReq firstReq = privateReq("u1", "u2", "cli-attr-1", "hello");
        firstReq.getMsg().setAttributes(Map.of("tag", "v1"));
        SendMessageResp firstResp = pipeline.sendMessage(firstReq);
        assertTrue(firstResp.isAccepted());
        String originalFingerprint = firstReq.getMsg().getPayloadFingerprint();
        assertNotNull(originalFingerprint);

        // send-inbox 命中时改 attributes 必须触发冲突
        SendMessageReq inboxTampered = privateReq("u1", "u2", "cli-attr-1", "hello");
        inboxTampered.getMsg().setAttributes(Map.of("tag", "v2"));
        SendMessageResp inboxConflict = pipeline.sendMessage(inboxTampered);
        assertFalse(inboxConflict.isAccepted());
        assertEquals(ErrorCode.IDEMPOTENCY_CONFLICT.getCode(), inboxConflict.getErrorCode());

        // send-inbox 过期后，持久映射带 payloadFingerprint 时改 attributes 必须触发冲突
        inboxStore.clearAll();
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

        // 持久映射无 payloadFingerprint 时回退 MessageSlot 也必须校验 attributes
        inboxStore.clearAll();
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
    }

    @Test
    void dynamicDndRewriteShouldPreserveOriginalStaticPayloadFingerprintAcrossRetry() {
        InMemorySendInboxStore inboxStore = new InMemorySendInboxStore();
        IngressMessagePublisher publisher = mock(IngressMessagePublisher.class);
        MessageHistoryRepository historyRepo = mock(MessageHistoryRepository.class);
        MessageSendPermissionService dndPermission = mock(MessageSendPermissionService.class);
        MessageSendPermissionResult dndResult = new MessageSendPermissionResult();
        dndResult.setBlockedByReceiver(false);
        dndResult.setGlobalReceiveOption(ReceiveOption.DO_NOT_DISTURB.getCode());
        dndResult.setConversationReceiveOption(ReceiveOption.RECEIVE.getCode());
        when(dndPermission.check(any())).thenReturn(dndResult);

        MessageSendPipeline pipeline = privateSendPipeline(publisher, inboxStore, historyRepo, dndPermission);

        SendMessageReq firstReq = privateReq("u1", "u2", "cli-dnd-1", "hello");
        firstReq.getMsg().setPayloadFingerprint("spoofed-client-fingerprint");
        firstReq.getMsg().setMembershipVersion(999L);
        SendMessageResp firstResp = pipeline.sendMessage(firstReq);
        assertTrue(firstResp.isAccepted());
        assertFalse(firstReq.getMsg().getOptions().getNeedOfflinePush());
        assertEquals(0L, firstReq.getMsg().getMembershipVersion());

        Message expectedStaticMsg = privateReq("u1", "u2", "cli-dnd-1", "hello").getMsg();
        MessageOptionPolicy.fillDefaultOptions(expectedStaticMsg);
        String expectedStaticFingerprint = MessageSendFingerprint.payload(expectedStaticMsg);
        assertEquals(expectedStaticFingerprint, firstReq.getMsg().getPayloadFingerprint());
        assertEquals("s:u1:u2", firstReq.getMsg().getConversationId());

        // send-inbox 过期后同静态载荷重试（含服务端 DND 覆盖前原始选项）应成功恢复而不冲突
        inboxStore.clearAll();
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
    }

    @Test
    void missingRoutingOrIdentityShouldRejectWithInvalidParamBeforeClaim() {
        MessageSendInboxStore inboxStore = mock(MessageSendInboxStore.class);
        IngressMessagePublisher publisher = mock(IngressMessagePublisher.class);
        MessageSendPipeline pipeline = privateSendPipeline(publisher, inboxStore, null, null);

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

        verify(inboxStore, never()).claim(anyString(), anyString(), anyString(), anyString(), anyLong());
        verify(inboxStore, never()).claim(anyString(), anyString(), anyString(), anyString(), anyLong(), any());
    }

    private static MessageSendPipeline privateSendPipeline(
            IngressMessagePublisher publisher,
            MessageSendInboxStore inbox,
            MessageHistoryRepository history,
            MessageSendPermissionService permission) {
        return new MessageSendPipeline(publisher, inbox, history,
                permission == null ? null : () -> permission, null, null, null);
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

    private static final class InMemorySendInboxStore implements MessageSendInboxStore {
        private final Map<String, Entry> store = new HashMap<>();

        void clearAll() {
            store.clear();
        }

        @Override
        public Claim claim(String key, String payloadFingerprint, String proposedServerMsgId,
                           String ownerToken, long nowMillis) {
            Entry entry = store.get(key);
            if (entry == null) {
                entry = new Entry(payloadFingerprint, proposedServerMsgId, ownerToken, nowMillis);
                store.put(key, entry);
                return new Claim(ClaimStatus.ACQUIRED, entry.serverMsgId, entry.createdAt, 0L, null);
            }
            if (!entry.fingerprint.equals(payloadFingerprint)) {
                return new Claim(ClaimStatus.CONFLICT, entry.serverMsgId, entry.createdAt, entry.acceptedAt, entry.offlinePush);
            }
            if (entry.accepted) {
                return new Claim(ClaimStatus.ACCEPTED, entry.serverMsgId, entry.createdAt, entry.acceptedAt, entry.offlinePush);
            }
            if (entry.owner == null) {
                entry.owner = ownerToken;
                return new Claim(ClaimStatus.ACQUIRED, entry.serverMsgId, entry.createdAt, 0L, entry.offlinePush);
            }
            return new Claim(ClaimStatus.IN_PROGRESS, entry.serverMsgId, entry.createdAt, 0L, entry.offlinePush);
        }

        @Override
        public boolean bindEffectiveOfflinePush(String key, String ownerToken, boolean needOfflinePush) {
            Entry entry = store.get(key);
            if (entry == null) {
                throw new IllegalStateException("missing entry");
            }
            if (entry.offlinePush == null) {
                entry.offlinePush = needOfflinePush;
            }
            return entry.offlinePush;
        }

        @Override
        public Acceptance markAccepted(String key, String payloadFingerprint, String serverMsgId, long acceptedAt) {
            Entry entry = store.get(key);
            if (entry == null || !entry.fingerprint.equals(payloadFingerprint) || !entry.serverMsgId.equals(serverMsgId)) {
                throw new IllegalStateException("missing or mismatched entry");
            }
            boolean first = !entry.accepted;
            if (first) {
                entry.accepted = true;
                entry.acceptedAt = acceptedAt;
                entry.owner = null;
            }
            return new Acceptance(entry.acceptedAt, first);
        }

        @Override
        public void release(String key, String ownerToken) {
            Entry entry = store.get(key);
            if (entry != null && ownerToken.equals(entry.owner)) {
                entry.owner = null;
            }
        }

        private static final class Entry {
            final String fingerprint;
            final String serverMsgId;
            final long createdAt;
            String owner;
            boolean accepted;
            long acceptedAt;
            Boolean offlinePush;

            Entry(String fingerprint, String serverMsgId, String owner, long createdAt) {
                this.fingerprint = fingerprint;
                this.serverMsgId = serverMsgId;
                this.owner = owner;
                this.createdAt = createdAt;
            }
        }
    }
}
