package com.cheeseocean.im.postoffice.push;

import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageReq;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchMessageResp;
import com.cheeseocean.im.common.api.dto.dispatch.DispatchResult;
import com.cheeseocean.im.common.api.enums.DispatchResultCode;
import com.cheeseocean.im.common.api.enums.GatewayPushStatus;
import com.cheeseocean.im.common.core.gateway.GatewayPushResult;
import com.cheeseocean.im.common.core.gateway.LocalGatewayDeliveryHandler;
import com.cheeseocean.im.common.core.node.LifecycleStateProvider;
import com.cheeseocean.im.common.core.node.NodeIdentityProvider;
import com.cheeseocean.im.postoffice.connection.ConnectionManager;
import com.cheeseocean.im.postoffice.delivery.AsyncOnlineDispatcher;
import com.cheeseocean.im.postoffice.server.NettyTransportSupport;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;

import java.lang.reflect.Constructor;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 验证本地直推处理器与 {@link GatewayPushServer} Spring 注入均强制绑定 {@link AsyncOnlineDispatcher}，
 * 避免在 {@code bootstrap-all} 中被仅暴露 {@code OnlineDispatcher} 父接口的 Dubbo 同步代理吞掉异步分支。
 *
 * @author xxxcrel
 */
class PostOfficeGatewayPushConfigurationTest {

    @Test
    void localGatewayDeliveryHandlerShouldInvokeAsyncDispatcherAndNeverFallbackToSyncDispatch() {
        NodeIdentityProvider nodeIdentityProvider = mock(NodeIdentityProvider.class);
        when(nodeIdentityProvider.getNodeId()).thenReturn("node-local-1");

        AsyncOnlineDispatcher asyncDispatcher = mock(AsyncOnlineDispatcher.class);
        DispatchMessageResp resp = new DispatchMessageResp();
        resp.setResults(List.of(new DispatchResult("conn-1", true, DispatchResultCode.OK.getCode(), "ok")));
        when(asyncDispatcher.dispatchMessageAsync(any()))
                .thenReturn(CompletableFuture.completedFuture(resp));

        @SuppressWarnings("unchecked")
        ObjectProvider<LifecycleStateProvider> lifecycleProvider = mock(ObjectProvider.class);
        when(lifecycleProvider.getIfAvailable()).thenReturn(null);

        PostOfficeGatewayPushConfiguration configuration = new PostOfficeGatewayPushConfiguration();
        LocalGatewayDeliveryHandler handler = configuration.postOfficeLocalGatewayDeliveryHandler(
                nodeIdentityProvider, asyncDispatcher, lifecycleProvider);

        assertEquals("node-local-1", handler.localNodeId());

        DispatchMessageReq req = new DispatchMessageReq();
        req.setUserId("u1");
        GatewayPushResult result = handler.dispatchLocalAsync(req).join();

        assertNotNull(result);
        assertEquals(GatewayPushStatus.DELIVERED, result.status());
        verify(asyncDispatcher, times(1)).dispatchMessageAsync(req);
        verify(asyncDispatcher, never()).dispatchMessage(any());
    }

    @Test
    void localGatewayDeliveryHandlerShouldClassifyNoConnAsRejectedWhileDraining() {
        NodeIdentityProvider nodeIdentityProvider = mock(NodeIdentityProvider.class);
        when(nodeIdentityProvider.getNodeId()).thenReturn("node-drain-1");

        AsyncOnlineDispatcher asyncDispatcher = mock(AsyncOnlineDispatcher.class);
        DispatchMessageResp resp = new DispatchMessageResp();
        resp.setResults(List.of(new DispatchResult(
                "conn-missing", false, DispatchResultCode.CONNECTION_NOT_FOUND.getCode(), "missing")));
        when(asyncDispatcher.dispatchMessageAsync(any()))
                .thenReturn(CompletableFuture.completedFuture(resp));

        LifecycleStateProvider lifecycle = mock(LifecycleStateProvider.class);
        when(lifecycle.isDrainingOrStopping()).thenReturn(true);
        @SuppressWarnings("unchecked")
        ObjectProvider<LifecycleStateProvider> lifecycleProvider = mock(ObjectProvider.class);
        when(lifecycleProvider.getIfAvailable()).thenReturn(lifecycle);

        PostOfficeGatewayPushConfiguration configuration = new PostOfficeGatewayPushConfiguration();
        LocalGatewayDeliveryHandler handler = configuration.postOfficeLocalGatewayDeliveryHandler(
                nodeIdentityProvider, asyncDispatcher, lifecycleProvider);

        GatewayPushResult result = handler.dispatchLocalAsync(new DispatchMessageReq()).join();

        assertEquals(GatewayPushStatus.REJECTED, result.status());
        verify(asyncDispatcher, never()).dispatchMessage(any());
    }

    @Test
    void gatewayPushServerAutowiredConstructorShouldRequireAsyncOnlineDispatcher() {
        List<Constructor<?>> autowiredConstructors = Arrays.stream(GatewayPushServer.class.getDeclaredConstructors())
                .filter(ctor -> ctor.isAnnotationPresent(Autowired.class))
                .toList();
        assertEquals(1, autowiredConstructors.size());
        Constructor<?> springCtor = autowiredConstructors.get(0);
        assertTrue(Arrays.asList(springCtor.getParameterTypes()).contains(AsyncOnlineDispatcher.class));

        GatewayPushServer server = new GatewayPushServer(
                new GatewayPushServerProperties(),
                mock(NettyTransportSupport.class),
                mock(AsyncOnlineDispatcher.class),
                mock(ConnectionManager.class),
                mock(NodeIdentityProvider.class),
                null,
                null);
        assertNotNull(server);
    }
}
