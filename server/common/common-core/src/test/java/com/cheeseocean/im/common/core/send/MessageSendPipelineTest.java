package com.cheeseocean.im.common.core.send;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.MessageOptions;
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
import com.cheeseocean.im.common.api.permission.MessageSendPermissionRequest;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 验证 {@link MessageSendPipeline} 异步单聊权限阶段的非阻塞编排、拒绝清理、免打扰改写、
 * fail-closed 语义及异常传播。
 *
 * @author xxxcrel
 */
class MessageSendPipelineTest {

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
    void asyncSingleChatPermissionAllowShouldProceedWithoutBlocking() {
        IngressMessagePublisher publisher = mock(IngressMessagePublisher.class);
        CompletableFuture<Void> publishFuture = new CompletableFuture<>();
        when(publisher.publishAsync(any())).thenReturn(publishFuture);

        MessageSendPermissionService syncPermission = mock(MessageSendPermissionService.class);
        CompletableFuture<MessageSendPermissionResult> permFuture = new CompletableFuture<>();
        AtomicReference<MessageSendPermissionRequest> capturedRequest = new AtomicReference<>();

        MessageSendPipeline pipeline = MessageSendPipeline.forGateway(
                publisher,
                () -> syncPermission,
                null,
                null,
                null,
                req -> {
                    capturedRequest.set(req);
                    return permFuture;
                });

        SendMessageReq req = privateReq("cli-async-allow");
        CompletableFuture<SendMessageResp> sendFuture = pipeline.sendMessageAsync(req, Runnable::run, Runnable::run);

        assertFalse(sendFuture.isDone(), "sendMessageAsync must return without blocking on permission future");
        assertNotNull(capturedRequest.get());
        assertEquals("u1", capturedRequest.get().getSenderId());
        assertEquals("u2", capturedRequest.get().getReceiverId());
        assertEquals("s:u1:u2", capturedRequest.get().getConversationId());
        verify(syncPermission, never()).check(any());
        verify(publisher, never()).publishAsync(any());

        permFuture.complete(MessageSendPermissionResult.allow(
                ReceiveOption.RECEIVE.getCode(), ReceiveOption.RECEIVE.getCode()));
        assertFalse(sendFuture.isDone(), "must wait for broker publish ACK after permission succeeds");
        verify(publisher, times(1)).publishAsync(req.getMsg());

        publishFuture.complete(null);
        SendMessageResp resp = sendFuture.join();
        assertTrue(resp.isAccepted());
        assertEquals(req.getMsg().getServerMsgId(), resp.getServerMsgId());
        assertNotNull(resp.getServerMsgId());
        assertTrue(Boolean.TRUE.equals(req.getMsg().getOptions().getNeedOfflinePush()));
        assertEquals(1.0, registry.get("cheeseim.chat.send").tag("result", "accepted").counter().count());
    }

    @Test
    void asyncSingleChatPermissionBlockedShouldClearServerMsgIdAndNeverPublish() {
        IngressMessagePublisher publisher = mock(IngressMessagePublisher.class);

        MessageSendPipeline blockedByReceiverPipeline = MessageSendPipeline.forGateway(
                publisher, null, null, null, null,
                req -> CompletableFuture.completedFuture(MessageSendPermissionResult.blocked(
                        ReceiveOption.RECEIVE.getCode(), ReceiveOption.RECEIVE.getCode())));
        SendMessageReq receiverBlockedReq = privateReq("cli-async-blocked-1");
        SendMessageResp receiverBlockedResp = blockedByReceiverPipeline
                .sendMessageAsync(receiverBlockedReq, Runnable::run, Runnable::run)
                .join();
        assertFalse(receiverBlockedResp.isAccepted());
        assertEquals(ErrorCode.MSG_SEND_FAILED.getCode(), receiverBlockedResp.getErrorCode());
        assertNull(receiverBlockedReq.getMsg().getServerMsgId());
        assertNull(receiverBlockedResp.getServerMsgId());

        MessageSendPipeline globalBlockedPipeline = MessageSendPipeline.forGateway(
                publisher, null, null, null, null,
                req -> CompletableFuture.completedFuture(MessageSendPermissionResult.allow(
                        ReceiveOption.BLOCK.getCode(), ReceiveOption.RECEIVE.getCode())));
        SendMessageReq globalBlockedReq = privateReq("cli-async-blocked-2");
        SendMessageResp globalBlockedResp = globalBlockedPipeline
                .sendMessageAsync(globalBlockedReq, Runnable::run, Runnable::run)
                .join();
        assertFalse(globalBlockedResp.isAccepted());
        assertEquals(ErrorCode.MSG_SEND_FAILED.getCode(), globalBlockedResp.getErrorCode());
        assertNull(globalBlockedReq.getMsg().getServerMsgId());
        assertNull(globalBlockedResp.getServerMsgId());

        MessageSendPipeline convBlockedPipeline = MessageSendPipeline.forGateway(
                publisher, null, null, null, null,
                req -> CompletableFuture.completedFuture(MessageSendPermissionResult.allow(
                        ReceiveOption.RECEIVE.getCode(), ReceiveOption.BLOCK.getCode())));
        SendMessageReq convBlockedReq = privateReq("cli-async-blocked-3");
        SendMessageResp convBlockedResp = convBlockedPipeline
                .sendMessageAsync(convBlockedReq, Runnable::run, Runnable::run)
                .join();
        assertFalse(convBlockedResp.isAccepted());
        assertEquals(ErrorCode.MSG_SEND_FAILED.getCode(), convBlockedResp.getErrorCode());
        assertNull(convBlockedReq.getMsg().getServerMsgId());
        assertNull(convBlockedResp.getServerMsgId());

        verify(publisher, never()).publishAsync(any());
        assertEquals(3.0, registry.get("cheeseim.chat.send").tag("result", "rejected").counter().count());
    }

