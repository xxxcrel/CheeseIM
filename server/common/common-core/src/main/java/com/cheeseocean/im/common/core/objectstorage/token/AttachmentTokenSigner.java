package com.cheeseocean.im.common.core.objectstorage.token;

import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageErrorCode;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageException;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jws;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.JwtParser;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import io.jsonwebtoken.security.SignatureException;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.util.Date;

/**
 * 无状态 HS256 附件发送令牌签发与本地验签器，支持新旧双密钥平滑轮换。
 *
 * <p>{@code media-server} 在 {@code completeUpload} 确认对象可用后签发短期令牌；
 * {@code postoffice} 在 {@code CHAT_SEND} 热链路本地零 RPC 验签，防止伪造或越权引用他人附件。</p>
 *
 * @author xxxcrel
 */
public class AttachmentTokenSigner {

    public static final String CLAIM_OWNER_ID = "oid";
    public static final String CLAIM_TENANT_ID = "tid";
    public static final String CLAIM_CONTENT_TYPE = "ct";
    public static final String DEFAULT_TENANT_ID = "default";
    private static final int MIN_SECRET_BYTES = 32;

    private final AttachmentTokenProperties properties;
    private final SecretKey currentKey;
    private final SecretKey previousKey;
    private volatile JwtParser currentParser;
    private volatile JwtParser previousParser;

    public AttachmentTokenSigner(AttachmentTokenProperties properties) {
        this.properties = properties == null ? new AttachmentTokenProperties() : properties;
        this.currentKey = buildKey(this.properties.getSecret(), false);
        this.previousKey = buildKey(this.properties.getPreviousSecret(), true);
    }

    public boolean isConfigured() {
        return currentKey != null;
    }

    /**
     * 签发短期附件发送令牌（使用配置的默认 TTL）。
     */
    public String issue(String mediaId, String ownerId, String tenantId, ContentType contentType) {
        return issue(mediaId, ownerId, tenantId, contentType, properties.getTtlSeconds());
    }

