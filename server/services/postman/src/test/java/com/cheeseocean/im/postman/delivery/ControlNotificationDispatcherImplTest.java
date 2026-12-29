package com.cheeseocean.im.postman.delivery;

import com.cheeseocean.im.common.api.dto.dispatch.ControlNotificationReq;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageReq;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageResp;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchResult;
import com.cheeseocean.im.common.api.dto.route.RouteSnapshot;
import com.cheeseocean.im.common.api.protocol.ServerEnvelope;
import com.cheeseocean.im.common.api.route.OnlineRouteQueryService;
import com.cheeseocean.im.common.api.dispatch.OnlineDispatcher;
import com.cheeseocean.im.common.core.gateway.AsyncGatewayPushTransport;
import com.cheeseocean.im.common.core.gateway.GatewayPushResult;
import com.cheeseocean.im.common.core.gateway.GatewayPushTransport;
import com.cheeseocean.im.common.core.store.route.OnlineRouteService;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * @author xxxcrel
 */
class ControlNotificationDispatcherImplTest {

    @Test
    void shouldPushControlEnvelopeDirectlyToRouteGatewayNode() {
        OnlineRouteQueryService routeQuery = mock(OnlineRouteQueryService.class);
        OnlineDispatcher onlineDispatcher = mock(OnlineDispatcher.class);
        GatewayPushTransport directPush = mock(GatewayPushTransport.class);
        when(routeQuery.findByUser("user-1")).thenReturn(List.of(route("node-a", "conn-a")));
        when(directPush.isAvailable()).thenReturn(true);
        when(directPush.pushDelivery(eq("node-a"), any(DispatchMessageReq.class)))
                .thenReturn(GatewayPushResult.delivered());

        boolean accepted = dispatcher(routeQuery, onlineDispatcher, directPush).dispatch(request());

        assertTrue(accepted);
        verify(directPush).pushDelivery(eq("node-a"), any(DispatchMessageReq.class));
        verify(onlineDispatcher, never()).dispatchMessage(any());
    }

    @Test
    void shouldUseDirectDispatcherForLegacyRouteWithoutGatewayNode() {
        OnlineRouteQueryService routeQuery = mock(OnlineRouteQueryService.class);
        OnlineDispatcher onlineDispatcher = mock(OnlineDispatcher.class);
        when(routeQuery.findByUser("user-1")).thenReturn(List.of(route(null, "conn-a")));
        DispatchMessageResp response = new DispatchMessageResp();
        response.setResults(List.of(new DispatchResult("conn-a", true, "OK", "accepted")));
        when(onlineDispatcher.dispatchMessage(any())).thenReturn(response);

        boolean accepted = dispatcher(routeQuery, onlineDispatcher, null).dispatch(request());

        assertTrue(accepted);
        verify(onlineDispatcher).dispatchMessage(any(DispatchMessageReq.class));
    }

