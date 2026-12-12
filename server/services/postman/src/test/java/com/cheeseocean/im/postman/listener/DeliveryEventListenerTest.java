package com.cheeseocean.im.postman.listener;

import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageReq;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageResp;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchResult;
import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.MessageOptions;
import com.cheeseocean.im.common.api.dto.route.RouteSnapshot;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.event.OfflinePushEvent;
import com.cheeseocean.im.common.api.protocol.ProtoOfflinePushEventMapper;
import com.cheeseocean.im.common.api.route.OnlineRouteQueryService;
import com.cheeseocean.im.common.api.rpc.OnlineDispatcher;
import com.cheeseocean.im.common.core.constants.RedisKeys;
import com.cheeseocean.im.common.core.constants.TopicNames;
import com.cheeseocean.im.common.core.gateway.AsyncGatewayPushTransport;
import com.cheeseocean.im.common.core.gateway.GatewayPushResult;
import com.cheeseocean.im.common.core.gateway.GatewayPushTransport;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import com.cheeseocean.im.common.core.push.OfflinePushEventFactory;
import com.cheeseocean.im.postman.route.DirectRedisOnlineRouteReader;
import com.cheeseocean.im.postman.sender.OfflinePushEventProducer;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * @author xxxcrel
 */
class DeliveryEventListenerTest {

    @Test
    void deliveryListenerShouldPropagateRetryableRouteFailure() {
        OnlineRouteQueryService routeQueryRpc = mock(OnlineRouteQueryService.class);
        OnlineDispatcher onlineDispatcher = mock(OnlineDispatcher.class);
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        when(routeQueryRpc.findByUser("userB")).thenThrow(new IllegalStateException("route unavailable"));

        DeliveryEventListener listener = new DeliveryEventListener(
                routeQueryRpc, onlineDispatcher, new OfflinePushEventProducer(queueAdapter));

        assertThrows(IllegalStateException.class, () -> listener.onMessage(message(true)));
        verify(queueAdapter, never()).send(any(), any(), any(byte[].class));
    }

    @Test
    void deliveryListenerShouldDispatchOnlineWhenRoutesExist() {
        OnlineRouteQueryService routeQueryRpc = mock(OnlineRouteQueryService.class);
        OnlineDispatcher onlineDispatcher = mock(OnlineDispatcher.class);
        QueueAdapter queueAdapter = mock(QueueAdapter.class);

        when(routeQueryRpc.findByUser("userB")).thenReturn(List.of(route("userB", "ios-1")));
        DispatchMessageResp dispatchResp = new DispatchMessageResp();
        dispatchResp.setResults(List.of(new DispatchResult("conn-1", true, "OK", "delivered")));
        when(onlineDispatcher.dispatchMessage(any())).thenReturn(dispatchResp);

        DeliveryEventListener listener = new DeliveryEventListener(
                routeQueryRpc, onlineDispatcher, new OfflinePushEventProducer(queueAdapter));
        listener.handle(message(true));

        verify(onlineDispatcher).dispatchMessage(any(DispatchMessageReq.class));
        verify(queueAdapter, never()).send(eq(TopicNames.OFFLINE_PUSH), eq("userB"), any(byte[].class));
    }

    @Test
    void deliveryListenerShouldQueueOfflinePushWhenUserIsOffline() {
        OnlineRouteQueryService routeQueryRpc = mock(OnlineRouteQueryService.class);
        OnlineDispatcher onlineDispatcher = mock(OnlineDispatcher.class);
        QueueAdapter queueAdapter = mock(QueueAdapter.class);

        when(routeQueryRpc.findByUser("userB")).thenReturn(List.of());

        DeliveryEventListener listener = new DeliveryEventListener(
                routeQueryRpc, onlineDispatcher, new OfflinePushEventProducer(queueAdapter));
        listener.handle(message(true));

        verify(onlineDispatcher, never()).dispatchMessage(any());
        verify(queueAdapter).send(eq(TopicNames.OFFLINE_PUSH), eq("userB"), any(byte[].class));
    }

