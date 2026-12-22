package com.cheeseocean.im.infra.state.idempotency.message;

import com.cheeseocean.im.common.api.enums.RuntimeConfigGroupEnum;
import com.cheeseocean.im.common.core.ops.RuntimeTunable;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 消息发送 inbox 的保留期与发布租约配置。
 *
 * @author xxxcrel
 */
@Data
@ConfigurationProperties(prefix = "cheeseim.message-send-inbox")
public class MessageSendInboxProperties {

    /** 消息发送 send-inbox 幂等记录在 Redis 中的保留时长（秒，下限 60s）。 */
    @RuntimeTunable(
            group = RuntimeConfigGroupEnum.CHAT_AND_MESSAGE,
            description = "消息发送 send-inbox 幂等记录在 Redis 中的保留时长（秒）",
            min = 60,
            max = 2_592_000)
    private volatile long ttlSeconds = 604_800L;

    /** 消息发送 send-inbox 执行权租约超时时长（秒，下限 1s）。 */
    @RuntimeTunable(
            group = RuntimeConfigGroupEnum.CHAT_AND_MESSAGE,
            description = "消息发送 send-inbox 执行权租约超时时长（秒）",
            min = 1,
            max = 300)
    private volatile long leaseSeconds = 30L;

    public long normalizedTtlSeconds() {
        return Math.max(60L, ttlSeconds);
    }

    public long normalizedLeaseMillis() {
        return Math.max(1L, leaseSeconds) * 1_000L;
    }
}
