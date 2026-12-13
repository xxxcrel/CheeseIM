package com.cheeseocean.im.common.core.store.sequence.conversation;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 会话 seq 分配配置。
 *
 * <p>这组配置专门服务于消息 seq 分配，不复用通用 ID 生成器配置。
 *
 * @author xxxcrel
 */
@Data
@ConfigurationProperties(prefix = "cheeseim.conversation-seq")
public class ConversationSeqAllocatorProperties {

    private ConversationSeqDeploymentMode deploymentMode = ConversationSeqDeploymentMode.STANDALONE;
    private int singleReserveSize = 50;
    private int groupReserveSize = 100;
    private int maxRetries = 25;
    private long lockTtlSeconds = 3L;
    /** 活跃会话号段缓存默认保留 30 天，冷会话缓存过期后由 DB 扩段重建。 */
    private long dataTtlSeconds = 2_592_000L;
}
