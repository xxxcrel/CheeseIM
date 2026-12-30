package com.cheeseocean.im.infra.state.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 状态存储基础设施配置属性。
 *
 * @author xxxcrel
 */
@Data
@ConfigurationProperties(prefix = "cheeseim.state")
public class StateStoreProperties {

    private Conversation conversation = new Conversation();

    /**
     * 会话热水位状态配置（TTL 控制 Redis 内存上界，冷回源以 PostgreSQL 为真相）。
     */
    @Data
    public static class Conversation {

        /** 常规热水位（uc:* / conv:maxSeq）默认 7 天过期，设为 <=0 时关闭过期。 */
        private long ttlSeconds = 604_800L;
    }
}
