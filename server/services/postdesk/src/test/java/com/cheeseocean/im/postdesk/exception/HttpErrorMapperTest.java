package com.cheeseocean.im.postdesk.exception;

import com.cheeseocean.im.common.api.enums.ErrorCode;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * {@link HttpErrorMapper} 门禁测试，确保全量 {@link ErrorCode} 的 HTTP 状态映射完整且契约一致。
 *
 * @author xxxcrel
 */
class HttpErrorMapperTest {

    @Test
    void everyErrorCodeShouldHaveExplicitHttpStatusMapping() {
        for (ErrorCode code : ErrorCode.values()) {
            HttpStatus status = HttpErrorMapper.mapStatus(code);
            assertNotNull(status, "HTTP status must not be null for " + code.name());
            if (code != ErrorCode.SUCCESS && code != ErrorCode.INTERNAL_ERROR) {
                assertNotEquals(HttpStatus.INTERNAL_SERVER_ERROR, status,
                        "Non-internal error code must not fall back to 500: " + code.name());
            }
        }
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, HttpErrorMapper.mapStatus(null));
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, HttpErrorMapper.mapStatus(ErrorCode.SUCCESS));
    }
}
