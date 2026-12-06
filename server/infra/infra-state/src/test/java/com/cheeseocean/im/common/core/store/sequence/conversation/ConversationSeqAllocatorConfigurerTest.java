package com.cheeseocean.im.common.core.store.sequence.conversation;

import com.cheeseocean.im.common.core.store.sequence.conversation.redis.RedisConversationSeqCacheStore;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

class ConversationSeqAllocatorConfigurerTest {

    @Test
    void shouldFailFastWhenRedisIsMissing() {
        ConversationSeqAllocatorConfigurer configurer = new ConversationSeqAllocatorConfigurer();
        ConversationSeqAllocatorProperties properties = new ConversationSeqAllocatorProperties();
        properties.setDeploymentMode(ConversationSeqDeploymentMode.STANDALONE);

        assertThrows(IllegalStateException.class,
                () -> configurer.conversationSeqCacheStore(null, properties));
    }

    @Test
    void shouldUseRedisCacheStoreWhenRedisIsPresent() {
        ConversationSeqAllocatorConfigurer configurer = new ConversationSeqAllocatorConfigurer();
        ConversationSeqAllocatorProperties properties = new ConversationSeqAllocatorProperties();

        ConversationSeqCacheStore store =
                configurer.conversationSeqCacheStore(mock(StringRedisTemplate.class), properties);

        assertInstanceOf(RedisConversationSeqCacheStore.class, store);
    }
}