    @Test
    void shouldNotAttemptOfflineFallbackWhenUserHasNoRoute() {
        OnlineRouteQueryService routeQuery = mock(OnlineRouteQueryService.class);
        OnlineDispatcher onlineDispatcher = mock(OnlineDispatcher.class);
        when(routeQuery.findByUser("user-1")).thenReturn(List.of());

        assertFalse(dispatcher(routeQuery, onlineDispatcher, null).dispatch(request()));

        verify(onlineDispatcher, never()).dispatchMessage(any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void dispatchBatchShouldBatchLookupRoutesAndCoalesceDirectPushFramesPerNode() {
        OnlineRouteService routeReader =
                mock(OnlineRouteService.class);
        AsyncGatewayPushTransport directPush =
                mock(AsyncGatewayPushTransport.class);
        when(routeReader.findByUsers(any())).thenReturn(Map.of(
                "user-1", List.of(route("node-a", "conn-1")),
                "user-2", List.of(route("node-a", "conn-2")),
                "user-offline", List.of()));
        when(directPush.isAvailable()).thenReturn(true);
        when(directPush.supportsBatchDelivery()).thenReturn(true);
        when(directPush.pushDeliveryBatchAsync(eq("node-a"), any()))
                .thenReturn(CompletableFuture.completedFuture(
                        List.of(GatewayPushResult.delivered(), GatewayPushResult.delivered())));

        ObjectProvider<OnlineRouteService> routeProvider =
                mock(ObjectProvider.class);
        when(routeProvider.getIfAvailable()).thenReturn(routeReader);
        ObjectProvider<GatewayPushTransport> pushProvider = mock(ObjectProvider.class);
        when(pushProvider.getIfAvailable()).thenReturn(directPush);
        ControlNotificationDispatcherImpl dispatcher = new ControlNotificationDispatcherImpl(routeProvider, pushProvider);

        ControlNotificationReq r1 = request();
        r1.setUserId("user-1");
        ControlNotificationReq r2 = request();
        r2.setUserId("user-2");
        ControlNotificationReq r3 = request();
        r3.setUserId("user-offline");

        List<Boolean> results = dispatcher.dispatchBatch(List.of(r1, r2, r3));

        Assertions.assertEquals(List.of(true, true, false), results);
        verify(routeReader).findByUsers(any());
        verify(directPush).pushDeliveryBatchAsync(eq("node-a"),
                ArgumentMatchers.argThat(list -> list != null && list.size() == 2));
    }

    @Test
    void dispatchAndSingleItemDispatchBatchShouldUseFindByUsersAndAsyncTransport() {
        OnlineRouteService routeReader = mock(OnlineRouteService.class);
        AsyncGatewayPushTransport directPush = mock(AsyncGatewayPushTransport.class);
        when(routeReader.findByUsers(Set.of("user-1")))
                .thenReturn(Map.of("user-1", List.of(route("node-a", "conn-1"))));
        when(directPush.isAvailable()).thenReturn(true);
        when(directPush.supportsBatchDelivery()).thenReturn(true, false);
        when(directPush.pushDeliveryBatchAsync(eq("node-a"), any()))
                .thenReturn(CompletableFuture.completedFuture(List.of(GatewayPushResult.delivered())));
        when(directPush.pushDeliveryAsync(eq("node-a"), any(DispatchMessageReq.class)))
                .thenReturn(CompletableFuture.completedFuture(GatewayPushResult.delivered()));

        ControlNotificationDispatcherImpl dispatcher = dispatcher(routeReader, directPush);

        assertTrue(dispatcher.dispatch(request()));
        assertEquals(List.of(true), dispatcher.dispatchBatch(List.of(request())));

        verify(routeReader, times(2)).findByUsers(Set.of("user-1"));
        verify(routeReader, never()).findByUser(any());
        verify(routeReader, never()).invalidateLocalRoutes(any());
        verify(routeReader, never()).findByUsersFresh(any());
        verify(directPush, never()).pushDelivery(any(), any());
        verify(directPush).pushDeliveryBatchAsync(eq("node-a"),
                ArgumentMatchers.argThat(list -> list != null && list.size() == 1));
        verify(directPush).pushDeliveryAsync(eq("node-a"), any(DispatchMessageReq.class));
    }

    @Test
    void dispatchShouldInvalidateAndRetryWithFreshRouteWhenCachedRouteFails() {
        OnlineRouteService routeReader = mock(OnlineRouteService.class);
        AsyncGatewayPushTransport directPush = mock(AsyncGatewayPushTransport.class);
        when(routeReader.findByUsers(Set.of("user-1")))
                .thenReturn(Map.of("user-1", List.of(route("node-stale", "conn-stale"))));
        when(routeReader.findByUsersFresh(Set.of("user-1")))
                .thenReturn(Map.of("user-1", List.of(route("node-fresh", "conn-fresh"))));
        when(directPush.isAvailable()).thenReturn(true);
        when(directPush.supportsBatchDelivery()).thenReturn(true);
        when(directPush.pushDeliveryBatchAsync(eq("node-stale"), any()))
                .thenReturn(CompletableFuture.completedFuture(List.of(GatewayPushResult.noConn())));
        when(directPush.pushDeliveryBatchAsync(eq("node-fresh"), any()))
                .thenReturn(CompletableFuture.completedFuture(List.of(GatewayPushResult.delivered())));

        ControlNotificationDispatcherImpl dispatcher = dispatcher(routeReader, directPush);

        assertTrue(dispatcher.dispatch(request()));

        verify(routeReader).findByUsers(Set.of("user-1"));
        verify(routeReader, never()).findByUser(any());
        verify(routeReader).invalidateLocalRoutes(Set.of("user-1"));
        verify(routeReader).findByUsersFresh(Set.of("user-1"));
        verify(directPush).pushDeliveryBatchAsync(eq("node-stale"), any());
        verify(directPush).pushDeliveryBatchAsync(eq("node-fresh"),
                ArgumentMatchers.argThat(list -> list != null
                        && list.size() == 1
                        && List.of("conn-fresh").equals(list.get(0).getConnectionIds())));
    }

    @Test
    void dispatchShouldReturnFalseWithoutLoopingWhenFreshRouteIsEmpty() {
        OnlineRouteService routeReader = mock(OnlineRouteService.class);
        AsyncGatewayPushTransport directPush = mock(AsyncGatewayPushTransport.class);
        when(routeReader.findByUsers(Set.of("user-1")))
                .thenReturn(Map.of("user-1", List.of(route("node-stale", "conn-stale"))));
        when(routeReader.findByUsersFresh(Set.of("user-1")))
                .thenReturn(Map.of("user-1", List.of()));
        when(directPush.isAvailable()).thenReturn(true);
        when(directPush.supportsBatchDelivery()).thenReturn(true);
        when(directPush.pushDeliveryBatchAsync(eq("node-stale"), any()))
                .thenReturn(CompletableFuture.completedFuture(List.of(GatewayPushResult.noConn())));

        ControlNotificationDispatcherImpl dispatcher = dispatcher(routeReader, directPush);

        assertFalse(dispatcher.dispatch(request()));

        verify(routeReader).findByUsers(Set.of("user-1"));
        verify(routeReader).invalidateLocalRoutes(Set.of("user-1"));
        verify(routeReader).findByUsersFresh(Set.of("user-1"));
        verify(directPush, times(1)).pushDeliveryBatchAsync(any(), any());
    }

    @Test
    void dispatchBatchWithPreloadedRoutesRefreshesOnlyFailedNotifications() {
        OnlineRouteService routeReader = mock(OnlineRouteService.class);
        AsyncGatewayPushTransport directPush = mock(AsyncGatewayPushTransport.class);
        when(routeReader.findByUsersFresh(Set.of("user-1")))
                .thenReturn(Map.of("user-1", List.of(route("node-fresh", "conn-fresh"))));
        when(directPush.isAvailable()).thenReturn(true);
        when(directPush.supportsBatchDelivery()).thenReturn(true);
        when(directPush.pushDeliveryBatchAsync(eq("node-stale"), any()))
                .thenReturn(CompletableFuture.completedFuture(List.of(
                        GatewayPushResult.noConn(), GatewayPushResult.noConn())));
        when(directPush.pushDeliveryBatchAsync(eq("node-active"), any()))
                .thenReturn(CompletableFuture.completedFuture(List.of(GatewayPushResult.delivered())));
        when(directPush.pushDeliveryBatchAsync(eq("node-fresh"), any()))
                .thenReturn(CompletableFuture.completedFuture(List.of(GatewayPushResult.delivered())));

        ControlNotificationDispatcherImpl dispatcher = dispatcher(routeReader, directPush);
        Map<String, List<RouteSnapshot>> preloadedRoutes = Map.of(
                "user-1", List.of(route("node-stale", "conn-1")),
                "user-2", List.of(route("node-stale", "conn-2"), route("node-active", "conn-3")));
        ControlNotificationReq partiallyDelivered = request();
        partiallyDelivered.setUserId("user-2");

        List<Boolean> results = dispatcher.dispatchBatchWithPreloadedRoutes(
                List.of(request(), partiallyDelivered), preloadedRoutes);

        assertEquals(List.of(true, true), results);
        verify(routeReader, never()).findByUsers(any());
        verify(routeReader, never()).findByUser(any());
        verify(routeReader).invalidateLocalRoutes(Set.of("user-1", "user-2"));
        verify(routeReader).findByUsersFresh(Set.of("user-1"));
        verify(directPush).pushDeliveryBatchAsync(eq("node-active"), any());
        verify(directPush).pushDeliveryBatchAsync(eq("node-fresh"),
                ArgumentMatchers.argThat(list -> list.size() == 1 && "user-1".equals(list.getFirst().getUserId())));
    }

    @SuppressWarnings("unchecked")
    private static ControlNotificationDispatcherImpl dispatcher(
            OnlineRouteService routeReader,
            GatewayPushTransport directPush) {
        ObjectProvider<OnlineRouteService> routeProvider = mock(ObjectProvider.class);
        when(routeProvider.getIfAvailable()).thenReturn(routeReader);
        ObjectProvider<GatewayPushTransport> pushProvider = mock(ObjectProvider.class);
        when(pushProvider.getIfAvailable()).thenReturn(directPush);
        return new ControlNotificationDispatcherImpl(routeProvider, pushProvider);
    }

    private static ControlNotificationDispatcherImpl dispatcher(
            OnlineRouteQueryService routeQuery,
            OnlineDispatcher onlineDispatcher,
            GatewayPushTransport directPush) {
        @SuppressWarnings("unchecked")
        ObjectProvider<GatewayPushTransport> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(directPush);
        ControlNotificationDispatcherImpl dispatcher = new ControlNotificationDispatcherImpl(provider);
        ReflectionTestUtils.setField(dispatcher, "onlineRouteQueryService", routeQuery);
        ReflectionTestUtils.setField(dispatcher, "onlineDispatcher", onlineDispatcher);
        return dispatcher;
    }

    private static ControlNotificationReq request() {
        ControlNotificationReq request = new ControlNotificationReq();
        request.setUserId("user-1");
        request.setDeliveryId("read:s:user-1:user-2:user-1:10");
        request.setEnvelope(ServerEnvelope.error("request-1", 400, "ignored"));
        return request;
    }

    private static RouteSnapshot route(String gatewayNode, String connectionId) {
        RouteSnapshot route = new RouteSnapshot();
        route.setUserId("user-1");
        route.setGatewayNode(gatewayNode);
        route.setConnectionId(connectionId);
        return route;
    }
}
