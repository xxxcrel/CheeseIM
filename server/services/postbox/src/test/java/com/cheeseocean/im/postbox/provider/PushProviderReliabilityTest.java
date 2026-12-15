package com.cheeseocean.im.postbox.provider;

import com.cheeseocean.im.common.api.enums.PlatformType;
import com.cheeseocean.im.postbox.entity.PushMessage;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestClient;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 验证华为 OAuth 令牌 CAS 失效防并发误清，以及小米 20301 无效 regId 终态归类。
 *
 * @author xxxcrel
 */
class PushProviderReliabilityTest {

    @Test
    @SuppressWarnings({"rawtypes", "unchecked"})
    void huaweiExpiredTokenShouldOnlyInvalidateMatchingToken() {
        RestClient restClient = mock(RestClient.class);
        RestClient.RequestBodyUriSpec uriSpec = mock(RestClient.RequestBodyUriSpec.class);
        RestClient.RequestBodySpec bodySpec = mock(RestClient.RequestBodySpec.class);
        RestClient.ResponseSpec responseSpec = mock(RestClient.ResponseSpec.class);
        when(restClient.post()).thenReturn(uriSpec);
        when(uriSpec.uri(anyString())).thenReturn(bodySpec);
        when(bodySpec.contentType(any(MediaType.class))).thenReturn(bodySpec);
        when(bodySpec.headers(any())).thenReturn(bodySpec);
        when(bodySpec.body(any(Object.class))).thenReturn(bodySpec);
        when(bodySpec.retrieve()).thenReturn(responseSpec);

        HuaweiPushProvider provider = new HuaweiPushProvider(restClient, new ObjectMapper());
        ReflectionTestUtils.setField(provider, "enabled", true);
        ReflectionTestUtils.setField(provider, "appId", "app-1");
        ReflectionTestUtils.setField(provider, "appSecret", "secret-1");
        ReflectionTestUtils.setField(provider, "pushUrl", "https://push.example/v1");
        ReflectionTestUtils.setField(provider, "accessToken", "token-old");
        ReflectionTestUtils.setField(provider, "tokenExpireTime", System.currentTimeMillis() + 60_000L);

        // 模拟发送途中并发线程已将缓存刷新为 token-new，此时 80200003 不得误清 token-new。
        when(responseSpec.toEntity(String.class)).thenAnswer(inv -> {
            ReflectionTestUtils.setField(provider, "accessToken", "token-new");
            return new ResponseEntity<>("{\"code\":\"80200003\",\"msg\":\"Illegal tokens\"}", HttpStatus.OK);
        });

        PushMessage msg = new PushMessage("u1", "hi", "body");
        msg.setPlatformID(PlatformType.ANDROID.getCode());
        msg.setDeviceToken("hw-tok-1");
        PushProvider.PushResult result = provider.sendPush(msg);

        assertFalse(result.isSuccess());
        assertTrue(result.isRetryable());
        assertEquals("token-new", ReflectionTestUtils.getField(provider, "accessToken"));
    }

    @Test
    @SuppressWarnings({"rawtypes", "unchecked"})
    void xiaomi20301ShouldBeTerminalAndPreserveErrorCodeForTokenEviction() {
        RestClient restClient = mock(RestClient.class);
        RestClient.RequestBodyUriSpec uriSpec = mock(RestClient.RequestBodyUriSpec.class);
        RestClient.RequestBodySpec bodySpec = mock(RestClient.RequestBodySpec.class);
        RestClient.ResponseSpec responseSpec = mock(RestClient.ResponseSpec.class);
        when(restClient.post()).thenReturn(uriSpec);
        when(uriSpec.uri(anyString())).thenReturn(bodySpec);
        when(bodySpec.contentType(any(MediaType.class))).thenReturn(bodySpec);
        when(bodySpec.header(anyString(), anyString())).thenReturn(bodySpec);
        when(bodySpec.body(any(Object.class))).thenReturn(bodySpec);
        when(bodySpec.retrieve()).thenReturn(responseSpec);

        AtomicInteger calls = new AtomicInteger();
        when(responseSpec.toEntity(String.class)).thenAnswer(inv -> {
            int n = calls.incrementAndGet();
            if (n == 1) {
                return new ResponseEntity<>(
                        "{\"result\":\"error\",\"code\":20301,\"description\":\"invalid regid\"}", HttpStatus.OK);
            }
            return new ResponseEntity<>(
                    "{\"result\":\"error\",\"code\":20302,\"description\":\"quota exceeded\"}", HttpStatus.OK);
        });

        XiaomiPushProvider provider = new XiaomiPushProvider(restClient, new ObjectMapper());
        ReflectionTestUtils.setField(provider, "enabled", true);
        ReflectionTestUtils.setField(provider, "appSecret", "mi-secret");
        ReflectionTestUtils.setField(provider, "packageName", "com.cheeseim.app");
        ReflectionTestUtils.setField(provider, "pushUrl", "https://mi.example/v3/message/regid");

        PushMessage msg = new PushMessage("u1", "hi", "body");
        msg.setPlatformID(PlatformType.ANDROID.getCode());
        msg.setDeviceToken("mi-tok-1");

        PushProvider.PushResult invalidRegId = provider.sendPush(msg);
        assertFalse(invalidRegId.isSuccess());
        assertFalse(invalidRegId.isRetryable());
        assertTrue(invalidRegId.getErrorMessage().contains("20301"));

        PushProvider.PushResult quotaExceeded = provider.sendPush(msg);
        assertFalse(quotaExceeded.isSuccess());
        assertTrue(quotaExceeded.isRetryable());
    }
}
