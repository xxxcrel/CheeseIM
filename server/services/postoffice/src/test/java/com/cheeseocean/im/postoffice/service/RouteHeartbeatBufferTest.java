package com.cheeseocean.im.postoffice.service;

import com.cheeseocean.im.common.core.store.route.OnlineRouteHeartbeatWriter;
import com.cheeseocean.im.common.core.store.route.RouteHeartbeat;
import com.cheeseocean.im.postoffice.config.ServerProperties;
import com.cheeseocean.im.postoffice.connection.ConnectionManager;
import com.cheeseocean.im.postoffice.connection.UserConnection;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link RouteHeartbeatBuffer} 单元测试，覆盖路由心跳记录、失效过滤、移除与全量兜底刷新。
 *
 * @author xxxcrel
 */
class RouteHeartbeatBufferTest {

    @Test
    @SuppressWarnings("unchecked")
    void recordShouldIgnoreInvalidConnections() {
        OnlineRouteHeartbeatWriter writer = mock(OnlineRouteHeartbeatWriter.class);
        ServerProperties properties = new ServerProperties();
        ObjectProvider<ConnectionManager> provider = mock(ObjectProvider.class);
        RouteHeartbeatBuffer buffer = new RouteHeartbeatBuffer(writer, properties, provider);

        buffer.record(null);

        UserConnection missingUser = new UserConnection();
        missingUser.setConnectionID("conn-1");
        missingUser.setDeviceId("dev-1");
        buffer.record(missingUser);

        UserConnection missingDevice = new UserConnection();
        missingDevice.setConnectionID("conn-2");
        missingDevice.setUserID("u1");
        buffer.record(missingDevice);

        buffer.flushDue();
        verify(writer, never()).refreshBatch(anyList());
        buffer.shutdown();
    }

    @Test
    @SuppressWarnings("unchecked")
    void stageFullRefreshIfDueShouldRefreshOnlyActiveAuthenticatedConnections() {
        OnlineRouteHeartbeatWriter writer = mock(OnlineRouteHeartbeatWriter.class);
        ConnectionManager connectionManager = mock(ConnectionManager.class);
        ObjectProvider<ConnectionManager> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(connectionManager);

        ServerProperties properties = new ServerProperties();
        properties.getRouteHeartbeat().setPersistIntervalMs(30_000L);
        properties.getRouteHeartbeat().setFlushBatchSize(100);

        EmbeddedChannel activeChannel = new EmbeddedChannel();
        UserConnection activeConn = new UserConnection();
        activeConn.setConnectionID("conn-active");
        activeConn.setUserID("u1");
        activeConn.setDeviceId("dev-1");
        activeConn.setSessionId("sess-1");
        activeConn.setAuthenticated("token-1");
        activeConn.setChannel(activeChannel);
        activeConn.setLastActiveTime(123456L);

        UserConnection unauthenticatedConn = new UserConnection();
        unauthenticatedConn.setConnectionID("conn-unauth");
        unauthenticatedConn.setUserID("u2");
        unauthenticatedConn.setDeviceId("dev-2");
        unauthenticatedConn.setChannel(new EmbeddedChannel());

        UserConnection closedConn = new UserConnection();
        closedConn.setConnectionID("conn-closed");
        closedConn.setUserID("u3");
        closedConn.setDeviceId("dev-3");
        closedConn.setAuthenticated("token-3");

        when(connectionManager.activeConnections())
                .thenReturn(List.of(activeConn, unauthenticatedConn, closedConn));
        when(connectionManager.getConnection("conn-active")).thenReturn(activeConn);

        RouteHeartbeatBuffer buffer = new RouteHeartbeatBuffer(writer, properties, provider);
        long triggerNow = System.currentTimeMillis() + 35_000L;
        buffer.stageFullRefreshIfDue(triggerNow);

        // 兜底刷新分布在 [triggerNow, triggerNow + persistIntervalMillis / 2] 内，推进到窗口末端触发批刷
        buffer.flushDueAt(triggerNow + 20_000L);
        ArgumentCaptor<List<RouteHeartbeat>> captor = ArgumentCaptor.forClass(List.class);
        verify(writer).refreshBatch(captor.capture());
        assertEquals(1, captor.getValue().size());
        assertEquals("conn-active", captor.getValue().getFirst().connectionId());

        buffer.shutdown();
        activeChannel.close();
    }

    @Test
    @SuppressWarnings("unchecked")
    void recordAndRemoveShouldRespectActiveFilterOnFlush() {
        OnlineRouteHeartbeatWriter writer = mock(OnlineRouteHeartbeatWriter.class);
        ConnectionManager connectionManager = mock(ConnectionManager.class);
        ObjectProvider<ConnectionManager> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(connectionManager);

        ServerProperties properties = new ServerProperties();
        RouteHeartbeatBuffer buffer = new RouteHeartbeatBuffer(writer, properties, provider);

        UserConnection conn = new UserConnection();
        conn.setConnectionID("conn-1");
        conn.setUserID("u1");
        conn.setDeviceId("dev-1");
        conn.setSessionId("sess-1");
        conn.setLastActiveTime(1000L);

        buffer.record(conn);
        buffer.remove("conn-1");
        buffer.flushDue();

        ArgumentCaptor<List<RouteHeartbeat>> captor = ArgumentCaptor.forClass(List.class);
        verify(writer, never()).refreshBatch(captor.capture());
        assertEquals(0, captor.getAllValues().size());
        buffer.shutdown();
    }
}
