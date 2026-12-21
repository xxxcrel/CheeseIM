package com.cheeseocean.im.common.core.send;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.protocol.ProtoMessageMapper;
import com.cheeseocean.im.common.api.protocol.proto.ProtoMessage;
import com.cheeseocean.im.common.core.history.model.MessageIdMapping;
import com.cheeseocean.im.common.core.history.model.MessageSlot;
import com.google.protobuf.CodedOutputStream;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Collections;
import java.util.HexFormat;
import java.util.Map;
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

    /**
     * 计算规范业务载荷 SHA-256 指纹；仅涵盖业务正文、附件引用、静态选项与属性，排除服务端派生字段及动态推送策略改写。
     */
    public static String payload(Message message) {
        ProtoMessage.Builder builder = ProtoMessageMapper.toProto(message).toBuilder()
                .clearServerMsgId()
                .clearSendTime()
                .clearCreateTime()
                .clearStatus()
                .clearSeq();
        if (builder.hasOptions()) {
            // 动态权限/免打扰策略会改写 needOfflinePush，排除该运行时投递位以保证重放与死信恢复指纹一致。
            builder.setOptions(builder.getOptions().toBuilder().clearNeedOfflinePush().build());
        }
        ProtoMessage canonical = builder.build();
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

    /**
     * 优先复用消息携带的原始业务指纹，缺失时回退按当前规范载荷重新计算。
     */
    public static String resolvePayloadFingerprint(Message message) {
        if (message != null && message.getPayloadFingerprint() != null && !message.getPayloadFingerprint().isBlank()) {
            return message.getPayloadFingerprint();
        }
        return payload(message);
    }

    /**
     * 计算 {@code serverMsgId} 的 SHA-256 十六进制摘要，用于入站去重键构造。
     */
    public static String serverMessageIdHash(String serverMsgId) {
        if (serverMsgId == null) {
            throw new IllegalArgumentException("serverMsgId required");
        }
        return sha256(serverMsgId.getBytes(StandardCharsets.UTF_8));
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
     * 优先按持久化映射的原始指纹校验重放一致性；无指纹时回退比对已持久化历史槽位载荷。
     */
    public static boolean matchesPersisted(
            String incomingFingerprint,
            Message incoming,
            MessageIdMapping mapping,
            MessageSlot slot) {
        if (mapping != null && mapping.getPayloadFingerprint() != null && !mapping.getPayloadFingerprint().isBlank()) {
            String candidateFingerprint = incomingFingerprint;
            if (candidateFingerprint == null || candidateFingerprint.isBlank()) {
                candidateFingerprint = incoming == null ? null : resolvePayloadFingerprint(incoming);
            }
            return Objects.equals(candidateFingerprint, mapping.getPayloadFingerprint());
        }
        return slot != null && matchesPersistedPayload(incoming, slot);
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
                || !Objects.equals(normalizeBlank(incoming.getGroupId()), normalizeBlank(persisted.getGroupId()))
                || !Objects.equals(normalizeAttributes(incoming.getAttributes()), normalizeAttributes(persisted.getAttributes()))) {
            return false;
        }
        byte[] persistedContent = toBytes(persisted.getContent());
        byte[] incomingContent = incoming.getContent() == null ? new byte[0] : incoming.getContent();
        return Arrays.equals(incomingContent, persistedContent);
    }

    private static Map<String, String> normalizeAttributes(Map<String, String> attributes) {
        return attributes == null || attributes.isEmpty() ? Collections.emptyMap() : attributes;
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
