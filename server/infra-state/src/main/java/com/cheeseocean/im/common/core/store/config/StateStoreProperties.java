package com.cheeseocean.im.common.core.store.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.nio.file.Path;

@ConfigurationProperties(prefix = "cheeseim.state")
public class StateStoreProperties {

    private String dataDir = "data/state";
    private Conversation conversation = new Conversation();

    public String getDataDir() {
        return dataDir;
    }

    public void setDataDir(String dataDir) {
        this.dataDir = dataDir;
    }

    public Conversation getConversation() {
        return conversation;
    }

    public void setConversation(Conversation conversation) {
        this.conversation = conversation;
    }

    public Path resolve(String child) {
        return Path.of(dataDir).resolve(child);
    }

    /**
     * 会话热水位状态配置（TTL 控制 Redis 内存上界，冷回源以 Mongo 为真相）。
     */
    public static class Conversation {

        /** 默认 7 天过期，设为 <=0 时关闭过期以兼容旧行为。 */
        private long ttlSeconds = 604_800L;

        public long getTtlSeconds() {
            return ttlSeconds;
        }

        public void setTtlSeconds(long ttlSeconds) {
            this.ttlSeconds = ttlSeconds;
        }
    }
}
