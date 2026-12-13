package com.cheeseocean.im.common.core.auth;

import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.enums.PlatformType;
import com.cheeseocean.im.common.api.exception.BusinessException;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jws;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import io.jsonwebtoken.security.SignatureException;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.UUID;

/**
 * 无状态 HS256 IM Token 签发与验签服务，支持新旧双密钥平滑轮换。
 *
 * <p>标准声明：{@code sub}（userId）、{@code did}（deviceId）、{@code pid}（platformId）、
 * {@code jti}（唯一凭证 ID，用于单条精确登出）、{@code iat}/{@code exp}，以及可选高精度 {@code iat_ms}。
 * 外部业务后端只需共享同一 HS256 密钥即可直接本地签发兼容 Token。</p>
 *
 * @author xxxcrel
 */
public class ImTokenService {

    public static final String CLAIM_DEVICE_ID = "did";
    public static final String CLAIM_PLATFORM_ID = "pid";
    public static final String CLAIM_ISSUED_AT_MS = "iat_ms";
    private static final int MIN_SECRET_BYTES = 32;

    private final ImTokenProperties properties;
    private final SecretKey currentKey;
    private final SecretKey previousKey;

    public ImTokenService(ImTokenProperties properties) {
        this.properties = properties == null ? new ImTokenProperties() : properties;
        this.currentKey = buildKey(this.properties.getSecret(), false);
        this.previousKey = buildKey(this.properties.getPreviousSecret(), true);
    }

    public boolean isConfigured() {
        return currentKey != null;
    }

    public IssuedToken issue(String userId, String deviceId, int platformId) {
        return issue(userId, deviceId, platformId, properties.getDefaultTtlSeconds());
    }

    public IssuedToken issue(String userId, String deviceId, int platformId, long ttlSeconds) {
        if (currentKey == null) {
            throw new IllegalStateException("IM token secret must be configured and at least 32 bytes");
        }
        if (userId == null || userId.isBlank()) {
            throw new BusinessException(ErrorCode.INVALID_PARAM);
        }
        if (deviceId == null || deviceId.isBlank()) {
            throw new BusinessException(ErrorCode.INVALID_PARAM);
        }
        long effectiveTtl = ttlSeconds <= 0L ? properties.getDefaultTtlSeconds() : ttlSeconds;
        effectiveTtl = Math.min(effectiveTtl, Math.max(60L, properties.getMaxTtlSeconds()));

        long nowMs = System.currentTimeMillis();
        long expireAtMs = nowMs + effectiveTtl * 1000L;
        String jti = UUID.randomUUID().toString();
        int normalizedPlatformId = platformId > 0 ? platformId : PlatformType.UNKNOWN.getCode();

        var builder = Jwts.builder()
                .header().keyId("current").and()
                .subject(userId.trim())
                .id(jti)
                .claim(CLAIM_DEVICE_ID, deviceId.trim())
                .claim(CLAIM_PLATFORM_ID, normalizedPlatformId)
                .claim(CLAIM_ISSUED_AT_MS, nowMs)
                .issuedAt(new Date(nowMs))
                .expiration(new Date(expireAtMs));
        if (properties.getIssuer() != null && !properties.getIssuer().isBlank()) {
            builder.issuer(properties.getIssuer().trim());
        }
        String token = builder.signWith(currentKey, Jwts.SIG.HS256).compact();
        return new IssuedToken(token, jti, nowMs, expireAtMs);
    }

