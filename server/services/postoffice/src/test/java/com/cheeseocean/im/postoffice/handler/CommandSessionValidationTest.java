package com.cheeseocean.im.postoffice.handler;

import com.cheeseocean.im.common.api.conversation.DeliveryStateService;
import com.cheeseocean.im.common.api.conversation.ReadStateService;
import com.cheeseocean.im.common.api.conversation.TypingStateService;
import com.cheeseocean.im.common.api.dto.conversation.DeliverySeqUpdate;
import com.cheeseocean.im.common.api.dto.conversation.ReadSeqUpdate;
import com.cheeseocean.im.common.api.dto.conversation.TypingSignal;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.MessageMutationResult;
import com.cheeseocean.im.common.api.dto.message.SendMessageResp;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.enums.ConnectionState;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.PlatformType;
import com.cheeseocean.im.common.api.enums.TypingActionEnum;
import com.cheeseocean.im.common.api.message.MessageMutationService;
import com.cheeseocean.im.common.api.protocol.ClientEnvelope;
import com.cheeseocean.im.common.api.protocol.ProtoMessageMapper;
import com.cheeseocean.im.common.api.protocol.proto.ProtoChatDeliveryAckCommand;
import com.cheeseocean.im.common.api.protocol.proto.ProtoChatReadCommand;
import com.cheeseocean.im.common.api.protocol.proto.ProtoChatRevokeCommand;
import com.cheeseocean.im.common.api.protocol.proto.ProtoChatTypingCommand;
import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.exception.BusinessException;
import com.cheeseocean.im.common.core.auth.ImTokenAuthenticator;
import com.cheeseocean.im.common.core.auth.ImTokenPrincipal;
import com.cheeseocean.im.postoffice.auth.ConnectionSessionGuard;
import com.cheeseocean.im.postoffice.config.ServerProperties;
import com.cheeseocean.im.postoffice.connection.ConnectionContext;
import com.cheeseocean.im.postoffice.connection.UserConnection;
import com.cheeseocean.im.postoffice.login.LoginLeaseHeartbeatBuffer;
import com.cheeseocean.im.postoffice.send.LocalMessageSendService;
import com.cheeseocean.im.postoffice.service.RouteHeartbeatBuffer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 使用真实租约守卫验证命令入口，业务 RPC 和基础设施均为 mock。
 *
 * @author xxxcrel
 */
class CommandSessionValidationTest {
    private static final String CONVERSATION = "s:user-1:user-2";
    private final ImTokenAuthenticator authenticator = mock(ImTokenAuthenticator.class);
    private final ConnectionSessionGuard guard = new ConnectionSessionGuard(new ServerProperties(), provider(authenticator));
    private final LocalMessageSendService sender = mock(LocalMessageSendService.class);
    private final ReadStateService reads = mock(ReadStateService.class);
    private final MessageMutationService mutations = mock(MessageMutationService.class);
    private final TypingStateService typing = mock(TypingStateService.class);
    private final DeliveryStateService deliveries = mock(DeliveryStateService.class);
    private final UserConnection connection = connection();

    CommandSessionValidationTest() {
        SendMessageResp sent = new SendMessageResp();
        sent.setAccepted(true);
        sent.setServerMsgId("server-1");
        when(sender.sendMessageAsync(any())).thenReturn(CompletableFuture.completedFuture(sent));
        ReadSeqUpdate read = new ReadSeqUpdate();
        read.setConversationId(CONVERSATION);
        read.setReaderUserId("user-1");
        read.setReadSeq(8L);
        when(reads.acknowledge(anyString(), anyString(), anyLong())).thenReturn(read);
        MessageMutationResult mutation = new MessageMutationResult();
        mutation.setSuccess(true);
        mutation.setConversationId(CONVERSATION);
        mutation.setServerMsgId("server-1");
        mutation.setOperatorUserId("user-1");
        mutation.setTargetSenderId("user-1");
        when(mutations.revoke(anyString(), anyString(), anyString(), anyString())).thenReturn(mutation);
        TypingSignal signal = new TypingSignal();
        signal.setConversationId(CONVERSATION);
        signal.setSenderId("user-1");
        signal.setAction(TypingActionEnum.START);
        when(typing.publish(anyString(), anyString(), any(), anyInt())).thenReturn(signal);
        DeliverySeqUpdate delivered = new DeliverySeqUpdate();
        delivered.setConversationId(CONVERSATION);
        delivered.setRecipientUserId("user-1");
        delivered.setDeviceId("ios-1");
        delivered.setDeliveredSeq(8L);
        when(deliveries.acknowledge(anyString(), anyString(), anyString(), anyLong(), anyString()))
                .thenReturn(delivered);
    }