    /**
     * 签发短期附件发送令牌，绑定 {@code mediaId}、上传者、租户与富媒体 {@link ContentType}。
     */
    public String issue(String mediaId, String ownerId, String tenantId, ContentType contentType, long ttlSeconds) {
        if (currentKey == null) {
            throw new IllegalStateException("cheeseim.media.attachment-token.secret must be configured and at least 32 bytes");
        }
        if (mediaId == null || mediaId.isBlank()) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_ARGUMENT, "mediaId must not be blank");
        }
        if (ownerId == null || ownerId.isBlank()) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_ARGUMENT, "ownerId must not be blank");
        }
        if (contentType == null || !contentType.hasAttachment()) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_ARGUMENT, "contentType must be an attachment type");
        }
        long effectiveTtl = ttlSeconds <= 0L ? properties.getTtlSeconds() : ttlSeconds;
        long maxTtl = Math.max(60L, properties.getMaxTtlSeconds());
        effectiveTtl = Math.min(effectiveTtl, maxTtl);

        long nowMs = System.currentTimeMillis();
        long expiresAtMs = nowMs + effectiveTtl * 1000L;
        String normalizedTenant = normalizeTenant(tenantId);

        return Jwts.builder()
                .header().keyId("current").and()
                .subject(mediaId.trim())
                .claim(CLAIM_OWNER_ID, ownerId.trim())
                .claim(CLAIM_TENANT_ID, normalizedTenant)
                .claim(CLAIM_CONTENT_TYPE, contentType.getCode())
                .issuedAt(new Date(nowMs))
                .expiration(new Date(expiresAtMs))
                .signWith(currentKey, Jwts.SIG.HS256)
                .compact();
    }

    /**
     * 解析并验证附件发送令牌签名与有效期。
     */
    public AttachmentTokenClaims parseAndVerify(String rawToken) {
        if (currentKey == null) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_TOKEN, "Attachment token signer is not configured");
        }
        if (rawToken == null || rawToken.isBlank()) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_TOKEN, "attachmentToken must not be blank");
        }
        Jws<Claims> jws = parseWithKeyFallback(rawToken.trim());
        if (!"HS256".equals(jws.getHeader().getAlgorithm())) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_TOKEN, "Unexpected token algorithm");
        }
        Claims claims = jws.getPayload();
        String mediaId = claims.getSubject();
        String ownerId = claims.get(CLAIM_OWNER_ID, String.class);
        String tenantId = normalizeTenant(claims.get(CLAIM_TENANT_ID, String.class));
        Integer contentTypeCode = extractInteger(claims.get(CLAIM_CONTENT_TYPE));
        Date issuedAt = claims.getIssuedAt();
        Date expiration = claims.getExpiration();

        if (mediaId == null || mediaId.isBlank()
                || ownerId == null || ownerId.isBlank()
                || contentTypeCode == null
                || issuedAt == null || expiration == null) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_TOKEN, "Incomplete attachment token claims");
        }
        ContentType resolvedType;
        try {
            resolvedType = ContentType.fromCode(contentTypeCode);
        } catch (IllegalArgumentException ex) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_TOKEN, "Invalid contentType in attachment token", ex);
        }
        if (!resolvedType.hasAttachment()) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_TOKEN, "Non-attachment contentType in attachment token");
        }
        return new AttachmentTokenClaims(
                mediaId,
                ownerId,
                tenantId,
                resolvedType.getCode(),
                issuedAt.getTime(),
                expiration.getTime());
    }

    /**
     * 面向 {@code postoffice} 热链路的便捷校验：核对令牌签名、过期时间、发送者、附件 ID 与消息类型完全匹配。
     */
    public AttachmentTokenClaims verifyForSend(
            String rawToken,
            String expectedOwnerId,
            String expectedMediaId,
            ContentType expectedContentType) {
        AttachmentTokenClaims claims = parseAndVerify(rawToken);
        if (expectedOwnerId == null || !expectedOwnerId.trim().equals(claims.ownerId())) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_TOKEN, "Attachment token owner mismatch");
        }
        if (expectedMediaId == null || !expectedMediaId.trim().equals(claims.mediaId())) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_TOKEN, "Attachment token mediaId mismatch");
        }
        if (expectedContentType == null || expectedContentType.getCode() != claims.contentType()) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_TOKEN, "Attachment token contentType mismatch");
        }
        return claims;
    }

    private Jws<Claims> parseWithKeyFallback(String token) {
        try {
            return getOrCreateCurrentParser().parseSignedClaims(token);
        } catch (SignatureException firstFailure) {
            if (previousKey == null) {
                throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_TOKEN, "Invalid attachment token signature", firstFailure);
            }
            try {
                return getOrCreatePreviousParser().parseSignedClaims(token);
            } catch (JwtException | IllegalArgumentException secondFailure) {
                throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_TOKEN, "Invalid attachment token", secondFailure);
            }
        } catch (JwtException | IllegalArgumentException ex) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_TOKEN, "Invalid or expired attachment token", ex);
        }
    }

    private JwtParser getOrCreateCurrentParser() {
        JwtParser parser = currentParser;
        if (parser == null) {
            parser = buildParser(currentKey);
            currentParser = parser;
        }
        return parser;
    }

    private JwtParser getOrCreatePreviousParser() {
        JwtParser parser = previousParser;
        if (parser == null) {
            parser = buildParser(previousKey);
            previousParser = parser;
        }
        return parser;
    }

    private JwtParser buildParser(SecretKey key) {
        return Jwts.parser()
                .verifyWith(key)
                .clockSkewSeconds(Math.max(0L, properties.getAllowedClockSkewSeconds()))
                .build();
    }

    private static SecretKey buildKey(String secret, boolean optional) {
        if (secret == null || secret.isBlank()) {
            return null;
        }
        byte[] bytes = secret.trim().getBytes(StandardCharsets.UTF_8);
        if (bytes.length < MIN_SECRET_BYTES) {
            if (optional) {
                return null;
            }
            throw new IllegalStateException("cheeseim.media.attachment-token.secret must be at least 32 bytes");
        }
        return Keys.hmacShaKeyFor(bytes);
    }

    private static String normalizeTenant(String tenantId) {
        return (tenantId == null || tenantId.isBlank()) ? DEFAULT_TENANT_ID : tenantId.trim();
    }

    private static Integer extractInteger(Object raw) {
        if (raw instanceof Number number) {
            return number.intValue();
        }
        if (raw instanceof String text && !text.isBlank()) {
            try {
                return Integer.parseInt(text.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }
}