    @Test
    void deliveryListenerShouldSkipOfflinePushWhenOptionIsDisabled() {
        OnlineRouteQueryService routeQueryRpc = mock(OnlineRouteQueryService.class);
        OnlineDispatcher onlineDispatcher = mock(OnlineDispatcher.class);
        QueueAdapter queueAdapter = mock(QueueAdapter.class);

        when(routeQueryRpc.findByUser("userB")).thenReturn(List.of());

        DeliveryEventListener listener = new DeliveryEventListener(
                routeQueryRpc, onlineDispatcher, new OfflinePushEventProducer(queueAdapter));
        listener.handle(message(false));

        verify(onlineDispatcher, never()).dispatchMessage(any());
        verify(queueAdapter, never()).send(eq(TopicNames.OFFLINE_PUSH), eq("userB"), any(byte[].class));
    }

    @Test
    void deliveryListenerShouldPropagateNotificationMetadataIntoOfflinePushEvent() throws Exception {
        OnlineRouteQueryService routeQueryRpc = mock(OnlineRouteQueryService.class);
        OnlineDispatcher onlineDispatcher = mock(OnlineDispatcher.class);
        QueueAdapter queueAdapter = mock(QueueAdapter.class);

        when(routeQueryRpc.findByUser("userB")).thenReturn(List.of());

        DeliveryEventListener listener = new DeliveryEventListener(
                routeQueryRpc, onlineDispatcher, new OfflinePushEventProducer(queueAdapter));
        Message m = message(true);
        m.getOptions().setNotification(true);
        m.setChatType(ChatType.NOTIFICATION);
        m.setContentType(ContentType.SYSTEM_NOTIFY);

        listener.handle(m);

        ArgumentCaptor<byte[]> captor = ArgumentCaptor.forClass(byte[].class);
        verify(queueAdapter).send(eq(TopicNames.OFFLINE_PUSH), eq("userB"), captor.capture());
        OfflinePushEvent offlinePushEvent = ProtoOfflinePushEventMapper.parse(captor.getValue());
        assertEquals(true, offlinePushEvent.isNotification());
        assertEquals(ChatType.NOTIFICATION.getCode(), offlinePushEvent.getSessionType());
        assertEquals(ContentType.SYSTEM_NOTIFY.getCode(), offlinePushEvent.getContentType());
        assertEquals("userA", offlinePushEvent.getSenderId());
    }

    @Test
    @SuppressWarnings("unchecked")
    void deliveryListenerShouldPreferDirectRedisRouteReaderOverDubboRpc() throws Exception {
        OnlineRouteQueryService routeQueryRpc = mock(OnlineRouteQueryService.class);
        OnlineDispatcher onlineDispatcher = mock(OnlineDispatcher.class);
        GatewayPushTransport directPush = mock(GatewayPushTransport.class);
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);
        when(redisTemplate.opsForHash()).thenReturn(hashOps);

        ObjectMapper mapper = new ObjectMapper();
        RouteSnapshot active = route("userB", "ios-1");
        active.setGatewayNode("node-a");
        active.setConnectionId("conn-1");
        active.setHeartbeatAt(System.currentTimeMillis());
        Map<Object, Object> entries = new LinkedHashMap<>();
        entries.put("route:ios-1", mapper.writeValueAsString(active));
        entries.put("heartbeat:ios-1", Long.toString(System.currentTimeMillis()));
        when(hashOps.entries(RedisKeys.onlineUser("userB"))).thenReturn(entries);
        when(directPush.isAvailable()).thenReturn(true);
        when(directPush.pushDelivery(eq("node-a"), any(DispatchMessageReq.class)))
                .thenReturn(GatewayPushResult.delivered());

        DirectRedisOnlineRouteReader directReader = new DirectRedisOnlineRouteReader(redisTemplate, mapper, 1800L);
        ObjectProvider<DirectRedisOnlineRouteReader> readerProvider = mock(ObjectProvider.class);
        when(readerProvider.getIfAvailable()).thenReturn(directReader);
        ObjectProvider<GatewayPushTransport> pushProvider = mock(ObjectProvider.class);
        when(pushProvider.getIfAvailable()).thenReturn(directPush);

