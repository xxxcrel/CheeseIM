package com.cheeseocean.im.common.core.objectstorage.token;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 富媒体附件发送令牌（{@code attachmentToken}）配置，支持新旧双密钥平滑轮换。
 *
 * @author xxxcrel
 */
@ConfigurationProperties(prefix = "cheeseim.media.attachment-token")
public class AttachmentTokenProperties {

    /** 当前签名密钥（至少 32 字节 UTF-8）。 */
    private String secret;
    /** 轮换期间兼容验签的旧密钥（可选，至少 32 字节 UTF-8）。 */
    private String previousSecret;
    /** 默认令牌有效期（秒）。 */
    private long ttlSeconds = 600L;
    /** 最大令牌有效期（秒）。 */
    private long maxTtlSeconds = 3600L;
    /** 验签允许的时钟偏移（秒）。 */
    private long allowedClockSkewSeconds = 5L;

    public String getSecret() {
        return secret;
    }

    public void setSecret(String secret) {
        this.secret = secret;
    }

    public String getPreviousSecret() {
        return previousSecret;
    }

    public void setPreviousSecret(String previousSecret) {
        this.previousSecret = previousSecret;
    }

    public long getTtlSeconds() {
        return ttlSeconds;
    }

    public void setTtlSeconds(long ttlSeconds) {
        this.ttlSeconds = ttlSeconds;
    }

    public long getMaxTtlSeconds() {
        return maxTtlSeconds;
    }

    public void setMaxTtlSeconds(long maxTtlSeconds) {
        this.maxTtlSeconds = maxTtlSeconds;
    }

    public long getAllowedClockSkewSeconds() {
        return allowedClockSkewSeconds;
    }

    public void setAllowedClockSkewSeconds(long allowedClockSkewSeconds) {
        this.allowedClockSkewSeconds = allowedClockSkewSeconds;
    }
}
