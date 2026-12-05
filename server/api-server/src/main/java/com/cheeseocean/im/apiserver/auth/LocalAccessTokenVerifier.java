package com.cheeseocean.im.apiserver.auth;

import com.cheeseocean.im.common.api.session.SessionPrincipal;
import com.cheeseocean.im.common.core.constants.RedisKeys;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;

/**
 * api-server 本地 JWT 验签与 Redis 安全状态直查器。
 *
 * <p>语义与 authcenter 保持一致：本地校验 HS256 签名与过期时间后，分单 key 读取
 * {@code user_security} 与 {@code user_session}（避免 Redis Cluster 跨槽 MGET）；
 * 命中封禁/版本不一致/会话注销时直接拒绝，安全缓存冷缺失或 Redis 异常时回退 Dubbo fail-closed 校验。</p>
 */
@Component
public class LocalAccessTokenVerifier {

    private final ApiLocalAuthProperties properties;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final SecretKey secretKey;

    public LocalAccessTokenVerifier(ApiLocalAuthProperties properties,
                                    ObjectProvider<StringRedisTemplate> redisTemplateProvider,
                                    ObjectMapper objectMapper) {
        this.properties = properties;
        this.redisTemplate = redisTemplateProvider.getIfAvailable();
        this.objectMapper = objectMapper;
        this.secretKey = buildSecretKey(properties.getJwtSecret());
    }

    public boolean isEnabled() {
        return properties.isEnabled() && secretKey != null && redisTemplate != null;
    }

    public Outcome verify(String token) {
        if (!isEnabled()) {
            return Outcome.fallback();
        }
        Claims claims;
        try {
            claims = Jwts.parser()
                    .verifyWith(secretKey)
                    .build()
                    .parseSignedClaims(token)
                    .getPayload();
        } catch (JwtException | IllegalArgumentException exception) {
            return Outcome.rejected("invalid access token");
        }

        String userId = claims.getSubject();
        Integer platformId = claims.get("platformID", Integer.class);
        if (userId == null || userId.isBlank() || platformId == null) {
            return Outcome.rejected("invalid access token");
        }
        String sessionId = claims.get("sid", String.class);
        if (sessionId == null || sessionId.isBlank()) {
            return Outcome.fallback();
        }
        Long tokenVersion = extractLong(claims.get("tokenVersion"));

        try {
            String securityJson = redisTemplate.opsForValue().get(RedisKeys.userSecurity(userId));
            if (securityJson == null || securityJson.isBlank()) {
                return Outcome.fallback();
            }
            UserSecuritySnapshot security = objectMapper.readValue(securityJson, UserSecuritySnapshot.class);
            if (security.banned) {
                return Outcome.rejected("user banned");
            }
            if (tokenVersion != null && security.tokenVersion != tokenVersion) {
                return Outcome.rejected("token version revoked");
            }

            String sessionJson = redisTemplate.opsForValue().get(RedisKeys.userSession(sessionId));
            if (sessionJson == null || sessionJson.isBlank()) {
                return Outcome.rejected("session invalid");
            }
            SessionPrincipal session = objectMapper.readValue(sessionJson, SessionPrincipal.class);
            if (!session.isActive()) {
                return Outcome.rejected("session invalid");
            }
            if (session.getUserId() != null && !userId.equals(session.getUserId())) {
                return Outcome.rejected("session invalid");
            }
            if (tokenVersion != null
                    && session.getTokenVersion() != null
                    && !tokenVersion.equals(session.getTokenVersion())) {
                return Outcome.rejected("session invalid");
            }
            if (session.getDeviceId() != null && !session.getDeviceId().isBlank()) {
                String deviceGenRaw = redisTemplate.opsForValue()
                        .get(RedisKeys.deviceRevokeGeneration(userId, session.getDeviceId()));
                Long currentDeviceGen = extractLong(deviceGenRaw);
                if (currentDeviceGen != null && session.effectiveDeviceGeneration() < currentDeviceGen) {
                    return Outcome.rejected("device session revoked");
                }
            }
            return Outcome.verified(session);
        } catch (Exception exception) {
            return Outcome.fallback();
        }
    }

    private static SecretKey buildSecretKey(String secret) {
        if (secret == null) {
            return null;
        }
        byte[] bytes = secret.getBytes(StandardCharsets.UTF_8);
        if (bytes.length < 32) {
            return null;
        }
        return Keys.hmacShaKeyFor(bytes);
    }

    private static Long extractLong(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value instanceof String str && !str.isBlank()) {
            try {
                return Long.parseLong(str.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private static final class UserSecuritySnapshot {
        public long tokenVersion = 1L;
        public boolean banned = false;
    }

    public enum Status {
        VERIFIED,
        REJECTED,
        FALLBACK
    }

    public record Outcome(Status status, SessionPrincipal principal, String reason) {
        static Outcome verified(SessionPrincipal principal) {
            return new Outcome(Status.VERIFIED, principal, null);
        }

        static Outcome rejected(String reason) {
            return new Outcome(Status.REJECTED, null, reason);
        }

        static Outcome fallback() {
            return new Outcome(Status.FALLBACK, null, null);
        }
    }
}
