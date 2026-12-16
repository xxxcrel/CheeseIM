package com.cheeseocean.im.common.core.objectstorage.token;

/**
 * 已验签的附件发送令牌声明，用于 {@code postoffice} 本地零 RPC 校验消息附件归属。
 *
 * @author xxxcrel
 */
public record AttachmentTokenClaims(
        String mediaId,
        String ownerId,
        String tenantId,
        int contentType,
        long issuedAtMs,
        long expiresAtMs
) {
}
