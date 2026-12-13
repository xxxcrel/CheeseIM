package com.cheeseocean.im.infra.state.sequence;

import com.cheeseocean.im.common.core.store.sequence.conversation.ConversationSeqAllocator;
import com.cheeseocean.im.common.core.store.sequence.conversation.ConversationSeqAllocatorProperties;
import com.cheeseocean.im.common.core.store.sequence.conversation.ConversationSeqCacheStore;

import com.cheeseocean.im.common.core.business.repository.ConversationSequenceRepository;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.jspecify.annotations.Nullable;

/**
 * 会话 seq 分配器自动配置。
 *
 * <p>会话 seq 缓存段统一由 Redis 承载，缺省未配置 Redis 时快速失败。
 *
 * @author xxxcrel
 */
@AutoConfiguration(afterName = {
        "org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration",
        "com.cheeseocean.im.storage.mongo.business.config.BusinessMongoAutoConfiguration",
        "com.cheeseocean.im.storage.postgres.BusinessPostgresAutoConfiguration",
        "com.cheeseocean.im.storage.mysql.BusinessMysqlAutoConfiguration"
})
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
    @ConditionalOnBean(ConversationSequenceRepository.class)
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
