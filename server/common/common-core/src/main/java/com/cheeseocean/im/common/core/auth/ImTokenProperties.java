package com.cheeseocean.im.common.core.auth;

import com.cheeseocean.im.common.api.enums.RuntimeConfigGroupEnum;
import com.cheeseocean.im.common.core.ops.RuntimeTunable;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 无状态 IM Token（HS256 + 双密钥平滑轮换）配置。
 *
 * @author xxxcrel
 */
@Data
@ConfigurationProperties(prefix = "cheeseim.auth.token")
public class ImTokenProperties {

    /** 当前生效的 HS256 签名密钥（UTF-8 长度至少 32 字节）。 */
    private String secret = "";
    /** 可选上一代 HS256 密钥，用于零停机密钥轮换期间兼容验证存量在途 Token。 */
    private String previousSecret = "";
    /** JWT 签发者标识（iss）；为空时不校验 iss。 */
    private String issuer = "cheeseim";
    /** S2S 代签默认有效期（秒），默认 12 小时。 */
    @RuntimeTunable(
            group = RuntimeConfigGroupEnum.CONNECTION_AND_AUTH,
            description = "新签发 IM Token 默认有效时长（秒）",
            min = 300,
            max = 2_592_000)
    private volatile long defaultTtlSeconds = 43_200L;

    /** 允许签发的最大有效期（秒），默认 7 天。 */
    @RuntimeTunable(
            group = RuntimeConfigGroupEnum.CONNECTION_AND_AUTH,
            description = "IM Token 允许签发的最大有效时长（秒）",
            min = 300,
            max = 2_592_000)
    private volatile long maxTtlSeconds = 604_800L;

    /** 跨机时钟偏移容忍窗口（秒）。 */
    @RuntimeTunable(
            group = RuntimeConfigGroupEnum.CONNECTION_AND_AUTH,
            description = "IM Token 验签跨机时钟偏移容忍秒数",
            min = 0,
            max = 300)
    private volatile long allowedClockSkewSeconds = 30L;
    /** 非封禁类撤销记录在 Redis 中的默认保留期（秒），默认与最大 Token 有效期对齐（7 天）。 */
    private long revocationTtlSeconds = 604_800L;

    /**
     * 计算生效撤销 TTL，确保不少于 {@code maxTtlSeconds + allowedClockSkewSeconds}，
     * 防止已注销或踢线的 Token 在自身过期前因撤销键提前过期而复活。
     */
    public long getEffectiveRevocationTtlSeconds() {
        long minRequired = Math.max(0L, maxTtlSeconds) + Math.max(0L, allowedClockSkewSeconds);
        return Math.max(revocationTtlSeconds, minRequired);
    }
}
