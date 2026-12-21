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
import static org.mockito.Mockito.mock;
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
        MessageSendPipeline gatewayA = new MessageSendPipeline(
                publisher, inboxStore, null, () -> permissionService, null);
        MessageSendPipeline gatewayB = new MessageSendPipeline(
                publisher, inboxStore, null, () -> permissionService, null);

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
        MessageSendPipeline pipeline = new MessageSendPipeline(
                publisher, flakyInbox, null, () -> permissionService, null);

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

        MessageSendPipeline pipeline = new MessageSendPipeline(
                publisher, inboxStore, historyRepo, null, null);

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
