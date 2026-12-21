package com.cheeseocean.im.postmaster.listener;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.protocol.ProtoMessageMapper;
import com.cheeseocean.im.common.api.protocol.proto.ProtoMessage;
import com.google.protobuf.CodedOutputStream;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * ingress inbox 的稳定身份与载荷指纹。
 *
 * @author xxxcrel
 */
final class IngressMessageFingerprint {

    private IngressMessageFingerprint() {
    }

    static String payload(Message message) {
        ProtoMessage.Builder builder = ProtoMessageMapper.toProto(message).toBuilder()
                .clearSeq()
                .clearSendTime()
                .clearCreateTime()
                .clearStatus();
        if (builder.hasOptions()) {
            // 动态权限/免打扰策略对 needOfflinePush 的改写属于运行时投递决策，不能将同内容重放误判为载荷冲突。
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
            throw new IllegalStateException("Failed to serialize ingress fingerprint", exception);
        }
    }

    static String serverMessageId(String serverMsgId) {
        return sha256(serverMsgId.getBytes(StandardCharsets.UTF_8));
    }

    private static String sha256(byte[] value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }
}
