package com.cheeseocean.im.postmaster.mutation;

import com.cheeseocean.im.common.api.business.domain.Group;
import com.cheeseocean.im.common.api.dto.conversation.MemberVersionRange;
import com.cheeseocean.im.common.api.dto.message.MessageMutationResult;
import com.cheeseocean.im.common.api.dto.message.MessageMutationSyncResult;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.permission.ConversationPermissionService;
import com.cheeseocean.im.common.api.permission.PermissionCheckResult;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.history.model.MessageIdMapping;
import com.cheeseocean.im.common.core.history.model.MessageMutation;
import com.cheeseocean.im.postmaster.service.GroupMembershipFacade;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * T4/T8 撤回与增量同步错误码映射单元测试。
 *
 * @author xxxcrel
 */
class MessageMutationServiceImplTest {

    @Test
    void revokeShouldReturnDistinctNumericErrorCodesAcrossFailureModes() {
        MessageHistoryRepository historyRepo = mock(MessageHistoryRepository.class);
        GroupMembershipFacade membership = mock(GroupMembershipFacade.class);
        ConversationPermissionService permissionService = mock(ConversationPermissionService.class);

        MessageMutationServiceImpl service = new MessageMutationServiceImpl(
                historyRepo, 120L, membership);

        // 1. 参数缺失 -> 1001
        MessageMutationResult invalid = service.revoke(" ", "s:u1:u2", "srv-1", null);
        assertFalse(invalid.isSuccess());
        assertEquals(ErrorCode.INVALID_PARAM.getCode(), invalid.getErrorCode());

        // 2. 权限服务缺失 -> 1902
        MessageMutationResult unavailable = service.revoke("u1", "s:u1:u2", "srv-1", null);
        assertFalse(unavailable.isSuccess());
        assertEquals(ErrorCode.SERVICE_UNAVAILABLE.getCode(), unavailable.getErrorCode());

        // 3. 权限拒绝 -> 1201
        ReflectionTestUtils.setField(service, "conversationPermissionService", permissionService);
        when(permissionService.check(any())).thenReturn(PermissionCheckResult.deny("DENIED", "not member"));
        MessageMutationResult accessDenied = service.revoke("u1", "s:u1:u2", "srv-1", null);
        assertFalse(accessDenied.isSuccess());
        assertEquals(ErrorCode.CONVERSATION_ACCESS_DENIED.getCode(), accessDenied.getErrorCode());

        // 4. 权限通过后消息不存在或跨会话目标 -> 统一 1502（不泄露其他会话信息）
        when(permissionService.check(any())).thenReturn(PermissionCheckResult.allow());
        when(historyRepo.findMappingByServerMessageId("srv-missing")).thenReturn(null);
        MessageMutationResult notFound = service.revoke("u1", "s:u1:u2", "srv-missing", null);
        assertEquals(ErrorCode.MESSAGE_NOT_FOUND.getCode(), notFound.getErrorCode());

        MessageIdMapping otherConvMapping = mapping("srv-other", "s:u1:u3", "u1", System.currentTimeMillis());
        when(historyRepo.findMappingByServerMessageId("srv-other")).thenReturn(otherConvMapping);
        MessageMutationResult crossConv = service.revoke("u1", "s:u1:u2", "srv-other", null);
        assertEquals(ErrorCode.MESSAGE_NOT_FOUND.getCode(), crossConv.getErrorCode());

        // 5. 非本人发送 -> 1503
        MessageIdMapping otherSender = mapping("srv-2", "s:u1:u2", "u2", System.currentTimeMillis());
        when(historyRepo.findMappingByServerMessageId("srv-2")).thenReturn(otherSender);
        MessageMutationResult forbidden = service.revoke("u1", "s:u1:u2", "srv-2", null);
        assertEquals(ErrorCode.MESSAGE_REVOKE_FORBIDDEN.getCode(), forbidden.getErrorCode());

        // 6. 超出撤回时间窗 -> 1501
        MessageIdMapping expired = mapping("srv-3", "s:u1:u2", "u1", System.currentTimeMillis() - 300_000L);
        when(historyRepo.findMappingByServerMessageId("srv-3")).thenReturn(expired);
        MessageMutationResult windowExpired = service.revoke("u1", "s:u1:u2", "srv-3", null);
        assertEquals(ErrorCode.MESSAGE_REVOKE_WINDOW_EXPIRED.getCode(), windowExpired.getErrorCode());

        // 7. 并发写入冲突 -> 1504
        MessageIdMapping valid = mapping("srv-4", "s:u1:u2", "u1", System.currentTimeMillis());
        when(historyRepo.findMappingByServerMessageId("srv-4")).thenReturn(valid);
        when(historyRepo.upsertMutation(any())).thenReturn(null);
        MessageMutationResult conflict = service.revoke("u1", "s:u1:u2", "srv-4", null);
        assertEquals(ErrorCode.MESSAGE_MUTATION_CONFLICT.getCode(), conflict.getErrorCode());
    }