    @Test
    void asyncSingleChatPermissionDndShouldDisableOfflinePushWithoutMutatingFingerprint() {
        IngressMessagePublisher publisher = mock(IngressMessagePublisher.class);
        when(publisher.publishAsync(any())).thenReturn(CompletableFuture.completedFuture(null));

        MessageSendPipeline globalDndPipeline = MessageSendPipeline.forGateway(
                publisher, null, null, null, null,
                req -> CompletableFuture.completedFuture(MessageSendPermissionResult.allow(
                        ReceiveOption.DO_NOT_DISTURB.getCode(), ReceiveOption.RECEIVE.getCode())));
        SendMessageReq globalDndReq = privateReq("cli-async-dnd-1");
        SendMessageResp globalDndResp = globalDndPipeline
                .sendMessageAsync(globalDndReq, Runnable::run, Runnable::run)
                .join();
        assertTrue(globalDndResp.isAccepted());
        assertEquals(Boolean.FALSE, globalDndReq.getMsg().getOptions().getNeedOfflinePush());

        MessageSendPipeline convDndPipeline = MessageSendPipeline.forGateway(
                publisher, null, null, null, null,
                req -> CompletableFuture.completedFuture(MessageSendPermissionResult.allow(
                        ReceiveOption.RECEIVE.getCode(), ReceiveOption.DO_NOT_DISTURB.getCode())));
        SendMessageReq convDndReq = privateReq("cli-async-dnd-2");
        SendMessageResp convDndResp = convDndPipeline
                .sendMessageAsync(convDndReq, Runnable::run, Runnable::run)
                .join();
        assertTrue(convDndResp.isAccepted());
        assertEquals(Boolean.FALSE, convDndReq.getMsg().getOptions().getNeedOfflinePush());

        MessageSendPipeline normalPipeline = MessageSendPipeline.forGateway(
                publisher, null, null, null, null,
                req -> CompletableFuture.completedFuture(MessageSendPermissionResult.allow(
                        ReceiveOption.RECEIVE.getCode(), ReceiveOption.RECEIVE.getCode())));
        SendMessageReq normalReq = privateReq("cli-async-dnd-1");
        normalPipeline.sendMessageAsync(normalReq, Runnable::run, Runnable::run).join();
        assertEquals(normalReq.getMsg().getPayloadFingerprint(), globalDndReq.getMsg().getPayloadFingerprint());
    }

    @Test
    void asyncSingleChatPermissionNullResultOrNullFutureShouldFailClosed() {
        IngressMessagePublisher publisher = mock(IngressMessagePublisher.class);

        MessageSendPipeline nullResultPipeline = MessageSendPipeline.forGateway(
                publisher, null, null, null, null,
                req -> CompletableFuture.completedFuture(null));
        SendMessageReq nullResultReq = privateReq("cli-async-null-result");
        SendMessageResp nullResultResp = nullResultPipeline
                .sendMessageAsync(nullResultReq, Runnable::run, Runnable::run)
                .join();
        assertFalse(nullResultResp.isAccepted());
        assertEquals(ErrorCode.SERVICE_UNAVAILABLE.getCode(), nullResultResp.getErrorCode());
        assertNull(nullResultReq.getMsg().getServerMsgId());
        assertNull(nullResultResp.getServerMsgId());

        MessageSendPipeline nullFuturePipeline = MessageSendPipeline.forGateway(
                publisher, null, null, null, null,
                req -> null);
        SendMessageReq nullFutureReq = privateReq("cli-async-null-future");
        SendMessageResp nullFutureResp = nullFuturePipeline
                .sendMessageAsync(nullFutureReq, Runnable::run, Runnable::run)
                .join();
        assertFalse(nullFutureResp.isAccepted());
        assertEquals(ErrorCode.SERVICE_UNAVAILABLE.getCode(), nullFutureResp.getErrorCode());
        assertNull(nullFutureReq.getMsg().getServerMsgId());
        assertNull(nullFutureResp.getServerMsgId());

        verify(publisher, never()).publishAsync(any());
        assertEquals(2.0, registry.get("cheeseim.chat.send")
                .tag("result", "service_unavailable").counter().count());
    }

