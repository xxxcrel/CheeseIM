package com.cheeseocean.im.common.core.store.sequence.conversation;

import com.cheeseocean.im.common.core.business.repository.ConversationSequenceRepository;
import com.cheeseocean.im.common.core.store.sequence.conversation.redis.RedisConversationSeqCacheStore;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.lang.Nullable;

/**
 * 会话 seq 分配器自动配置。
 *
 * <p>会话 seq 缓存段统一由 Redis 承载，缺省未配置 Redis 时快速失败。
 */
@AutoConfiguration
@ConditionalOnProperty(prefix = "cheeseim.state", name = "auto-config-enabled",
        havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(ConversationSeqAllocatorProperties.class)
public class ConversationSeqAllocatorConfigurer {

    @Bean
    @ConditionalOnMissingBean
    public ConversationSeqCacheStore conversationSeqCacheStore(
            @Nullable StringRedisTemplate redisTemplate,
            ConversationSeqAllocatorProperties properties) {
        if (redisTemplate == null) {
            throw new IllegalStateException("Redis-backed conversation seq cache requires StringRedisTemplate");
        }
        return new RedisConversationSeqCacheStore(
                redisTemplate,
                properties.getLockTtlSeconds(),
                properties.getDataTtlSeconds()
        );
    }

    @Bean
    @ConditionalOnMissingBean
    public ConversationSeqAllocator conversationSeqAllocator(
            ConversationSeqCacheStore cacheStore,
            ConversationSequenceRepository conversationSequenceRepository,
            ConversationSeqAllocatorProperties properties) {
        return new ConversationSeqAllocator(
                cacheStore,
                conversationSequenceRepository,
                properties.getSingleReserveSize(),
                properties.getGroupReserveSize(),
                properties.getMaxRetries()
        );
    }
}
