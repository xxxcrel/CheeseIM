package com.cheeseocean.im.common.core.send;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.protocol.ProtoMessageMapper;
import com.cheeseocean.im.common.api.protocol.proto.ProtoMessage;
import com.cheeseocean.im.common.core.history.model.MessageSlot;
import com.google.protobuf.CodedOutputStream;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;

/**
 * 消息发送 inbox 的稳定指纹生成器。
 *
 * <p>服务端生成字段不参与指纹；protobuf map 使用确定性序列化，保证客户端重试时字段顺序变化
 * 不会被误判为不同载荷。</p>
 *
 * @author xxxcrel
 */
public final class MessageSendFingerprint {

    private MessageSendFingerprint() {
    }

    public static String payload(Message message) {
        ProtoMessage canonical = ProtoMessageMapper.toProto(message).toBuilder()
                .clearServerMsgId()
                .clearSendTime()
                .clearCreateTime()
                .clearStatus()
                .clearSeq()
                .build();
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(canonical.getSerializedSize());
            CodedOutputStream output = CodedOutputStream.newInstance(bytes);
            output.useDeterministicSerialization();
            canonical.writeTo(output);
            output.flush();
            return sha256(bytes.toByteArray());
        } catch (IOException exception) {
            throw new IllegalStateException("Failed to serialize message fingerprint", exception);
        }
    }

    public static String identity(String senderId, String conversationId, String clientMsgId) {
        MessageDigest digest = sha256Digest();
        updatePart(digest, senderId);
        updatePart(digest, conversationId);
        updatePart(digest, clientMsgId);
        return HexFormat.of().formatHex(digest.digest());
    }

    /**
     * 基于规范业务唯一身份 {@code (senderId, canonicalConversationId, clientMsgId)} 确定性派生稳定服务端消息 ID。
     *
     * <p>跨网关节点、缓存过期或 Redis 切主后，同一业务发送请求无需额外同步 RPC 即可复原相同
     * {@code serverMsgId}，配合下游历史映射与正文比对保证单身份、单序号、单可见消息。</p>
     */
    public static String deterministicServerMsgId(
            String senderId,
            String canonicalConversationId,
            String clientMsgId) {
        return "msg_" + identity(senderId, canonicalConversationId, clientMsgId);
    }

    /**
     * 校验重放消息的规范业务载荷是否与已持久化历史槽位一致，忽略网关时间戳与动态推送策略差异。
     */
    public static boolean matchesPersistedPayload(Message incoming, MessageSlot persisted) {
        if (incoming == null || persisted == null) {
            return false;
        }
        Integer incomingChatType = incoming.getChatType() == null ? null : incoming.getChatType().getCode();
        Integer incomingContentType = incoming.getContentType() == null ? null : incoming.getContentType().getCode();
        if (!Objects.equals(incomingChatType, persisted.getSessionType())
                || !Objects.equals(incomingContentType, persisted.getContentType())
                || !Objects.equals(normalizeBlank(incoming.getReceiverId()), normalizeBlank(persisted.getReceiverId()))
                || !Objects.equals(normalizeBlank(incoming.getGroupId()), normalizeBlank(persisted.getGroupId()))) {
            return false;
        }
        byte[] persistedContent = toBytes(persisted.getContent());
        byte[] incomingContent = incoming.getContent() == null ? new byte[0] : incoming.getContent();
        return Arrays.equals(incomingContent, persistedContent);
    }

    private static byte[] toBytes(Object value) {
        if (value == null) {
            return new byte[0];
        }
        if (value instanceof byte[] bytes) {
            return bytes;
        }
        if (value instanceof String text) {
            return text.getBytes(StandardCharsets.UTF_8);
        }
        return new byte[0];
    }

    private static String normalizeBlank(String value) {
        return value == null || value.isBlank() ? "" : value;
    }

    private static String sha256(byte[] value) {
        return HexFormat.of().formatHex(sha256Digest().digest(value));
    }

    private static MessageDigest sha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    private static void updatePart(MessageDigest digest, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
        digest.update(bytes);
    }
}
