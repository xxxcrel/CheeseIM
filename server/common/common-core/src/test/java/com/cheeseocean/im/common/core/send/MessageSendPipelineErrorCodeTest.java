package com.cheeseocean.im.common.core.send;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.SendMessageReq;
import com.cheeseocean.im.common.api.dto.message.SendMessageResp;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.enums.GroupSendPermissionCode;
import com.cheeseocean.im.common.api.enums.GroupTypeEnum;
import com.cheeseocean.im.common.api.enums.ReceiveOption;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionDecision;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionResult;
import com.cheeseocean.im.common.api.permission.GroupMessageSendPermissionService;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionResult;
import com.cheeseocean.im.common.api.permission.MessageSendPermissionService;
import com.cheeseocean.im.common.core.ops.OpsEmergencyGuard;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * T2 发送链路错误码拆分与指标分类单元测试。
 *
 * @author xxxcrel
 */
class MessageSendPipelineErrorCodeTest {

    private SimpleMeterRegistry registry;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        Metrics.addRegistry(registry);
    }

    @AfterEach
    void tearDown() {
        Metrics.removeRegistry(registry);
        registry.close();
    }

    @Test
    void maintenanceAndGroupSendToggleShouldReturnServiceMaintenance() {
        IngressMessagePublisher publisher = mock(IngressMessagePublisher.class);
        OpsEmergencyGuard guard = mock(OpsEmergencyGuard.class);
        when(guard.isMaintenanceReadonly()).thenReturn(true, false);
        when(guard.isGroupChatSendEnabled()).thenReturn(false);

        MessageSendPipeline pipeline = MessageSendPipeline.forGateway(
                publisher, null, null, null, guard);

        SendMessageResp readonlyResp = pipeline.sendMessage(privateReq("cli-maint-1"));
        assertFalse(readonlyResp.isAccepted());
        assertEquals(ErrorCode.SERVICE_MAINTENANCE.getCode(), readonlyResp.getErrorCode());

        SendMessageResp groupToggleResp = pipeline.sendMessage(groupReq("cli-maint-2"));
        assertFalse(groupToggleResp.isAccepted());
        assertEquals(ErrorCode.SERVICE_MAINTENANCE.getCode(), groupToggleResp.getErrorCode());

        assertEquals(2.0, registry.get("cheeseim.chat.send")
                .tag("result", "maintenance").counter().count());
        verify(publisher, never()).publish(any());
    }

    @Test
    void missingPermissionServiceOrNullResultShouldReturnServiceUnavailable() {
        IngressMessagePublisher publisher = mock(IngressMessagePublisher.class);

        MessageSendPipeline missingSuppliers = MessageSendPipeline.forGateway(
                publisher, null, null, null, null);
        SendMessageResp missingPrivate = missingSuppliers.sendMessage(privateReq("cli-unavail-1"));
        assertFalse(missingPrivate.isAccepted());
        assertEquals(ErrorCode.SERVICE_UNAVAILABLE.getCode(), missingPrivate.getErrorCode());

        SendMessageResp missingGroup = missingSuppliers.sendMessage(groupReq("cli-unavail-2"));
        assertFalse(missingGroup.isAccepted());
        assertEquals(ErrorCode.SERVICE_UNAVAILABLE.getCode(), missingGroup.getErrorCode());

        MessageSendPermissionService nullPrivateSvc = mock(MessageSendPermissionService.class);
        when(nullPrivateSvc.check(any())).thenReturn(null);
        GroupMessageSendPermissionService nullGroupSvc = mock(GroupMessageSendPermissionService.class);
        when(nullGroupSvc.check(any())).thenReturn(null);

        MessageSendPipeline nullResultPipeline = MessageSendPipeline.forGateway(
                publisher, () -> nullPrivateSvc, () -> nullGroupSvc, null, null);

        SendMessageResp nullPrivate = nullResultPipeline.sendMessage(privateReq("cli-unavail-3"));
        assertEquals(ErrorCode.SERVICE_UNAVAILABLE.getCode(), nullPrivate.getErrorCode());

        SendMessageResp nullGroup = nullResultPipeline.sendMessage(groupReq("cli-unavail-4"));
        assertEquals(ErrorCode.SERVICE_UNAVAILABLE.getCode(), nullGroup.getErrorCode());

        assertEquals(4.0, registry.get("cheeseim.chat.send")
                .tag("result", "service_unavailable").counter().count());
    }

    @Test
    void singleChatBlockAndGroupMuteShouldMapToDistinctErrorCodes() {
        IngressMessagePublisher publisher = mock(IngressMessagePublisher.class);

        MessageSendPermissionService singleBlocked = mock(MessageSendPermissionService.class);
        when(singleBlocked.check(any())).thenReturn(MessageSendPermissionResult.blocked(
                ReceiveOption.RECEIVE.getCode(), ReceiveOption.RECEIVE.getCode()));

        GroupMessageSendPermissionService groupMuted = mock(GroupMessageSendPermissionService.class);
        GroupMessageSendPermissionResult mutedResult = new GroupMessageSendPermissionResult();
        mutedResult.setGroupId("g1");
        mutedResult.setGroupType(GroupTypeEnum.NORMAL_GROUP);
        mutedResult.setDecisions(List.of(
                GroupMessageSendPermissionDecision.of("u1", GroupSendPermissionCode.MEMBER_MUTED, 999999L)));
        when(groupMuted.check(any())).thenReturn(mutedResult);

        MessageSendPipeline pipeline = MessageSendPipeline.forGateway(
                publisher, () -> singleBlocked, () -> groupMuted, null, null);

        SendMessageReq privateReq = privateReq("cli-block-1");
        SendMessageResp privateRejected = pipeline.sendMessage(privateReq);
        assertFalse(privateRejected.isAccepted());
        assertEquals(ErrorCode.MSG_SEND_FAILED.getCode(), privateRejected.getErrorCode());
        assertNull(privateReq.getMsg().getServerMsgId());

        SendMessageReq groupReq = groupReq("cli-mute-1");
        SendMessageResp groupRejected = pipeline.sendMessage(groupReq);
        assertFalse(groupRejected.isAccepted());
        assertEquals(ErrorCode.GROUP_MEMBER_MUTED.getCode(), groupRejected.getErrorCode());
        assertNull(groupReq.getMsg().getServerMsgId());
    }

    @Test
    void contradictoryGroupDecisionShouldFallbackToInternalErrorInsteadOfZeroOr1004() {
        IngressMessagePublisher publisher = mock(IngressMessagePublisher.class);

        GroupMessageSendPermissionService contradictory = mock(GroupMessageSendPermissionService.class);
        GroupMessageSendPermissionDecision badDecision = mock(GroupMessageSendPermissionDecision.class);
        when(badDecision.getSenderId()).thenReturn("u1");
        when(badDecision.isAllowed()).thenReturn(false);
        when(badDecision.permission()).thenReturn(GroupSendPermissionCode.ALLOWED);
        GroupMessageSendPermissionResult result = new GroupMessageSendPermissionResult();
        result.setGroupId("g1");
        result.setGroupType(GroupTypeEnum.NORMAL_GROUP);
        result.setDecisions(List.of(badDecision));
        when(contradictory.check(any())).thenReturn(result);

        MessageSendPipeline pipeline = MessageSendPipeline.forGateway(
                publisher, null, () -> contradictory, null, null);

        SendMessageResp resp = pipeline.sendMessage(groupReq("cli-bad-decision"));
        assertFalse(resp.isAccepted());
        assertEquals(ErrorCode.INTERNAL_ERROR.getCode(), resp.getErrorCode());
        assertEquals(1.0, registry.get("cheeseim.chat.send")
                .tag("result", "internal_error").counter().count());
    }

    @Test
    void contentFilterBlockShouldClearServerMsgIdAndNeverPublish() {
        IngressMessagePublisher publisher = mock(IngressMessagePublisher.class);
        MessageContentFilter blocker = (msg, convId) -> MessageContentFilter.FilterDecision.block(1001L);

        MessageSendPipeline pipeline = MessageSendPipeline.forGateway(
                publisher, null, null, blocker, null);

        SendMessageReq req = privateReq("cli-filter-block");
        SendMessageResp resp = pipeline.sendMessage(req);
        assertFalse(resp.isAccepted());
        assertEquals(ErrorCode.MSG_CONTENT_BLOCKED.getCode(), resp.getErrorCode());
        assertNull(req.getMsg().getServerMsgId());
        verify(publisher, never()).publish(any());
        assertEquals(1.0, registry.get("cheeseim.chat.send")
                .tag("result", "content_blocked").counter().count());
    }

    @Test
    void permissionExceptionShouldRethrowAndRecordInternalErrorOnce() {
        IngressMessagePublisher publisher = mock(IngressMessagePublisher.class);
        MessageSendPermissionService failingPermission = mock(MessageSendPermissionService.class);
        when(failingPermission.check(any())).thenThrow(new IllegalStateException("permission rpc down"));

        MessageSendPipeline pipeline = MessageSendPipeline.forGateway(
                publisher, () -> failingPermission, null, null, null);

        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> pipeline.sendMessage(privateReq("cli-perm-err")));
        assertEquals("permission rpc down", thrown.getMessage());
        verify(publisher, never()).publish(any());
        assertEquals(1.0, registry.get("cheeseim.chat.send")
                .tag("result", "internal_error").counter().count());
    }

    private static SendMessageReq privateReq(String clientMsgId) {
        Message msg = new Message();
        msg.setSenderId("u1");
        msg.setReceiverId("u2");
        msg.setClientMsgId(clientMsgId);
        msg.setChatType(ChatType.PRIVATE);
        msg.setContentType(ContentType.TEXT);
        msg.setContent("hi".getBytes(StandardCharsets.UTF_8));
        return new SendMessageReq(msg);
    }

    private static SendMessageReq groupReq(String clientMsgId) {
        Message msg = new Message();
        msg.setSenderId("u1");
        msg.setGroupId("g1");
        msg.setClientMsgId(clientMsgId);
        msg.setChatType(ChatType.GROUP);
        msg.setContentType(ContentType.TEXT);
        msg.setContent("hi".getBytes(StandardCharsets.UTF_8));
        return new SendMessageReq(msg);
    }
}
