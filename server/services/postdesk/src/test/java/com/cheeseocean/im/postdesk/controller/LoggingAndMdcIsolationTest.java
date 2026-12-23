package com.cheeseocean.im.postdesk.controller;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.postdesk.exception.ApiAuthenticationException;
import com.cheeseocean.im.postdesk.exception.ApiExceptionHandler;
import com.cheeseocean.im.postdesk.exception.HttpErrorMapper;
import com.cheeseocean.im.postdesk.filter.RequestIdMdcFilter;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * T10 验收：验证认证、校验、绑定、签名 URL 与嵌套异常中的敏感标记不进入 HTTP 响应与日志，
 * 且并发请求下的 {@code requestId} MDC 与日志关联互不串扰并在退出路径恢复上下文。
 *
 * @author xxxcrel
 */
class LoggingAndMdcIsolationTest {

    private Logger postdeskLogger;
    private Level originalLevel;
    private ListAppender<ILoggingEvent> appender;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        postdeskLogger = (Logger) CommonLoggers.POSTDESK;
        originalLevel = postdeskLogger.getLevel();
        postdeskLogger.setLevel(Level.DEBUG);
        appender = new ListAppender<>();
        appender.start();
        postdeskLogger.addAppender(appender);

        mockMvc = MockMvcBuilders.standaloneSetup(new SensitiveController())
                .setControllerAdvice(new ApiExceptionHandler())
                .build();
    }

    @AfterEach
    void tearDown() {
        postdeskLogger.detachAppender(appender);
        postdeskLogger.setLevel(originalLevel);
        MDC.clear();
    }

    @Test
    void authValidationAndNestedSignedUrlExceptionsShouldNotLeakSensitiveMarkersIntoLogsOrResponses() throws Exception {
        MvcResult authRes = mockMvc.perform(get("/api/t10/auth")
                        .header("X-Request-Id", "req-t10-auth")
                        .header("Authorization", "Bearer SENSITIVE_AUTH_TOKEN_MARK"))
                .andExpect(status().isUnauthorized())
                .andReturn();

        MvcResult valRes = mockMvc.perform(post("/api/t10/validate")
                        .header("X-Request-Id", "req-t10-val")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"groupId\":\"SENSITIVE_VALIDATION_MARK\",\"limit\":999}"))
                .andExpect(status().isBadRequest())
                .andReturn();

        MvcResult bindRes = mockMvc.perform(get("/api/t10/bind")
                        .header("X-Request-Id", "req-t10-bind")
                        .param("limit", "SENSITIVE_BIND_MARK"))
                .andExpect(status().isBadRequest())
                .andReturn();

        MvcResult nestedRes = mockMvc.perform(get("/api/t10/nested")
                        .header("X-Request-Id", "req-t10-nested"))
                .andExpect(status().isInternalServerError())
                .andReturn();

        List<String> responses = List.of(
                authRes.getResponse().getContentAsString(),
                valRes.getResponse().getContentAsString(),
                bindRes.getResponse().getContentAsString(),
                nestedRes.getResponse().getContentAsString());

        String[] sensitiveMarkers = {
                "SENSITIVE_AUTH_TOKEN_MARK",
                "SENSITIVE_VALIDATION_MARK",
                "SENSITIVE_BIND_MARK",
                "SENSITIVE_OUTER_MARK",
                "SENSITIVE_SIGNED_URL_MARK",
                "X-Amz-Signature",
                "rejectedValue"
        };

        for (String responseBody : responses) {
            for (String marker : sensitiveMarkers) {
                assertFalse(responseBody.contains(marker),
                        () -> "Response leaked marker " + marker + ": " + responseBody);
            }
        }

        List<ILoggingEvent> events = new ArrayList<>(appender.list);
        long errorCount = events.stream().filter(e -> e.getLevel() == Level.ERROR).count();
        assertEquals(1L, errorCount, "Unhandled nested exception must emit exactly one ERROR log");

        for (ILoggingEvent event : events) {
            String fullRendered = renderEvent(event);
            for (String marker : sensitiveMarkers) {
                assertFalse(fullRendered.contains(marker),
                        () -> "Log leaked marker " + marker + ": " + fullRendered);
            }
        }
        assertTrue(events.stream().anyMatch(e ->
                e.getLevel() == Level.ERROR && e.getFormattedMessage().contains("req-t10-nested")));
        assertTrue(events.stream().anyMatch(e ->
                e.getLevel() == Level.DEBUG && e.getFormattedMessage().contains("req-t10-auth")));
    }

    @Test
    void requestIdMdcFilterShouldRestorePreviousMdcOnNormalAndExceptionExitAcrossConcurrentRequests()
            throws Exception {
        RequestIdMdcFilter filter = new RequestIdMdcFilter();
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Callable<Void>> tasks = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                final int idx = i;
                tasks.add(() -> {
                    String expectedReqId = "req-concurrent-" + idx;
                    String prior = "prior-" + idx;
                    MDC.put(RequestIdMdcFilter.MDC_REQUEST_ID_KEY, prior);
                    try {
                        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/im/test");
                        req.addHeader(HttpErrorMapper.REQUEST_ID_HEADER, expectedReqId);
                        MockHttpServletResponse resp = new MockHttpServletResponse();
                        if (idx % 2 == 0) {
                            filter.doFilter(req, resp, new MockFilterChain() {
                                @Override
                                public void doFilter(
                                        jakarta.servlet.ServletRequest request,
                                        jakarta.servlet.ServletResponse response) {
                                    assertEquals(expectedReqId, MDC.get(RequestIdMdcFilter.MDC_REQUEST_ID_KEY));
                                }
                            });
                        } else {
                            assertThrows(IllegalStateException.class, () ->
                                    filter.doFilter(req, resp, (r, s) -> {
                                        assertEquals(expectedReqId, MDC.get(RequestIdMdcFilter.MDC_REQUEST_ID_KEY));
                                        throw new IllegalStateException("SENSITIVE_BOOM");
                                    }));
                        }
                        assertEquals(prior, MDC.get(RequestIdMdcFilter.MDC_REQUEST_ID_KEY));
                    } finally {
                        MDC.remove(RequestIdMdcFilter.MDC_REQUEST_ID_KEY);
                    }
                    assertNull(MDC.get(RequestIdMdcFilter.MDC_REQUEST_ID_KEY));
                    return null;
                });
            }
            for (Future<Void> f : pool.invokeAll(tasks)) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private static String renderEvent(ILoggingEvent event) {
        StringBuilder sb = new StringBuilder(event.getFormattedMessage());
        IThrowableProxy proxy = event.getThrowableProxy();
        while (proxy != null) {
            sb.append(' ').append(proxy.getClassName()).append(':').append(proxy.getMessage());
            for (IThrowableProxy suppressed : proxy.getSuppressed()) {
                sb.append(' ').append(suppressed.getClassName()).append(':').append(suppressed.getMessage());
            }
            proxy = proxy.getCause();
        }
        return sb.toString();
    }

    @RestController
    @RequestMapping("/api/t10")
    static class SensitiveController {

        @GetMapping("/auth")
        void auth() {
            throw new ApiAuthenticationException(ErrorCode.TOKEN_INVALID, "SENSITIVE_AUTH_TOKEN_MARK");
        }

        @PostMapping("/validate")
        void validate(@RequestBody @Valid Payload payload) {
        }

        @GetMapping("/bind")
        void bind(@RequestParam("limit") int limit) {
        }

        @GetMapping("/nested")
        void nested() {
            IllegalStateException inner = new IllegalStateException(
                    "https://minio.local/bucket/file?X-Amz-Signature=SENSITIVE_SIGNED_URL_MARK");
            throw new RuntimeException("SENSITIVE_OUTER_MARK", inner);
        }
    }

    static class Payload {
        @NotBlank
        private String groupId;

        @NotNull
        @Min(1)
        @Max(10)
        private Integer limit;

        public String getGroupId() {
            return groupId;
        }

        public void setGroupId(String groupId) {
            this.groupId = groupId;
        }

        public Integer getLimit() {
            return limit;
        }

        public void setLimit(Integer limit) {
            this.limit = limit;
        }
    }
}
