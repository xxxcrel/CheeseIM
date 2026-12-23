package com.cheeseocean.im.common.api.enums;

import com.cheeseocean.im.common.api.exception.BusinessException;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 公共错误码与动作契约单元测试。
 *
 * @author xxxcrel
 */
class ErrorCodeContractTest {

    @Test
    void errorCodesShouldHaveUniqueNumericCodesAndNonNullActions() {
        Set<Integer> seenCodes = new HashSet<>();
        for (ErrorCode value : ErrorCode.values()) {
            assertTrue(seenCodes.add(value.getCode()), () -> "Duplicate ErrorCode numeric code: " + value.getCode());
            assertNotNull(value.getAction(), () -> "Null ErrorAction for " + value.name());
            assertNotNull(value.getDesc(), () -> "Null desc for " + value.name());
            assertFalse(value.getDesc().isBlank(), () -> "Blank desc for " + value.name());
            assertEquals(value, ErrorCode.fromCode(value.getCode()));
            assertEquals(Optional.of(value), ErrorCode.findByCode(value.getCode()));
            assertEquals(value.getAction(), ErrorCode.actionOf(value.getCode()));
        }
    }

    @Test
    void errorActionShouldSupportStrictAndSafeCodeLookup() {
        assertEquals(ErrorAction.NONE, ErrorAction.fromCode(0));
        assertEquals(ErrorAction.REJECT, ErrorAction.fromCode(1));
        assertEquals(ErrorAction.BACKOFF, ErrorAction.fromCode(2));
        assertEquals(ErrorAction.REAUTHENTICATE, ErrorAction.fromCode(3));
        assertEquals(ErrorAction.RECONNECT, ErrorAction.fromCode(4));
        assertEquals(ErrorAction.RESYNC, ErrorAction.fromCode(5));
        assertEquals(ErrorAction.UNKNOWN, ErrorAction.fromCode(6));

        assertThrows(IllegalArgumentException.class, () -> ErrorAction.fromCode(99));
        assertEquals(ErrorAction.UNKNOWN, ErrorAction.fromCodeOrUnknown(99));
        assertEquals(ErrorAction.BACKOFF, ErrorAction.fromCodeOrUnknown(2));
    }

    @Test
    void errorCodeShouldSupportStrictAndSafeLookupForKnownAndUnknownCodes() {
        assertEquals(ErrorCode.SUCCESS, ErrorCode.fromCode(0));
        assertEquals(ErrorAction.NONE, ErrorCode.SUCCESS.getAction());
        assertEquals(ErrorCode.TOKEN_INVALID, ErrorCode.fromCode(1003));
        assertEquals(ErrorAction.REAUTHENTICATE, ErrorCode.TOKEN_INVALID.getAction());
        assertEquals(ErrorCode.ACCESS_DENIED, ErrorCode.fromCode(1012));
        assertEquals(ErrorAction.REJECT, ErrorCode.ACCESS_DENIED.getAction());
        assertEquals(ErrorCode.REQUEST_ALREADY_SUBMITTED, ErrorCode.fromCode(1013));
        assertEquals(ErrorAction.UNKNOWN, ErrorCode.REQUEST_ALREADY_SUBMITTED.getAction());
        assertEquals(ErrorCode.MESSAGE_REVOKE_WINDOW_EXPIRED, ErrorCode.fromCode(1501));
        assertEquals(ErrorCode.MESSAGE_NOT_FOUND, ErrorCode.fromCode(1502));
        assertEquals(ErrorCode.MESSAGE_REVOKE_FORBIDDEN, ErrorCode.fromCode(1503));
        assertEquals(ErrorCode.MESSAGE_MUTATION_CONFLICT, ErrorCode.fromCode(1504));
        assertEquals(ErrorAction.BACKOFF, ErrorCode.MESSAGE_MUTATION_CONFLICT.getAction());
        assertEquals(ErrorCode.CONNECTION_NOT_AUTHENTICATED, ErrorCode.fromCode(1701));
        assertEquals(ErrorAction.RECONNECT, ErrorCode.CONNECTION_NOT_AUTHENTICATED.getAction());
        assertEquals(ErrorCode.FRAME_TOO_LARGE, ErrorCode.fromCode(1702));
        assertEquals(ErrorCode.NODE_DRAINING, ErrorCode.fromCode(1703));
        assertEquals(ErrorAction.RECONNECT, ErrorCode.NODE_DRAINING.getAction());
        assertEquals(ErrorCode.SERVICE_MAINTENANCE, ErrorCode.fromCode(1901));
        assertEquals(ErrorAction.BACKOFF, ErrorCode.SERVICE_MAINTENANCE.getAction());
        assertEquals(ErrorCode.SERVICE_UNAVAILABLE, ErrorCode.fromCode(1902));
        assertEquals(ErrorAction.BACKOFF, ErrorCode.SERVICE_UNAVAILABLE.getAction());

        assertThrows(IllegalArgumentException.class, () -> ErrorCode.fromCode(999999));
        assertTrue(ErrorCode.findByCode(999999).isEmpty());
        assertEquals(ErrorAction.UNKNOWN, ErrorCode.actionOf(999999));
    }

    @Test
    void businessExceptionShouldFallbackNullErrorCodeToInternalError() {
        BusinessException nullCodeOnly = new BusinessException(null);
        assertEquals(ErrorCode.INTERNAL_ERROR, nullCodeOnly.getErrorCode());
        assertEquals(ErrorCode.INTERNAL_ERROR.getDesc(), nullCodeOnly.getMessage());

        BusinessException nullCodeWithMessage = new BusinessException(null, "custom reason");
        assertEquals(ErrorCode.INTERNAL_ERROR, nullCodeWithMessage.getErrorCode());
        assertEquals("custom reason", nullCodeWithMessage.getMessage());

        BusinessException blankMessage = new BusinessException(ErrorCode.ACCESS_DENIED, "   ");
        assertEquals(ErrorCode.ACCESS_DENIED, blankMessage.getErrorCode());
        assertEquals(ErrorCode.ACCESS_DENIED.getDesc(), blankMessage.getMessage());
    }
}
