package com.cheeseocean.im.postman.state;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 验证 {@link RedisNodeDeliveryPendingStore} 在终态（DELIVERED / PUBLISHED）立即清理大体积 {@code event}
 * 并使用短终态 TTL（默认 600s），避免 24 小时占用大量 Redis 内存。
 */
class RedisNodeDeliveryPendingStoreTest {

    @Test
    @SuppressWarnings("unchecked")
    void terminalTransitionsShouldEvictEventPayloadAndApplyShortTtl() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        RedisNodeDeliveryPendingStore store = new RedisNodeDeliveryPendingStore(redisTemplate, new ObjectMapper(), 600L);
        NodeDeliveryPendingStore.AttemptRef attempt = store.identity("msg-1", "user-1");

        when(redisTemplate.execute(any(RedisScript.class), anyList(), any(), any(), any(), any()))
                .thenReturn("DELIVERED");
        when(redisTemplate.execute(any(RedisScript.class), anyList(), any()))
                .thenReturn(1L);

        assertEquals(NodeDeliveryPendingStore.Outcome.DELIVERED,
                store.recordNodeOutcome(attempt, "node-a", true));
        assertTrue(store.markOfflinePublished(attempt));

        ArgumentCaptor<RedisScript<String>> outcomeScriptCaptor = ArgumentCaptor.forClass(RedisScript.class);
        verify(redisTemplate).execute(outcomeScriptCaptor.capture(), anyList(),
                any(), eq("1"), eq("86400"), eq("600"));
        assertTrue(outcomeScriptCaptor.getValue().getScriptAsString().contains("HDEL', KEYS[1], 'event'"),
                "DELIVERED 终态必须立即 HDEL 大体积 event 字段");

        ArgumentCaptor<RedisScript<Long>> publishScriptCaptor = ArgumentCaptor.forClass(RedisScript.class);
        verify(redisTemplate).execute(publishScriptCaptor.capture(), anyList(), eq("600"));
        assertTrue(publishScriptCaptor.getValue().getScriptAsString().contains("'event'"),
                "PUBLISHED 终态必须立即 HDEL event 字段并设置 600s 短 TTL");
    }
}