        DeliveryEventListener listener = new DeliveryEventListener(
                routeQueryRpc,
                readerProvider,
                onlineDispatcher,
                new OfflinePushEventProducer(queueAdapter),
                pushProvider,
                new OfflinePushEventFactory());

        listener.handle(message(true));

        verify(directPush).pushDelivery(eq("node-a"), any(DispatchMessageReq.class));
        verify(routeQueryRpc, never()).findByUser(any());
    }

    @Test
    void deliveryListenerShouldSyncOnlineSenderForPrivateMessageWithoutOfflinePush() {
        OnlineRouteQueryService routeQueryRpc = mock(OnlineRouteQueryService.class);
        OnlineDispatcher onlineDispatcher = mock(OnlineDispatcher.class);
        QueueAdapter queueAdapter = mock(QueueAdapter.class);

        when(routeQueryRpc.findByUser("userB")).thenReturn(List.of(route("userB", "ios-b")));
        when(routeQueryRpc.findByUser("userA")).thenReturn(List.of(route("userA", "desk-a")));
        DispatchMessageResp dispatchResp = new DispatchMessageResp();
        dispatchResp.setResults(List.of(new DispatchResult("conn-1", true, "OK", "delivered")));
        when(onlineDispatcher.dispatchMessage(any())).thenReturn(dispatchResp);

        DeliveryEventListener listener = new DeliveryEventListener(
                routeQueryRpc, onlineDispatcher, new OfflinePushEventProducer(queueAdapter));
        listener.handle(message(true));

        ArgumentCaptor<DispatchMessageReq> captor = ArgumentCaptor.forClass(DispatchMessageReq.class);
        verify(onlineDispatcher, org.mockito.Mockito.times(2)).dispatchMessage(captor.capture());
        List<String> targetUsers = captor.getAllValues().stream().map(DispatchMessageReq::getUserId).toList();
        assertEquals(List.of("userB", "userA"), targetUsers);
        assertEquals(12L, captor.getAllValues().get(1).getPayload().getMsg().getSeq());
        verify(queueAdapter, never()).send(eq(TopicNames.OFFLINE_PUSH), any(), any(byte[].class));
    }

    @Test
    void deliveryListenerShouldNotFailPrimaryDeliveryWhenSenderSyncRouteThrows() {
        OnlineRouteQueryService routeQueryRpc = mock(OnlineRouteQueryService.class);
        OnlineDispatcher onlineDispatcher = mock(OnlineDispatcher.class);
        QueueAdapter queueAdapter = mock(QueueAdapter.class);

        when(routeQueryRpc.findByUser("userB")).thenReturn(List.of(route("userB", "ios-b")));
        when(routeQueryRpc.findByUser("userA")).thenThrow(new IllegalStateException("sender route timeout"));
        DispatchMessageResp dispatchResp = new DispatchMessageResp();
        dispatchResp.setResults(List.of(new DispatchResult("conn-1", true, "OK", "delivered")));
        when(onlineDispatcher.dispatchMessage(any())).thenReturn(dispatchResp);

        DeliveryEventListener listener = new DeliveryEventListener(
                routeQueryRpc, onlineDispatcher, new OfflinePushEventProducer(queueAdapter));
        listener.handle(message(true));

        verify(onlineDispatcher, org.mockito.Mockito.times(1)).dispatchMessage(any(DispatchMessageReq.class));
        verify(queueAdapter, never()).send(eq(TopicNames.OFFLINE_PUSH), eq("userA"), any(byte[].class));
    }

    @Test
    void deliveryListenerShouldNotDuplicateSenderSyncForGroupMessage() {
        OnlineRouteQueryService routeQueryRpc = mock(OnlineRouteQueryService.class);
        OnlineDispatcher onlineDispatcher = mock(OnlineDispatcher.class);
        QueueAdapter queueAdapter = mock(QueueAdapter.class);

        when(routeQueryRpc.findByUser("userB")).thenReturn(List.of(route("userB", "ios-b")));
        when(routeQueryRpc.findByUser("userA")).thenReturn(List.of(route("userA", "desk-a")));
        DispatchMessageResp dispatchResp = new DispatchMessageResp();
        dispatchResp.setResults(List.of(new DispatchResult("conn-1", true, "OK", "delivered")));
        when(onlineDispatcher.dispatchMessage(any())).thenReturn(dispatchResp);

        Message groupMsg = message(true);
        groupMsg.setChatType(ChatType.GROUP);
        groupMsg.setGroupId("group-1");

        DeliveryEventListener listener = new DeliveryEventListener(
                routeQueryRpc, onlineDispatcher, new OfflinePushEventProducer(queueAdapter));
        listener.handle(groupMsg);

        verify(onlineDispatcher, org.mockito.Mockito.times(1)).dispatchMessage(any(DispatchMessageReq.class));
        verify(routeQueryRpc, never()).findByUser("userA");
    }

    @Test
    @SuppressWarnings("unchecked")
    void deliveryListenerShouldBackoffAndRetryOnceOnFullBatchCircuitOpen() {
        OnlineRouteQueryService routeQueryRpc = mock(OnlineRouteQueryService.class);
        OnlineDispatcher onlineDispatcher = mock(OnlineDispatcher.class);
        QueueAdapter queueAdapter = mock(QueueAdapter.class);
        AsyncGatewayPushTransport directPush = mock(AsyncGatewayPushTransport.class);
        ObjectProvider<DirectRedisOnlineRouteReader> readerProvider = mock(ObjectProvider.class);
        ObjectProvider<GatewayPushTransport> pushProvider = mock(ObjectProvider.class);
        when(pushProvider.getIfAvailable()).thenReturn(directPush);

        RouteSnapshot route = route("userB", "ios-b");
        route.setGatewayNode("node-a");
        route.setConnectionId("conn-1");
        when(routeQueryRpc.findByUser("userB")).thenReturn(List.of(route));
        when(directPush.isAvailable()).thenReturn(true);
        when(directPush.supportsBatchDelivery()).thenReturn(true);
        when(directPush.remainingCircuitOpenMillis("node-a")).thenReturn(400L);

        AtomicInteger attempts = new AtomicInteger();
        when(directPush.pushDeliveryAsync(eq("node-a"), any(DispatchMessageReq.class)))
                .thenAnswer(invocation -> attempts.incrementAndGet() == 1
                        ? CompletableFuture.completedFuture(GatewayPushResult.fallback("circuit_open"))
                        : CompletableFuture.completedFuture(GatewayPushResult.delivered()));

        AtomicLong sleptMs = new AtomicLong();
        DeliveryEventListener listener = new DeliveryEventListener(
                routeQueryRpc,
                readerProvider,
                onlineDispatcher,
                new OfflinePushEventProducer(queueAdapter),
                pushProvider,
                new OfflinePushEventFactory()) {
            @Override
            void sleepBackpressure(long waitMs) {
                sleptMs.addAndGet(waitMs);
            }
        };

        listener.handleBatch(List.of(message(false)));

        assertEquals(2, attempts.get());
        assertEquals(450L, sleptMs.get());
        verify(queueAdapter, never()).send(any(), any(), any(byte[].class));
    }

    private static Message message(boolean needOfflinePush) {
        MessageOptions options = new MessageOptions();
        options.setNeedOfflinePush(needOfflinePush);
        options.setNeedOnlinePush(true);

        Message message = new Message();
        message.setSeq(12L);
        message.setClientMsgId("client-1");
        message.setServerMsgId("server-1");
        message.setSenderId("userA");
        message.setReceiverId("userB");
        message.setChatType(ChatType.PRIVATE);
        message.setContentType(ContentType.TEXT);
        message.setContent("hello".getBytes(StandardCharsets.UTF_8));
        message.setSendTime(System.currentTimeMillis());
        message.setOptions(options);
        return message;
    }

    private static RouteSnapshot route(String userId, String deviceId) {
        RouteSnapshot route = new RouteSnapshot();
        route.setUserId(userId);
        route.setDeviceId(deviceId);
        return route;
    }
}