    @ParameterizedTest
    @EnumSource(value = CommandType.class, names = {"CHAT_SEND", "CHAT_READ", "CHAT_REVOKE", "CHAT_TYPING", "CHAT_DELIVERY"})
    void commandWithoutHeartbeatMustRevalidateExpiredLeaseAndReuseIt(CommandType command) {
        MessageHandler handler = handler(command);
        // 默认仍为 60 秒，55 秒内的连续业务流量不新增撤销复核。
        connection.getContext().setSessionValidatedAt(System.currentTimeMillis() - 55_000);
        assertTrue(handler.handle(connection, envelope(command)).isSuccess());
        verifyNoInteractions(authenticator);
        connection.getContext().setSessionValidatedAt(System.currentTimeMillis() - 61_000);
        assertTrue(handler.handle(connection, envelope(command)).isSuccess());
        long renewedAt = connection.getContext().getSessionValidatedAt();
        assertTrue(handler.handle(connection, envelope(command)).isSuccess());
        assertEquals(renewedAt, connection.getContext().getSessionValidatedAt());
        verify(authenticator, times(1)).verifyNotRevoked(any(ImTokenPrincipal.class));
        assertEquals(0, connection.getHeartbeatCount().get());
        assertEquals(3, mockingDetails(businessService(command)).getInvocations().size());
    }

    @ParameterizedTest
    @EnumSource(value = CommandType.class, names = {"CHAT_SEND", "CHAT_READ", "CHAT_REVOKE", "CHAT_TYPING", "CHAT_DELIVERY"})
    void revokedSessionWithoutHeartbeatMustStopBeforeBusinessRpc(CommandType command) {
        doThrow(new BusinessException(ErrorCode.USER_BANNED))
                .when(authenticator).verifyNotRevoked(any(ImTokenPrincipal.class));
        connection.getContext().setSessionValidatedAt(0);
        MessageHandler.HandleResult result = handler(command).handle(connection, envelope(command));
        assertFalse(result.isSuccess());
        assertEquals(CommandType.ERROR, result.getResponseEnvelope().getCommand());
        assertEquals(0, connection.getContext().getSessionValidatedAt());
        verify(authenticator).verifyNotRevoked(any(ImTokenPrincipal.class));
        verifyNoInteractions(sender, reads, mutations, typing, deliveries);
    }

    @ParameterizedTest
    @EnumSource(value = CommandType.class, names = {"CHAT_SEND", "CHAT_READ", "CHAT_REVOKE", "CHAT_TYPING", "CHAT_DELIVERY"})
    void validationFailureMustNotRenewLeaseOrContinueBusiness(CommandType command) {
        doThrow(new IllegalStateException("redis unavailable"))
                .when(authenticator).verifyNotRevoked(any(ImTokenPrincipal.class));
        connection.getContext().setSessionValidatedAt(0);
        MessageHandler handler = handler(command);
        assertFalse(handler.handle(connection, envelope(command)).isSuccess());
        assertFalse(handler.handle(connection, envelope(command)).isSuccess());
        assertEquals(0, connection.getContext().getSessionValidatedAt());
        verify(authenticator, times(2)).verifyNotRevoked(any(ImTokenPrincipal.class));
        verifyNoInteractions(sender, reads, mutations, typing, deliveries);
    }

