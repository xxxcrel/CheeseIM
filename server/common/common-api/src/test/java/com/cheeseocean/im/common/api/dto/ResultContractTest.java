package com.cheeseocean.im.common.api.dto;

import com.cheeseocean.im.common.api.dto.message.MessageMutationResult;
import com.cheeseocean.im.common.api.dto.message.MessageMutationSyncResult;
import com.cheeseocean.im.common.api.dto.message.SendMessageResp;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.api.media.MediaDownloadGrantResult;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 领域结果类型化工厂与跨进程异常码契约测试。
 *
 * @author xxxcrel
 */
class ResultContractTest {

    @Test
    void sendMessageRespShouldEnforceNonZeroErrorCodeOnRejection() {
        SendMessageResp accepted = SendMessageResp.accepted("cli-1", "srv-1", 1234L);
        assertTrue(accepted.isAccepted());
        assertEquals(0, accepted.getErrorCode());
        assertEquals("cli-1", accepted.getClientMsgId());
        assertEquals("srv-1", accepted.getServerMsgId());
        assertEquals(1234L, accepted.getAcceptedAt());

        SendMessageResp rejected = SendMessageResp.rejected(ErrorCode.SERVICE_MAINTENANCE, "cli-2");
        assertFalse(rejected.isAccepted());
        assertEquals(ErrorCode.SERVICE_MAINTENANCE.getCode(), rejected.getErrorCode());
        assertEquals("cli-2", rejected.getClientMsgId());
        assertNull(rejected.getServerMsgId());
        assertEquals(0L, rejected.getAcceptedAt());

        assertThrows(IllegalArgumentException.class, () -> SendMessageResp.rejected(null));
        assertThrows(IllegalArgumentException.class, () -> SendMessageResp.rejected(ErrorCode.SUCCESS));
        assertThrows(IllegalArgumentException.class, () -> SendMessageResp.rejected(ErrorCode.SUCCESS, "cli-3"));
    }

    @Test
    void messageMutationResultsShouldUseNumericCodesAndRejectZeroOnFailure() {
        MessageMutationResult ok = MessageMutationResult.succeeded(
                "mut-1", "s:u1:u2", "srv-1", "u1", "u1", "u1", "u1", 100L, 200L, "typo");
        assertTrue(ok.isSuccess());
        assertEquals(0, ok.getErrorCode());
        assertEquals("mut-1", ok.getMutationId());

        MessageMutationResult failed = MessageMutationResult.rejected(ErrorCode.MESSAGE_REVOKE_WINDOW_EXPIRED);
        assertFalse(failed.isSuccess());
        assertEquals(ErrorCode.MESSAGE_REVOKE_WINDOW_EXPIRED.getCode(), failed.getErrorCode());

        assertThrows(IllegalArgumentException.class, () -> MessageMutationResult.rejected(null));
        assertThrows(IllegalArgumentException.class, () -> MessageMutationResult.rejected(ErrorCode.SUCCESS));

        MessageMutationSyncResult syncOk = MessageMutationSyncResult.succeeded(List.of(ok), 100L, "mut-1", true);
        assertTrue(syncOk.isSuccess());
        assertEquals(0, syncOk.getErrorCode());
        assertEquals(1, syncOk.getMutations().size());
        assertTrue(syncOk.isHasMore());

        MessageMutationSyncResult syncFailed = MessageMutationSyncResult.rejected(ErrorCode.CONVERSATION_ACCESS_DENIED);
        assertFalse(syncFailed.isSuccess());
        assertEquals(ErrorCode.CONVERSATION_ACCESS_DENIED.getCode(), syncFailed.getErrorCode());

        assertThrows(IllegalArgumentException.class, () -> MessageMutationSyncResult.rejected(null));
        assertThrows(IllegalArgumentException.class, () -> MessageMutationSyncResult.rejected(ErrorCode.SUCCESS));
    }

    @Test
    void mediaDownloadGrantResultShouldEnforceNonZeroCodeAndNoUrlOnRejection() {
        MediaDownloadGrantResult allowed = MediaDownloadGrantResult.allowed(
                "med_1", "https://cdn.example/med_1", Map.of("X-Test", "1"), 999L);
        assertTrue(allowed.isAllowed());
        assertNull(allowed.getErrorCode());
        assertEquals("https://cdn.example/med_1", allowed.getDownloadUrl());

        MediaDownloadGrantResult denied = MediaDownloadGrantResult.rejected("med_2", ErrorCode.MEDIA_STORAGE_ERROR);
        assertFalse(denied.isAllowed());
        assertEquals(ErrorCode.MEDIA_STORAGE_ERROR.getCode(), denied.getErrorCode());
        assertNull(denied.getDownloadUrl());
        assertTrue(denied.getHeaders().isEmpty());
        assertEquals(0L, denied.getExpiresAtMs());

        assertThrows(IllegalArgumentException.class, () -> MediaDownloadGrantResult.rejected("med_3", null));
        assertThrows(IllegalArgumentException.class, () -> MediaDownloadGrantResult.rejected("med_3", ErrorCode.SUCCESS));
    }

    @Test
    void businessExceptionShouldPreserveErrorCodeAcrossSerialization() throws Exception {
        BusinessException original = new BusinessException(ErrorCode.GROUP_PERMISSION_DENIED);
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ObjectOutputStream oos = new ObjectOutputStream(baos)) {
            oos.writeObject(original);
        }
        try (ObjectInputStream ois = new ObjectInputStream(new ByteArrayInputStream(baos.toByteArray()))) {
            BusinessException deserialized = (BusinessException) ois.readObject();
            assertEquals(ErrorCode.GROUP_PERMISSION_DENIED, deserialized.getErrorCode());
        }
    }
}
