package com.cheeseocean.im.common.core.store.session.redis;

import com.cheeseocean.im.common.api.session.UserSecurityState;
import com.cheeseocean.im.common.core.constants.RedisKeys;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RedisUserSecurityStateStoreTest {

    @Test
    @SuppressWarnings("unchecked")
    void putIfNewerShouldExecuteSingleKeyLuaAndReturnEffectiveNewerState() throws Exception {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ObjectMapper objectMapper = new ObjectMapper();
        RedisUserSecurityStateStore store = new RedisUserSecurityStateStore(redisTemplate, objectMapper);

        UserSecurityState incoming = new UserSecurityState();
        incoming.setUserId("u1");
        incoming.setTokenVersion(1L);
        incoming.setBanned(false);
        incoming.setUpdatedAt(100L);

        UserSecurityState newer = new UserSecurityState();
        newer.setUserId("u1");
        newer.setTokenVersion(2L);
        newer.setBanned(true);
        newer.setUpdatedAt(200L);
        String newerJson = objectMapper.writeValueAsString(newer);

        when(redisTemplate.execute(
                any(RedisScript.class),
                eq(List.of(RedisKeys.userSecurity("u1"))),
                any(),
                eq("1"),
                eq("100"),
                eq("60000")))
                .thenReturn(newerJson);

        UserSecurityState effective = store.putIfNewer(incoming, 60_000L);

        assertThat(effective.getTokenVersion()).isEqualTo(2L);
        assertThat(effective.isBanned()).isTrue();
        store.evict("u1");
        verify(redisTemplate).delete(RedisKeys.userSecurity("u1"));
    }
}
