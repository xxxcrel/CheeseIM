package com.cheeseocean.im.common.core.constants;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * @author xxxcrel
 */
class AuthRedisKeysTest {

    @Test
    void shouldBuildAuthAndFriendRedisKeys() {
        assertEquals("cheese_im:ws_ticket:t-1", RedisKeys.wsTicket("t-1"));
        assertEquals("cheese_im:user_session:s-1", RedisKeys.userSession("s-1"));
        assertEquals("cheese_im:user_sessions:u-1", RedisKeys.userSessions("u-1"));
        assertEquals("cheese_im:device_session:u-1:d-1", RedisKeys.deviceSession("u-1", "d-1"));
        assertEquals("cheese_im:user_security:u-1", RedisKeys.userSecurity("u-1"));
        assertEquals("cheese_im:user_friends:u-1", RedisKeys.userFriends("u-1"));
        assertEquals("cheese_im:user_friend_requests:u-1", RedisKeys.userFriendRequests("u-1"));
        assertEquals("rate:api:fingerprint:42", RedisKeys.apiRateLimit("fingerprint", 42L));
        assertEquals("idem:api:u-1:PUT:/api/test:fingerprint",
                RedisKeys.apiIdempotency("u-1", "PUT", "/api/test", "fingerprint"));
        assertEquals("uc:s:u-1:s:u-1:u-2", RedisKeys.userConvState("u-1", "s:u-1:u-2"));

        String genKey = RedisKeys.deviceRevokeGeneration("u-1", "dev:{1}");
        String sessionsKey = RedisKeys.deviceSessions("u-1", "dev:{1}");
        String genTag = genKey.substring(genKey.indexOf('{'), genKey.indexOf('}') + 1);
        String sessionsTag = sessionsKey.substring(sessionsKey.indexOf('{'), sessionsKey.indexOf('}') + 1);
        assertEquals(genTag, sessionsTag);
        assertEquals(genKey.substring(0, genKey.lastIndexOf(':')),
                sessionsKey.substring(0, sessionsKey.lastIndexOf(':')));
    }
}
