package com.cheeseocean.im.postdesk.controller;

import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.postdesk.exception.ApiAuthenticationException;
import com.cheeseocean.im.postdesk.exception.ApiAuthorizationException;
import com.cheeseocean.im.postdesk.exception.ApiExceptionHandler;
import com.cheeseocean.im.postdesk.exception.HttpErrorMapper;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 验证 {@link HttpErrorMapper} 与 {@link ApiExceptionHandler} 的契约映射、字段校验脱敏与关联 ID 约束。
 *
 * @author xxxcrel
 */
class ApiExceptionHandlerTest {

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.standaloneSetup(new DummyController())
                .setControllerAdvice(new ApiExceptionHandler())
                .build();
    }

    @Test
    void httpErrorMapperShouldMapEveryNonZeroErrorCodeWithoutZeroOrNullLeak() {
        for (ErrorCode code : ErrorCode.values()) {
            if (code == ErrorCode.SUCCESS) {
                continue;
            }
            HttpStatus status = HttpErrorMapper.mapStatus(code);
            assertTrue(status.is4xxClientError() || status.is5xxServerError(),
                    () -> "Expected error status for " + code);
            var response = HttpErrorMapper.toResponse(code, new MockHttpServletRequest());
            assertEquals(status, response.getStatusCode());
            assertEquals(code.getCode(), response.getBody().getCode());
        }

        var fromZero = HttpErrorMapper.toResponse(ErrorCode.SUCCESS, new MockHttpServletRequest());
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, fromZero.getStatusCode());
        assertEquals(ErrorCode.INTERNAL_ERROR.getCode(), fromZero.getBody().getCode());

        var fromNull = HttpErrorMapper.toResponse(null, new MockHttpServletRequest());
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, fromNull.getStatusCode());
        assertEquals(ErrorCode.INTERNAL_ERROR.getCode(), fromNull.getBody().getCode());
    }

    @Test
    void requestIdShouldReuseValidHeaderAndSanitizeInvalidOrOverlongHeader() {
        MockHttpServletRequest validReq = new MockHttpServletRequest();
        validReq.addHeader(HttpErrorMapper.REQUEST_ID_HEADER, "r-42_trace:1");
        assertEquals("r-42_trace:1", HttpErrorMapper.resolveRequestId(validReq));

        MockHttpServletRequest badChars = new MockHttpServletRequest();
        badChars.addHeader(HttpErrorMapper.REQUEST_ID_HEADER, "bad<script>\nvalue");
        String sanitized = HttpErrorMapper.resolveRequestId(badChars);
        assertNotEquals("bad<script>\nvalue", sanitized);
        assertTrue(sanitized.matches("^[A-Za-z0-9._:-]{1,64}$"));

        MockHttpServletRequest tooLong = new MockHttpServletRequest();
        tooLong.addHeader(HttpErrorMapper.REQUEST_ID_HEADER, "a".repeat(65));
        String regenerated = HttpErrorMapper.resolveRequestId(tooLong);
        assertTrue(regenerated.length() <= 64);
    }

    @Test
    void validationAndTypeMismatchShouldReturn1001WithStableFieldReasonsAndNoRejectedValue() throws Exception {
        mockMvc.perform(post("/api/test/validate")
                        .header("X-Request-Id", "r-42")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"groupId\":\"\",\"limit\":999}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(1001))
                .andExpect(jsonPath("$.message").value("Invalid request parameters."))
                .andExpect(jsonPath("$.requestId").value("r-42"))
                .andExpect(jsonPath("$.fieldErrors.length()").value(2))
                .andExpect(content().string(not(containsString("999"))))
                .andExpect(content().string(not(containsString("rejectedValue"))));

        mockMvc.perform(get("/api/test/type-mismatch")
                        .param("limit", "secret-user-input"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(1001))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("limit"))
                .andExpect(jsonPath("$.fieldErrors[0].code").value("TYPE_MISMATCH"))
                .andExpect(content().string(not(containsString("secret-user-input"))));
    }

    @Test
    void illegalStateNpeRuntimeAndCheckedExceptionsShouldNotLeakMessages() throws Exception {
        for (String path : new String[]{"/api/auth/boom", "/api/test/npe", "/api/test/runtime", "/api/test/checked"}) {
            mockMvc.perform(get(path))
                    .andExpect(status().isInternalServerError())
                    .andExpect(jsonPath("$.code").value(1005))
                    .andExpect(jsonPath("$.message").value("Internal server error."))
                    .andExpect(jsonPath("$.requestId").isNotEmpty())
                    .andExpect(content().string(not(containsString("SENSITIVE_SECRET"))));
        }
    }

    @Test
    void authAndAuthzExceptionsShouldMapToContractCodesWithoutRawMessage() throws Exception {
        mockMvc.perform(get("/api/test/auth-token"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(1003))
                .andExpect(content().string(not(containsString("raw-token-detail"))));

        mockMvc.perform(get("/api/test/auth-failed"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(1009))
                .andExpect(content().string(not(containsString("raw-secret-detail"))));

        mockMvc.perform(get("/api/test/authz"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(1012))
                .andExpect(content().string(not(containsString("raw-acl-detail"))));

        mockMvc.perform(get("/api/test/revoke-expired"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(1501))
                .andExpect(content().string(not(containsString("internal-revoke-text"))));
    }

    @RestController
    @RequestMapping("/api")
    static class DummyController {

        @PostMapping("/test/validate")
        void validate(@RequestBody @Valid DummyPayload payload) {
        }

        @GetMapping("/test/type-mismatch")
        void typeMismatch(@RequestParam("limit") int limit) {
        }

        @GetMapping("/auth/boom")
        void illegalState() {
            throw new IllegalStateException("SENSITIVE_SECRET");
        }

        @GetMapping("/test/npe")
        void npe() {
            throw new NullPointerException("SENSITIVE_SECRET");
        }

        @GetMapping("/test/runtime")
        void runtime() {
            throw new RuntimeException("SENSITIVE_SECRET");
        }

        @GetMapping("/test/checked")
        void checked() throws Exception {
            throw new Exception("SENSITIVE_SECRET");
        }

        @GetMapping("/test/auth-token")
        void authToken() {
            throw new ApiAuthenticationException(ErrorCode.TOKEN_INVALID, "raw-token-detail");
        }

        @GetMapping("/test/auth-failed")
        void authFailed() {
            throw new ApiAuthenticationException(ErrorCode.AUTHENTICATION_FAILED, "raw-secret-detail");
        }

        @GetMapping("/test/authz")
        void authz() {
            throw new ApiAuthorizationException(ErrorCode.ACCESS_DENIED, "raw-acl-detail");
        }

        @GetMapping("/test/revoke-expired")
        void revokeExpired() {
            throw new BusinessException(ErrorCode.MESSAGE_REVOKE_WINDOW_EXPIRED, "internal-revoke-text");
        }
    }

    static class DummyPayload {
        @NotBlank
        private String groupId;

        @NotNull
        @Min(1)
        @Max(100)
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
