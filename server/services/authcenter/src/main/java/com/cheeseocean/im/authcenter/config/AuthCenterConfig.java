package com.cheeseocean.im.authcenter.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.validation.annotation.Validated;

import java.nio.charset.StandardCharsets;

@Data
@Configuration
@ConfigurationProperties(prefix = "cheeseim.authcenter")
@Validated
public class AuthCenterConfig {

    @Valid
    private final Security security = new Security();
    @Valid
    private final IdentityAssertion identityAssertion = new IdentityAssertion();
    private final WsTicket wsTicket = new WsTicket();
    private final RefreshToken refreshToken = new RefreshToken();

    @Data
    public static class Security {

        /** JWT 签名密钥只允许由 CHEESEIM_AUTH_JWT_SECRET 注入，启动时必须显式提供。 */
        @NotBlank(message = "CHEESEIM_AUTH_JWT_SECRET must be configured")
        @Size(min = 32, message = "CHEESEIM_AUTH_JWT_SECRET must contain at least 32 characters")
        private String jwtSecret;
        private long tokenExpiration = 86_400_000L;
        /** 安全状态缓存 TTL，默认 15 分钟，限制故障窗口内旧授权的最长滞留时间。 */
        private long securityCacheTtlMs = 900_000L;
    }

    @Data
    public static class WsTicket {

        private long ttlMs = 60_000L;
    }

    /**
     * 可信业务身份源签发的短期登录断言配置。
     *
     * <p>默认关闭并拒绝登录；只有显式配置独立密钥后才接受 assertion，
     * 不复用 IM access token 密钥，避免两个信任域互相伪造令牌。</p>
     */
    @Data
    public static class IdentityAssertion {

        private boolean enabled;
        private String issuer = "cheeseim-account";
        private String audience = "cheeseim-im";
        private String hmacSecret;
        private long maxLifetimeMs = 60_000L;
        private long allowedClockSkewMs = 5_000L;

        /**
         * 启用可信断言时在启动阶段校验完整安全配置，避免请求到来后才发现密钥不可用。
         */
        @AssertTrue(message = "enabled identity assertion requires issuer/audience, a 32-byte secret and positive lifetime")
        public boolean isSafeConfiguration() {
            return !enabled || issuer != null && !issuer.isBlank()
                    && audience != null && !audience.isBlank()
                    && hmacSecret != null && hmacSecret.getBytes(StandardCharsets.UTF_8).length >= 32
                    && maxLifetimeMs > 0L
                    && allowedClockSkewMs >= 0L;
        }
    }

    @Data
    public static class RefreshToken {

        private long ttlMs = 14L * 24 * 60 * 60 * 1000;
    }
}