    @Test
    void asyncSingleChatPermissionExceptionsShouldPropagateAndNeverPublish() {
        IngressMessagePublisher publisher = mock(IngressMessagePublisher.class);

        MessageSendPipeline timeoutPipeline = MessageSendPipeline.forGateway(
                publisher, null, null, null, null,
                req -> CompletableFuture.failedFuture(new TimeoutException("permission timeout")));
        CompletionException timeoutEx = assertThrows(CompletionException.class,
                () -> timeoutPipeline.sendMessageAsync(privateReq("cli-async-timeout"), Runnable::run, Runnable::run)
                        .join());
        assertTrue(timeoutEx.getCause() instanceof TimeoutException);

        MessageSendPipeline syncRejectedPipeline = MessageSendPipeline.forGateway(
                publisher, null, null, null, null,
                req -> {
                    throw new RejectedExecutionException("batcher queue full");
                });
        CompletionException rejectedEx = assertThrows(CompletionException.class,
                () -> syncRejectedPipeline.sendMessageAsync(privateReq("cli-async-rejected"), null, Runnable::run)
                        .join());
        assertTrue(rejectedEx.getCause() instanceof RejectedExecutionException);

        MessageSendPipeline runtimeFailPipeline = MessageSendPipeline.forGateway(
                publisher, null, null, null, null,
                req -> CompletableFuture.failedFuture(new IllegalStateException("rpc down")));
        CompletionException runtimeEx = assertThrows(CompletionException.class,
                () -> runtimeFailPipeline.sendMessageAsync(privateReq("cli-async-err"), Runnable::run, Runnable::run)
                        .join());
        assertTrue(runtimeEx.getCause() instanceof IllegalStateException);

        verify(publisher, never()).publishAsync(any());
        assertEquals(1.0, registry.get("cheeseim.chat.send").tag("result", "timeout").counter().count());
        assertEquals(1.0, registry.get("cheeseim.chat.send").tag("result", "rejected").counter().count());
        assertEquals(1.0, registry.get("cheeseim.chat.send").tag("result", "internal_error").counter().count());
    }

    @Test
    void asyncPathShouldSkipSingleChatCheckerForLocalBlocksNotificationsAndGroupChats() {
        IngressMessagePublisher publisher = mock(IngressMessagePublisher.class);
        when(publisher.publishAsync(any())).thenReturn(CompletableFuture.completedFuture(null));

        GroupMessageSendPermissionService groupPermission = mock(GroupMessageSendPermissionService.class);
        GroupMessageSendPermissionResult groupAllowed = new GroupMessageSendPermissionResult();
        groupAllowed.setGroupId("g1");
        groupAllowed.setGroupType(GroupTypeEnum.NORMAL_GROUP);
        groupAllowed.setDecisions(List.of(
                GroupMessageSendPermissionDecision.of("u1", GroupSendPermissionCode.ALLOWED, 0L)));
        when(groupPermission.check(any())).thenReturn(groupAllowed);

        OpsEmergencyGuard guard = mock(OpsEmergencyGuard.class);
        when(guard.isMaintenanceReadonly()).thenReturn(false);
        when(guard.isGroupChatSendEnabled()).thenReturn(true);

        MessageContentFilter contentFilter = (msg, convId) ->
                "cli-filter-blocked".equals(msg.getClientMsgId())
                        ? MessageContentFilter.FilterDecision.block(1L)
                        : MessageContentFilter.FilterDecision.allow();

        AtomicInteger singleCheckerInvocations = new AtomicInteger();
        MessageSendPipeline pipeline = MessageSendPipeline.forGateway(
                publisher,
                null,
                () -> groupPermission,
                contentFilter,
                guard,
                req -> {
                    singleCheckerInvocations.incrementAndGet();
                    return CompletableFuture.completedFuture(MessageSendPermissionResult.allow(
                            ReceiveOption.RECEIVE.getCode(), ReceiveOption.RECEIVE.getCode()));
                });

        // 内容过滤拦截不应调用单聊权限校验
        SendMessageResp blockedResp = pipeline
                .sendMessageAsync(privateReq("cli-filter-blocked"), Runnable::run, Runnable::run)
                .join();
        assertFalse(blockedResp.isAccepted());
        assertEquals(ErrorCode.MSG_CONTENT_BLOCKED.getCode(), blockedResp.getErrorCode());

        // 系统通知消息跳过单聊权限校验
        SendMessageReq notificationReq = privateReq("cli-notify");
        MessageOptions notifyOptions = new MessageOptions();
        notifyOptions.setNotification(true);
        notificationReq.getMsg().setOptions(notifyOptions);
        SendMessageResp notifyResp = pipeline
                .sendMessageAsync(notificationReq, Runnable::run, Runnable::run)
                .join();
        assertTrue(notifyResp.isAccepted());

        // 群聊走既有同步群权限校验
        SendMessageResp groupResp = pipeline
                .sendMessageAsync(groupReq("cli-group-ok"), Runnable::run, Runnable::run)
                .join();
        assertTrue(groupResp.isAccepted());

        assertEquals(0, singleCheckerInvocations.get());
        verify(groupPermission, times(1)).check(any());
        verify(publisher, times(2)).publishAsync(any());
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