    @Test
    void syncShouldValidatePermissionAndReturnTypedSuccessOrRejection() {
        MessageHistoryRepository historyRepo = mock(MessageHistoryRepository.class);
        GroupMembershipFacade membership = mock(GroupMembershipFacade.class);
        ConversationPermissionService permissionService = mock(ConversationPermissionService.class);

        MessageMutationServiceImpl service = new MessageMutationServiceImpl(
                historyRepo, 120L, membership);
        ReflectionTestUtils.setField(service, "conversationPermissionService", permissionService);

        MessageMutationSyncResult invalid = service.sync("", "s:u1:u2", 0L, null, 20);
        assertFalse(invalid.isSuccess());
        assertEquals(ErrorCode.INVALID_PARAM.getCode(), invalid.getErrorCode());

        doThrow(new RuntimeException("rpc timeout")).when(permissionService).check(any());
        MessageMutationSyncResult rpcDown = service.sync("u1", "s:u1:u2", 0L, null, 20);
        assertFalse(rpcDown.isSuccess());
        assertEquals(ErrorCode.SERVICE_UNAVAILABLE.getCode(), rpcDown.getErrorCode());

        doReturn(PermissionCheckResult.allow()).when(permissionService).check(any());
        MessageMutation doc = new MessageMutation();
        doc.setId("srv-1:REVOKED");
        doc.setConversationId("s:u1:u2");
        doc.setServerMsgId("srv-1");
        doc.setOperatorUserId("u1");
        doc.setTargetSenderId("u1");
        doc.setMutationVersion(100L);
        doc.setCreatedAt(Instant.ofEpochMilli(500L));
        when(historyRepo.findMutationsAfterAuthorized(eq("s:u1:u2"), any(), any(), anyInt(), eq(0L), eq(null)))
                .thenReturn(new MessageHistoryRepository.MutationScanSlice(
                        List.of(doc), Instant.ofEpochMilli(500L), "srv-1:REVOKED", false));

        MessageMutationSyncResult ok = service.sync("u1", "s:u1:u2", 0L, null, 20);
        assertTrue(ok.isSuccess());
        assertEquals(0, ok.getErrorCode());
        assertEquals(1, ok.getMutations().size());
        assertEquals(500L, ok.getNextCreatedAt());
        assertEquals("srv-1:REVOKED", ok.getNextMutationId());
    }

    @Test
    @SuppressWarnings("unchecked")
    void syncShouldPassMinSeqAndCappedVisibleVersionRangesAndAdvanceCursorOverFilteredRows() {
        MessageHistoryRepository historyRepo = mock(MessageHistoryRepository.class);
        GroupMembershipFacade membership = mock(GroupMembershipFacade.class);
        ConversationPermissionService permissionService = mock(ConversationPermissionService.class);

        MessageMutationServiceImpl service = new MessageMutationServiceImpl(
                historyRepo, 120L, membership);
        ReflectionTestUtils.setField(service, "conversationPermissionService", permissionService);

        Group group = new Group();
        group.setGroupId("crew");
        group.setMembershipVersion(12L);
        when(membership.loadGroup("crew")).thenReturn(group);

        // 成员在 V10 入群，拥有 minSeq=50 与开放区间 [10, MAX)，应封顶为 [10, 13)。
        PermissionCheckResult perm = PermissionCheckResult.allow(
                50L, List.of(new MemberVersionRange(10L, Long.MAX_VALUE)));
        when(permissionService.check(any())).thenReturn(perm);

        when(historyRepo.findMutationsAfterAuthorized(
                eq("g:crew"), any(), any(), anyInt(), anyLong(), any()))
                .thenReturn(new MessageHistoryRepository.MutationScanSlice(
                        List.of(), Instant.ofEpochMilli(999L), "srv-v5:REVOKED", true));

        MessageMutationSyncResult res = service.sync("u-new", "g:crew", 0L, "", 20);
        assertTrue(res.isSuccess());
        assertTrue(res.getMutations().isEmpty());
        assertEquals(999L, res.getNextCreatedAt());
        assertEquals("srv-v5:REVOKED", res.getNextMutationId());
        assertTrue(res.isHasMore());

        ArgumentCaptor<List<MemberVersionRange>> rangesCaptor = ArgumentCaptor.forClass(List.class);
        org.mockito.Mockito.verify(historyRepo).findMutationsAfterAuthorized(
                eq("g:crew"), eq(Instant.EPOCH), eq(""), eq(20), eq(50L), rangesCaptor.capture());
        assertEquals(1, rangesCaptor.getValue().size());
        assertEquals(10L, rangesCaptor.getValue().get(0).getJoinedVersion());
        assertEquals(13L, rangesCaptor.getValue().get(0).getLeftVersionExclusive());
    }

    private static MessageIdMapping mapping(String serverMsgId, String conversationId, String senderId, long sendTime) {
        MessageIdMapping mapping = new MessageIdMapping();
        mapping.setServerMsgId(serverMsgId);
        mapping.setConversationId(conversationId);
        mapping.setSenderId(senderId);
        mapping.setSendTime(sendTime);
        return mapping;
    }
}