    @Test
    void expiredTokenMustFailEvenWithinValidationLease() {
        connection.getContext().setSessionValidatedAt(System.currentTimeMillis());
        connection.getContext().setTokenExpiresAtMs(System.currentTimeMillis() - 1_000L);
        assertFalse(guard.isLeaseValid(connection));
        MessageHandler.HandleResult result = handler(CommandType.CHAT_READ)
                .handle(connection, envelope(CommandType.CHAT_READ));
        assertFalse(result.isSuccess());
        verifyNoInteractions(authenticator, reads);
    }

    @Test
    void differentCommandsShareSingleFlightAndOneRenewedLease() throws Exception {
        CountDownLatch rpcEntered = new CountDownLatch(1);
        CountDownLatch finishRpc = new CountDownLatch(1);
        CountDownLatch secondStarted = new CountDownLatch(1);
        AtomicReference<Thread> waiter = new AtomicReference<>();
        doAnswer(invocation -> {
            rpcEntered.countDown();
            assertTrue(finishRpc.await(5, TimeUnit.SECONDS));
            return null;
        }).when(authenticator).verifyNotRevoked(any(ImTokenPrincipal.class));
        connection.getContext().setSessionValidatedAt(0);
        MessageHandler read = handler(CommandType.CHAT_READ);
        MessageHandler type = handler(CommandType.CHAT_TYPING);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(() -> read.handle(connection, envelope(CommandType.CHAT_READ)));
            assertTrue(rpcEntered.await(5, TimeUnit.SECONDS));
            var second = executor.submit(() -> {
                waiter.set(Thread.currentThread());
                secondStarted.countDown();
                return type.handle(connection, envelope(CommandType.CHAT_TYPING));
            });
            assertTrue(secondStarted.await(5, TimeUnit.SECONDS));
            awaitWaitingOnConnection(waiter.get());
            assertFalse(first.isDone());
            assertFalse(second.isDone());
            verifyNoInteractions(reads, typing);
            finishRpc.countDown();
            assertTrue(first.get(5, TimeUnit.SECONDS).isSuccess());
            assertTrue(second.get(5, TimeUnit.SECONDS).isSuccess());
            verify(authenticator, times(1)).verifyNotRevoked(any(ImTokenPrincipal.class));
            verify(reads).acknowledge("user-1", CONVERSATION, 8L);
            verify(typing).publish("user-1", CONVERSATION, TypingActionEnum.START, 3);
        } finally {
            finishRpc.countDown();
            executor.shutdownNow();
        }
    }

    private void awaitWaitingOnConnection(Thread waiter) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        var threads = ManagementFactory.getThreadMXBean();
        while (System.nanoTime() < deadline) {
            var info = threads.getThreadInfo(waiter.threadId());
            if (info != null && info.getThreadState() == Thread.State.BLOCKED && info.getLockInfo() != null
                    && info.getLockInfo().getIdentityHashCode() == System.identityHashCode(connection)) {
                return;
            }
            Thread.onSpinWait();
        }
        fail("第二条命令未进入同连接单飞等待，不能证明交错复核只发生一次");
    }

    @Test
    void heartbeatRetainsCountersAndBothBuffersWhileSharingCommandLease() {
        RouteHeartbeatBuffer routes = mock(RouteHeartbeatBuffer.class);
        LoginLeaseHeartbeatBuffer leases = mock(LoginLeaseHeartbeatBuffer.class);
        HeartbeatMessageHandler heartbeat = new HeartbeatMessageHandler(routes, guard, leases);
        connection.getContext().setSessionValidatedAt(0);
        assertTrue(handler(CommandType.CHAT_READ).handle(connection, envelope(CommandType.CHAT_READ)).isSuccess());
        ClientEnvelope envelope = new ClientEnvelope();
        envelope.setRequestId("heartbeat-1");
        assertTrue(heartbeat.handle(connection, envelope).isSuccess());
        assertEquals(1, connection.getHeartbeatCount().get());
        verify(routes).record(connection);
        verify(leases).record(connection);
        verify(authenticator, times(1)).verifyNotRevoked(any(ImTokenPrincipal.class));
    }

    private MessageHandler handler(CommandType command) {
        return switch (command) {
            case CHAT_SEND -> new ChatMessageHandler(guard, new ServerProperties(), sender, null, null);
            case CHAT_READ -> inject(new ChatReadMessageHandler(guard), "readStateService", reads);
            case CHAT_REVOKE -> inject(new ChatRevokeMessageHandler(guard), "messageMutationService", mutations);
            case CHAT_TYPING -> inject(new ChatTypingMessageHandler(guard), "typingStateService", typing);
            case CHAT_DELIVERY -> inject(new ChatDeliveryMessageHandler(guard), "deliveryStateService", deliveries);
            default -> throw new IllegalArgumentException("unexpected command");
        };
    }

    private Object businessService(CommandType command) {
        return switch (command) {
            case CHAT_SEND -> sender;
            case CHAT_READ -> reads;
            case CHAT_REVOKE -> mutations;
            case CHAT_TYPING -> typing;
            case CHAT_DELIVERY -> deliveries;
            default -> throw new IllegalArgumentException("unexpected command");
        };
    }

    private static <T extends MessageHandler> T inject(T handler, String field, Object service) {
        ReflectionTestUtils.setField(handler, field, service);
        return handler;
    }

    private static ClientEnvelope envelope(CommandType command) {
        ClientEnvelope envelope = new ClientEnvelope();
        envelope.setCommand(command);
        envelope.setRequestId("command-1");
        envelope.setBody(switch (command) {
            case CHAT_SEND -> {
                Message message = new Message();
                message.setClientMsgId("client-1");
                message.setReceiverId("user-2");
                message.setContent("hello".getBytes(StandardCharsets.UTF_8));
                message.setContentType(ContentType.TEXT);
                message.setChatType(ChatType.PRIVATE);
                yield ProtoMessageMapper.toProto(message).toByteArray();
            }
            case CHAT_READ -> ProtoChatReadCommand.newBuilder().setConversationId(CONVERSATION)
                    .setReadSeq(8).build().toByteArray();
            case CHAT_REVOKE -> ProtoChatRevokeCommand.newBuilder().setConversationId(CONVERSATION)
                    .setServerMsgId("server-1").setReason("误发").build().toByteArray();
            case CHAT_TYPING -> ProtoChatTypingCommand.newBuilder().setConversationId(CONVERSATION)
                    .setAction(TypingActionEnum.START.getCode()).setTtlSeconds(3).build().toByteArray();
            case CHAT_DELIVERY -> ProtoChatDeliveryAckCommand.newBuilder().setConversationId(CONVERSATION)
                    .setDeviceId("ios-1").setMaxDeliveredSeq(8).setOpId("op-1").build().toByteArray();
            default -> throw new IllegalArgumentException("unexpected command");
        });
        return envelope;
    }

    private static UserConnection connection() {
        UserConnection connection = new UserConnection();
        connection.setConnectionID("conn-1");
        connection.setUserID("user-1");
        connection.setDeviceId("ios-1");
        ConnectionContext context = new ConnectionContext();
        context.setUserId("user-1");
        context.setDeviceId("ios-1");
        context.setSessionId("session-1");
        context.setPlatformCode(PlatformType.IOS);
        context.setTokenIssuedAtMs(System.currentTimeMillis() - 60_000L);
        context.setTokenExpiresAtMs(System.currentTimeMillis() + 3_600_000L);
        connection.setContext(context);
        connection.setAuthenticated("im-token");
        assertEquals(ConnectionState.AUTHENTICATED, context.getState());
        return connection;
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(value);
        return provider;
    }
}
