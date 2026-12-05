package com.cheeseocean.im.postman.listener;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.MessageOptions;
import com.cheeseocean.im.common.api.dto.route.RouteSnapshot;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.OfflinePushTriggerReason;
import com.cheeseocean.im.common.api.route.OnlineRouteQueryService;
import com.cheeseocean.im.common.api.rpc.NodeDeliveryService;
import com.cheeseocean.im.common.api.rpc.OnlineDispatcher;
import com.cheeseocean.im.common.core.gateway.GatewayPushResult;
import com.cheeseocean.im.common.core.gateway.GatewayPushTransport;
import com.cheeseocean.im.postman.delivery.OfflinePushCompensationService;
import com.cheeseocean.im.postman.delivery.OfflinePushEventFactory;
import com.cheeseocean.im.postman.route.DirectRedisOnlineRouteReader;
import com.cheeseocean.im.postman.sender.OfflinePushEventProducer;
import com.cheeseocean.im.postman.state.NodeDeliveryPendingStore;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DeliveryEventListenerDirectPushTest {

    @Test
    void directDeliveredSkipsNodeQueueAndCompensation() {
        OnlineRouteQueryService routeQuery = mock(OnlineRouteQueryService.class);
        NodeDeliveryService nodeDelivery = mock(NodeDeliveryService.class);
        GatewayPushTransport directPush = mock(GatewayPushTransport.class);
        OfflinePushCompensationService compensation = mock(OfflinePushCompensationService.class);
        OfflinePushEventProducer offlineProducer = mock(OfflinePushEventProducer.class);

        when(routeQuery.findByUser("u2")).thenReturn(List.of(route("u2", "c1", "gw-1")));
        when(directPush.isAvailable()).thenReturn(true);
        when(directPush.pushDelivery(eq("gw-1"), any())).thenReturn(GatewayPushResult.delivered());

        DeliveryEventListener listener = new DeliveryEventListener(
                routeQuery,
                provider(null),
                mock(OnlineDispatcher.class),
                offlineProducer,
                provider(nodeDelivery),
                provider(directPush),
                provider(compensation),
                new OfflinePushEventFactory(),
                90_000L);

        listener.handle(message("m1", "u2"));

        verify(directPush).pushDelivery(eq("gw-1"), any());
        verify(nodeDelivery, never()).deliver(any(), any());
        verify(compensation, never()).register(any(), any(), anyList(), any(), anyLong());
        verify(offlineProducer, never()).publish(any(), any());
    }

    @Test
    void allNodesTerminalMissTriggersImmediateOfflinePushWithoutPendingWait() {
        OnlineRouteQueryService routeQuery = mock(OnlineRouteQueryService.class);
        NodeDeliveryService nodeDelivery = mock(NodeDeliveryService.class);
        GatewayPushTransport directPush = mock(GatewayPushTransport.class);
        OfflinePushCompensationService compensation = mock(OfflinePushCompensationService.class);
        OfflinePushEventProducer offlineProducer = mock(OfflinePushEventProducer.class);

        when(routeQuery.findByUser("u2")).thenReturn(List.of(route("u2", "c1", "gw-1")));
        when(directPush.isAvailable()).thenReturn(true);
        when(directPush.pushDelivery(eq("gw-1"), any())).thenReturn(GatewayPushResult.noConn());

        DeliveryEventListener listener = new DeliveryEventListener(
                routeQuery,
                provider(null),
                mock(OnlineDispatcher.class),
                offlineProducer,
                provider(nodeDelivery),
                provider(directPush),
                provider(compensation),
                new OfflinePushEventFactory(),
                90_000L);

        listener.handle(message("m2", "u2"));

        verify(nodeDelivery, never()).deliver(any(), any());
        verify(compensation, never()).register(any(), any(), anyList(), any(), anyLong());
        verify(offlineProducer).publish(eq("u2"), any());
    }

    @Test
    void transportFallbackSeamlesslyEnqueuesToNodeQueueAndRegistersCompensation() {
        OnlineRouteQueryService routeQuery = mock(OnlineRouteQueryService.class);
        NodeDeliveryService nodeDelivery = mock(NodeDeliveryService.class);
        GatewayPushTransport directPush = mock(GatewayPushTransport.class);
        OfflinePushCompensationService compensation = mock(OfflinePushCompensationService.class);
        OfflinePushEventProducer offlineProducer = mock(OfflinePushEventProducer.class);

        when(routeQuery.findByUser("u2")).thenReturn(List.of(route("u2", "c1", "gw-1")));
        when(directPush.isAvailable()).thenReturn(true);
        when(directPush.pushDelivery(eq("gw-1"), any())).thenReturn(GatewayPushResult.fallback("timeout"));
        when(compensation.register(eq("m3"), eq("u2"), eq(List.of("gw-1")), any(), anyLong()))
                .thenReturn(NodeDeliveryPendingStore.Registration.NEW);
        when(nodeDelivery.deliver(eq("gw-1"), any())).thenReturn(true);

        DeliveryEventListener listener = new DeliveryEventListener(
                routeQuery,
                provider(null),
                mock(OnlineDispatcher.class),
                offlineProducer,
                provider(nodeDelivery),
                provider(directPush),
                provider(compensation),
                new OfflinePushEventFactory(),
                90_000L);

        listener.handle(message("m3", "u2"));

        verify(compensation).register(eq("m3"), eq("u2"), eq(List.of("gw-1")), any(), anyLong());
        verify(nodeDelivery).deliver(eq("gw-1"), any());
        verify(offlineProducer, never()).publish(any(), any());
    }

    private static RouteSnapshot route(String userId, String connId, String nodeId) {
        RouteSnapshot route = new RouteSnapshot();
        route.setUserId(userId);
        route.setConnectionId(connId);
        route.setGatewayNode(nodeId);
        route.setDeliveryOutcomeVersion(RouteSnapshot.DELIVERY_OUTCOME_VERSION_1);
        return route;
    }

    private static Message message(String id, String receiverId) {
        Message message = new Message();
        message.setServerMsgId(id);
        message.setSenderId("u1");
        message.setReceiverId(receiverId);
        message.setChatType(ChatType.PRIVATE);
        message.setContentType(ContentType.TEXT);
        message.setSeq(1L);
        MessageOptions options = new MessageOptions();
        options.setNeedOfflinePush(true);
        message.setOptions(options);
        return message;
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(value);
        return provider;
    }
}
