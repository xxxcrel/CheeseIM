package com.cheeseocean.im.authcenter.auth;

import com.cheeseocean.im.authcenter.config.AuthCenterConfig;
import com.cheeseocean.im.common.api.enums.PlatformType;
import com.cheeseocean.im.common.api.session.SessionPrincipal;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import io.jsonwebtoken.security.Keys;
import lombok.Data;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.util.Date;

@Component
public class JwtTokenIssuer {

    private final AuthCenterConfig authCenterConfig;
    private volatile SecretKey secretKey;

    public JwtTokenIssuer(AuthCenterConfig authCenterConfig) {
        this.authCenterConfig = authCenterConfig;
    }

    public TokenPair issue(SessionPrincipal session, String refreshToken, long refreshExpireAt) {
        long now = System.currentTimeMillis();
        long accessExpireAt = now + authCenterConfig.getSecurity().getTokenExpiration();

        String accessToken = Jwts.builder()
                .setSubject(session.getUserId())
                .claim("platformID", platformId(session.getPlatform()))
                .claim("sid", session.getSessionId())
                .claim("did", session.getDeviceId())
                .claim("tokenVersion", session.getTokenVersion())
                .setIssuedAt(new Date(now))
                .setExpiration(new Date(accessExpireAt))
                .signWith(getSecretKey(), SignatureAlgorithm.HS256)
                .compact();

        TokenPair pair = new TokenPair();
        pair.setAccessToken(accessToken);
        pair.setRefreshToken(refreshToken);
        pair.setAccessExpireAt(accessExpireAt);
        pair.setRefreshExpireAt(refreshExpireAt);
        return pair;
    }

    private SecretKey getSecretKey() {
        SecretKey key = secretKey;
        if (key == null) {
            key = Keys.hmacShaKeyFor(
                    authCenterConfig.getSecurity().getJwtSecret().getBytes(StandardCharsets.UTF_8));
            secretKey = key;
        }
        return key;
    }

    private int platformId(String platform) {
        return PlatformType.fromName(platform).getCode();
    }

    @Data
    public static class TokenPair {
        private String accessToken;
        private String refreshToken;
        private Long accessExpireAt;
        private Long refreshExpireAt;
    }
}
