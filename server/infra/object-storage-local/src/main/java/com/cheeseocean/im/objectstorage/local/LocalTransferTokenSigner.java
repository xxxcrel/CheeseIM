package com.cheeseocean.im.objectstorage.local;

import com.cheeseocean.im.common.core.objectstorage.ObjectStorageErrorCode;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageException;
import com.fasterxml.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * 本地开发流式传输令牌签名器（HMAC-SHA256，恒定时间签名比对），
 * 保证本地直传/直下与 S3 预签名 URL 具有一致的短期授权语义。
 *
 * @author xxxcrel
 */
public class LocalTransferTokenSigner {

    private static final String HMAC_ALGORITHM = "HmacSHA256";
    private static final int MIN_SECRET_BYTES = 32;

    private final byte[] secretBytes;
    private final ObjectMapper objectMapper;

    public LocalTransferTokenSigner(String secret, ObjectMapper objectMapper) {
        this.objectMapper = objectMapper == null ? new ObjectMapper() : objectMapper;
        if (secret == null || secret.isBlank()) {
            byte[] generated = new byte[32];
            new SecureRandom().nextBytes(generated);
            this.secretBytes = generated;
        } else {
            byte[] bytes = secret.trim().getBytes(StandardCharsets.UTF_8);
            if (bytes.length < MIN_SECRET_BYTES) {
                throw new IllegalStateException("Local transfer token secret must be at least 32 bytes");
            }
            this.secretBytes = bytes;
        }
    }

    public String sign(LocalTransferClaims claims) {
        if (claims == null) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_ARGUMENT, "claims must not be null");
        }
        try {
            byte[] payload = objectMapper.writeValueAsBytes(claims);
            String encodedPayload = Base64.getUrlEncoder().withoutPadding().encodeToString(payload);
            byte[] signature = hmac(encodedPayload.getBytes(StandardCharsets.UTF_8));
            String encodedSig = Base64.getUrlEncoder().withoutPadding().encodeToString(signature);
            return encodedPayload + "." + encodedSig;
        } catch (Exception ex) {
            throw new ObjectStorageException(ObjectStorageErrorCode.IO_ERROR, "Failed to sign local transfer token", ex);
        }
    }

    public LocalTransferClaims verify(String token, LocalTransferOperation expectedOperation) {
        if (token == null || token.isBlank()) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_TOKEN, "transfer token must not be blank");
        }
        String trimmed = token.trim();
        int dot = trimmed.indexOf('.');
        if (dot <= 0 || dot != trimmed.lastIndexOf('.') || dot == trimmed.length() - 1) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_TOKEN, "Malformed transfer token");
        }
        String encodedPayload = trimmed.substring(0, dot);
        String encodedSig = trimmed.substring(dot + 1);
        byte[] providedSig;
        try {
            providedSig = Base64.getUrlDecoder().decode(encodedSig);
        } catch (IllegalArgumentException ex) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_TOKEN, "Malformed transfer token signature", ex);
        }
        byte[] expectedSig = hmac(encodedPayload.getBytes(StandardCharsets.UTF_8));
        if (!MessageDigest.isEqual(expectedSig, providedSig)) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_TOKEN, "Invalid transfer token signature");
        }
        LocalTransferClaims claims;
        try {
            byte[] payload = Base64.getUrlDecoder().decode(encodedPayload);
            claims = objectMapper.readValue(payload, LocalTransferClaims.class);
        } catch (Exception ex) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_TOKEN, "Invalid transfer token payload", ex);
        }
        if (System.currentTimeMillis() > claims.expiresAtMs()) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_TOKEN, "Transfer token expired");
        }
        LocalTransferOperation actualOp;
        try {
            actualOp = claims.operation();
        } catch (IllegalArgumentException ex) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_TOKEN, "Unknown transfer operation", ex);
        }
        if (expectedOperation != null && actualOp != expectedOperation) {
            throw new ObjectStorageException(
                    ObjectStorageErrorCode.INVALID_TOKEN,
                    "Transfer token operation mismatch: expected=" + expectedOperation + ", actual=" + actualOp);
        }
        return claims;
    }

    private byte[] hmac(byte[] data) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(secretBytes, HMAC_ALGORITHM));
            return mac.doFinal(data);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HmacSHA256 is unavailable", ex);
        }
    }
}
