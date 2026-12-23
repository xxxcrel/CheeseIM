package com.cheeseocean.im.postbox.provider;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import com.cheeseocean.im.common.api.enums.PlatformType;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.postbox.entity.PushMessage;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestClient;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * T10 验收：验证离线推送供应商异常中的凭据、URL、设备 Token 与嵌套错误原文不进入日志与 {@code PushResult}。
 *
 * @author xxxcrel
 */
class PushLoggingSanitizationTest {

    private Logger postboxLogger;
    private Level originalLevel;
    private ListAppender<ILoggingEvent> appender;

    @BeforeEach
    void setUp() {
        postboxLogger = (Logger) CommonLoggers.POSTBOX;
        originalLevel = postboxLogger.getLevel();
        postboxLogger.setLevel(Level.DEBUG);
        appender = new ListAppender<>();
        appender.start();
        postboxLogger.addAppender(appender);
    }

    @AfterEach
    void tearDown() {
        postboxLogger.detachAppender(appender);
        postboxLogger.setLevel(originalLevel);
    }

    @Test
    @SuppressWarnings({"rawtypes", "unchecked"})
    void providerExceptionsShouldNotLeakRawUrlCredentialsOrDeviceTokenIntoLogsOrPushResult() {
        RestClient restClient = mock(RestClient.class);
        RestClient.RequestBodyUriSpec uriSpec = mock(RestClient.RequestBodyUriSpec.class);
        RestClient.RequestBodySpec bodySpec = mock(RestClient.RequestBodySpec.class);
        when(restClient.post()).thenReturn(uriSpec);
        when(uriSpec.uri(anyString())).thenReturn(bodySpec);
        when(bodySpec.contentType(any(MediaType.class))).thenReturn(bodySpec);
        when(bodySpec.header(anyString(), anyString())).thenReturn(bodySpec);
        when(bodySpec.body(any(Object.class))).thenReturn(bodySpec);
        when(bodySpec.retrieve()).thenThrow(new RuntimeException(
                "https://push.vendor/send?secret=SENSITIVE_PUSH_SECRET_MARK",
                new IllegalStateException("SENSITIVE_NESTED_PUSH_MARK")));

        XiaomiPushProvider provider = new XiaomiPushProvider(restClient, new ObjectMapper());
        ReflectionTestUtils.setField(provider, "enabled", true);
        ReflectionTestUtils.setField(provider, "appSecret", "SENSITIVE_APP_SECRET_MARK");
        ReflectionTestUtils.setField(provider, "packageName", "com.cheeseim.app");
        ReflectionTestUtils.setField(provider, "pushUrl", "https://push.vendor/send");

        PushMessage msg = new PushMessage("u1", "SENSITIVE_TITLE", "SENSITIVE_BODY");
        msg.setPlatformID(PlatformType.ANDROID.getCode());
        msg.setDeviceToken("SENSITIVE_DEVICE_TOKEN_987654");

        PushProvider.PushResult result = provider.sendPush(msg);

        assertFalse(result.isSuccess());
        assertFalse(result.getErrorMessage().contains("SENSITIVE_PUSH_SECRET_MARK"));
        assertFalse(result.getErrorMessage().contains("SENSITIVE_NESTED_PUSH_MARK"));
        assertFalse(result.getErrorMessage().contains("SENSITIVE_APP_SECRET_MARK"));

        for (ILoggingEvent event : appender.list) {
            String rendered = renderEvent(event);
            assertFalse(rendered.contains("SENSITIVE_PUSH_SECRET_MARK"), rendered);
            assertFalse(rendered.contains("SENSITIVE_NESTED_PUSH_MARK"), rendered);
            assertFalse(rendered.contains("SENSITIVE_APP_SECRET_MARK"), rendered);
            assertFalse(rendered.contains("SENSITIVE_DEVICE_TOKEN_987654"), rendered);
            assertFalse(rendered.contains("SENSITIVE_BODY"), rendered);
        }
    }

    private static String renderEvent(ILoggingEvent event) {
        StringBuilder sb = new StringBuilder(event.getFormattedMessage());
        IThrowableProxy proxy = event.getThrowableProxy();
        while (proxy != null) {
            sb.append(' ').append(proxy.getClassName()).append(':').append(proxy.getMessage());
            proxy = proxy.getCause();
        }
        return sb.toString();
    }
}