    public ImTokenPrincipal parseAndVerify(String rawToken) {
        if (currentKey == null) {
            throw new BusinessException(ErrorCode.AUTHENTICATION_FAILED);
        }
        if (rawToken == null || rawToken.isBlank()) {
            throw new BusinessException(ErrorCode.TOKEN_INVALID);
        }
        String token = rawToken.trim();
        Jws<Claims> jws = parseWithKeyFallback(token);
        if (!"HS256".equals(jws.getHeader().getAlgorithm())) {
            throw new BusinessException(ErrorCode.TOKEN_INVALID);
        }

        Claims claims = jws.getPayload();
        String expectedIssuer = properties.getIssuer();
        if (expectedIssuer != null && !expectedIssuer.isBlank()) {
            String tokenIssuer = claims.getIssuer();
            if (tokenIssuer == null || tokenIssuer.isBlank() || !expectedIssuer.trim().equals(tokenIssuer)) {
                throw new BusinessException(ErrorCode.TOKEN_INVALID);
            }
        }

        String userId = claims.getSubject();
        String deviceId = claims.get(CLAIM_DEVICE_ID, String.class);
        Integer platformId = extractInteger(claims.get(CLAIM_PLATFORM_ID));
        String jti = claims.getId();
        Date issuedAt = claims.getIssuedAt();
        Date expiration = claims.getExpiration();

        if (userId == null || userId.isBlank()
                || deviceId == null || deviceId.isBlank()
                || issuedAt == null || expiration == null) {
            throw new BusinessException(ErrorCode.TOKEN_INVALID);
        }

        int resolvedPlatformId = platformId == null ? PlatformType.UNKNOWN.getCode() : platformId;
        String resolvedJti = (jti == null || jti.isBlank()) ? (userId + ":" + deviceId + ":" + issuedAt.getTime()) : jti;
        Long explicitIssuedAtMs = extractLong(claims.get(CLAIM_ISSUED_AT_MS));
        long issuedAtMs = explicitIssuedAtMs != null && explicitIssuedAtMs > 0L
                ? explicitIssuedAtMs
                : issuedAt.getTime();
        long expiresAtMs = expiration.getTime();

        return new ImTokenPrincipal(
                userId,
                deviceId,
                resolvedPlatformId,
                PlatformType.fromCode(resolvedPlatformId).getWireName(),
                resolvedJti,
                issuedAtMs,
                expiresAtMs
        );
    }

    private volatile io.jsonwebtoken.JwtParser currentParser;
    private volatile io.jsonwebtoken.JwtParser previousParser;

    private Jws<Claims> parseWithKeyFallback(String token) {
        try {
            return getOrCreateCurrentParser().parseSignedClaims(token);
        } catch (SignatureException firstFailure) {
            if (previousKey == null) {
                throw new BusinessException(ErrorCode.TOKEN_INVALID);
            }
            try {
                return getOrCreatePreviousParser().parseSignedClaims(token);
            } catch (JwtException | IllegalArgumentException secondFailure) {
                throw new BusinessException(ErrorCode.TOKEN_INVALID);
            }
        } catch (JwtException | IllegalArgumentException exception) {
            throw new BusinessException(ErrorCode.TOKEN_INVALID);
        }
    }

    private io.jsonwebtoken.JwtParser getOrCreateCurrentParser() {
        io.jsonwebtoken.JwtParser parser = currentParser;
        if (parser == null) {
            parser = buildParser(currentKey);
            currentParser = parser;
        }
        return parser;
    }

    private io.jsonwebtoken.JwtParser getOrCreatePreviousParser() {
        io.jsonwebtoken.JwtParser parser = previousParser;
        if (parser == null) {
            parser = buildParser(previousKey);
            previousParser = parser;
        }
        return parser;
    }

    private io.jsonwebtoken.JwtParser buildParser(SecretKey key) {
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
            throw new IllegalStateException("cheeseim.auth.token.secret must be at least 32 bytes");
        }
        return Keys.hmacShaKeyFor(bytes);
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

    private static Long extractLong(Object raw) {
        if (raw instanceof Number number) {
            return number.longValue();
        }
        if (raw instanceof String text && !text.isBlank()) {
            try {
                return Long.parseLong(text.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    public record IssuedToken(String token, String jti, long issuedAtMs, long expiresAtMs) {
    }
}
