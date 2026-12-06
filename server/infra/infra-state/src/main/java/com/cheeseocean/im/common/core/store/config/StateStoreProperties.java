package com.cheeseocean.im.common.core.store.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Data
@ConfigurationProperties(prefix = "cheeseim.state")
public class StateStoreProperties {

    private Conversation conversation = new Conversation();

    /**
     * 会话热水位状态配置（TTL 控制 Redis 内存上界，冷回源以 Mongo 为真相）。
     */
    @Data
    public static class Conversation {

        /** 默认 7 天过期，设为 <=0 时关闭过期以兼容旧行为。 */
        private long ttlSeconds = 604_800L;
    }
}
