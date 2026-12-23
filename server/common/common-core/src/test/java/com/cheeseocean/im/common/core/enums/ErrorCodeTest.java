package com.cheeseocean.im.common.core.enums;

import com.cheeseocean.im.common.api.enums.ErrorAction;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * @author xxxcrel
 */
class ErrorCodeTest {

    @Test
    void fromCodeShouldResolveMessageSendFailedErrorCode() {
        assertEquals(ErrorCode.MSG_SEND_FAILED, ErrorCode.fromCode(ErrorCode.MSG_SEND_FAILED.getCode()));
    }

    @Test
    void fromCodeShouldRejectUnknownErrorCode() {
        assertThrows(IllegalArgumentException.class, () -> ErrorCode.fromCode(999999));
    }

    @Test
    void safeLookupShouldReturnEmptyAndUnknownActionForUnknownCode() {
        assertEquals(Optional.of(ErrorCode.SERVICE_MAINTENANCE), ErrorCode.findByCode(1901));
        assertTrue(ErrorCode.findByCode(999999).isEmpty());
        assertEquals(ErrorAction.UNKNOWN, ErrorCode.actionOf(999999));
    }
}
