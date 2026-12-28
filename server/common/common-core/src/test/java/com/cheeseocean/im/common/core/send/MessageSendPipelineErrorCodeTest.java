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
import com.cheeseocean.im.common.core.store.idempotency.message.MessageSendInboxStore;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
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
        MessageSendInboxStore inboxStore = acquiredInbox();
        OpsEmergencyGuard guard = mock(OpsEmergencyGuard.class);
        when(guard.isMaintenanceReadonly()).thenReturn(true, false);
        when(guard.isGroupChatSendEnabled()).thenReturn(false);

        MessageSendPipeline pipeline = MessageSendPipeline.forGateway(
                publisher, inboxStore, null, null, null, guard);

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
        MessageSendInboxStore inboxStore = acquiredInbox();

        MessageSendPipeline missingSuppliers = MessageSendPipeline.forGateway(
                publisher, inboxStore, null, null, null, null);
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
                publisher, inboxStore, () -> nullPrivateSvc, () -> nullGroupSvc, null, null);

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
        MessageSendInboxStore inboxStore = acquiredInbox();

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
                publisher, inboxStore, () -> singleBlocked, () -> groupMuted, null, null);

        SendMessageResp privateRejected = pipeline.sendMessage(privateReq("cli-block-1"));
        assertFalse(privateRejected.isAccepted());
        assertEquals(ErrorCode.MSG_SEND_FAILED.getCode(), privateRejected.getErrorCode());

        SendMessageResp groupRejected = pipeline.sendMessage(groupReq("cli-mute-1"));
        assertFalse(groupRejected.isAccepted());
        assertEquals(ErrorCode.GROUP_MEMBER_MUTED.getCode(), groupRejected.getErrorCode());
    }

    @Test
    void contradictoryGroupDecisionShouldFallbackToInternalErrorInsteadOfZeroOr1004() {
        IngressMessagePublisher publisher = mock(IngressMessagePublisher.class);
        MessageSendInboxStore inboxStore = acquiredInbox();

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
                publisher, inboxStore, null, () -> contradictory, null, null);

        SendMessageResp resp = pipeline.sendMessage(groupReq("cli-bad-decision"));
        assertFalse(resp.isAccepted());
        assertEquals(ErrorCode.INTERNAL_ERROR.getCode(), resp.getErrorCode());
        assertEquals(1.0, registry.get("cheeseim.chat.send")
                .tag("result", "internal_error").counter().count());
    }

    @Test
    void contentFilterBlockShouldReleaseLeaseAndNeverPublish() {
        IngressMessagePublisher publisher = mock(IngressMessagePublisher.class);
        MessageSendInboxStore inboxStore = acquiredInbox();
        MessageContentFilter blocker = (msg, convId) -> MessageContentFilter.FilterDecision.block(1001L);

        MessageSendPipeline pipeline = MessageSendPipeline.forGateway(
                publisher, inboxStore, null, null, blocker, null);

        SendMessageResp resp = pipeline.sendMessage(privateReq("cli-filter-block"));
        assertFalse(resp.isAccepted());
        assertEquals(ErrorCode.MSG_CONTENT_BLOCKED.getCode(), resp.getErrorCode());
        verify(inboxStore).release(anyString(), anyString());
        verify(publisher, never()).publish(any());
        assertEquals(1.0, registry.get("cheeseim.chat.send")
                .tag("result", "content_blocked").counter().count());
    }

    @Test
    void permissionExceptionShouldReleaseLeaseRethrowAndRecordInternalErrorOnce() {
        IngressMessagePublisher publisher = mock(IngressMessagePublisher.class);
        MessageSendInboxStore inboxStore = acquiredInbox();
        MessageSendPermissionService failingPermission = mock(MessageSendPermissionService.class);
        when(failingPermission.check(any())).thenThrow(new IllegalStateException("permission rpc down"));

        MessageSendPipeline pipeline = MessageSendPipeline.forGateway(
                publisher, inboxStore, () -> failingPermission, null, null, null);

        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> pipeline.sendMessage(privateReq("cli-perm-err")));
        assertEquals("permission rpc down", thrown.getMessage());
        verify(inboxStore).release(anyString(), anyString());
        verify(publisher, never()).publish(any());
        assertEquals(1.0, registry.get("cheeseim.chat.send")
                .tag("result", "internal_error").counter().count());
    }

    private static MessageSendInboxStore acquiredInbox() {
        MessageSendInboxStore store = mock(MessageSendInboxStore.class);
        when(store.claim(anyString(), anyString(), anyString(), anyString(), anyLong()))
                .thenAnswer(inv -> new MessageSendInboxStore.Claim(
                        MessageSendInboxStore.ClaimStatus.ACQUIRED,
                        inv.getArgument(2),
                        1000L,
                        0L,
                        null));
        when(store.bindEffectiveOfflinePush(anyString(), anyString(), anyBoolean()))
                .thenAnswer(inv -> inv.getArgument(2));
        return store;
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
