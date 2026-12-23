package com.cheeseocean.im.postoffice.kickoff;

import com.cheeseocean.im.common.api.dto.route.RouteSnapshot;
import com.cheeseocean.im.common.api.dto.user.KickoffCommand;
import com.cheeseocean.im.common.core.store.route.OnlineRouteService;
import com.cheeseocean.im.postoffice.config.NodeIdentityProvider;
import com.cheeseocean.im.postoffice.connection.ConnectionManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link KickoffCommandServiceImpl} 与 {@link LocalKickoffExecutor} 单元测试。
 *
 * @author xxxcrel
 */
class KickoffCommandServiceImplTest {

    @Test
    void kickoffShouldIgnoreBlankOrNullCommands() {
        ConnectionManager connectionManager = mock(ConnectionManager.class);
        OnlineRouteService routeService = mock(OnlineRouteService.class);
        NodeIdentityProvider nodeIdentity = mock(NodeIdentityProvider.class);
        NodeCommandPublisher publisher = mock(NodeCommandPublisher.class);
        KickoffCommandServiceImpl service = new KickoffCommandServiceImpl(
                connectionManager, provider(routeService), nodeIdentity, provider(publisher));

        service.kickoffBySession(null);
        service.kickoffBySession(new KickoffCommand());
        service.kickoffByUser(null);
        service.kickoffByUser(new KickoffCommand());
        KickoffCommand missingDevice = new KickoffCommand();
        missingDevice.setUserId("u1");
        service.kickoffByDevice(null);
        service.kickoffByDevice(missingDevice);

        verifyNoInteractions(connectionManager, routeService, publisher);
    }

    @Test
    void kickoffShouldFallbackLocallyWhenRoutesEmptyOrLookupThrows() {
        ConnectionManager connectionManager = mock(ConnectionManager.class);
        OnlineRouteService routeService = mock(OnlineRouteService.class);
        NodeIdentityProvider nodeIdentity = mock(NodeIdentityProvider.class);
        NodeCommandPublisher publisher = mock(NodeCommandPublisher.class);
        KickoffCommandServiceImpl service = new KickoffCommandServiceImpl(
                connectionManager, provider(routeService), nodeIdentity, provider(publisher));

        when(routeService.findBySession("s1")).thenReturn(List.of());
        KickoffCommand bySession = new KickoffCommand();
        bySession.setSessionId("s1");
        bySession.setReason("revoked");
        service.kickoffBySession(bySession);
        verify(connectionManager).kickSessionConnections("s1", "revoked");

        when(routeService.findByUser("u1")).thenThrow(new RuntimeException("redis down"));
        KickoffCommand byUser = new KickoffCommand();
        byUser.setUserId("u1");
        byUser.setReason("banned");
        service.kickoffByUser(byUser);
        verify(connectionManager).kickUserConnections("u1", "banned");

        KickoffCommand byDevice = new KickoffCommand();
        byDevice.setUserId("u1");
        byDevice.setDeviceId("d1");
        byDevice.setReason("replaced");
        service.kickoffByDevice(byDevice);
        verify(connectionManager).kickDeviceConnections("u1", "d1", "replaced");
    }

    @Test
    void kickoffShouldRouteLocalAndRemoteNodesAndThrowOnRemoteFailure() {
        ConnectionManager connectionManager = mock(ConnectionManager.class);
        OnlineRouteService routeService = mock(OnlineRouteService.class);
        NodeIdentityProvider nodeIdentity = mock(NodeIdentityProvider.class);
        when(nodeIdentity.getNodeId()).thenReturn("gw-1");
        NodeCommandPublisher publisher = mock(NodeCommandPublisher.class);
        KickoffCommandServiceImpl service = new KickoffCommandServiceImpl(
                connectionManager, provider(routeService), nodeIdentity, provider(publisher));

        RouteSnapshot localRoute = new RouteSnapshot();
        localRoute.setGatewayNode("gw-1");
        localRoute.setDeviceId("d1");
        RouteSnapshot remoteRoute = new RouteSnapshot();
        remoteRoute.setGatewayNode("gw-2");
        remoteRoute.setDeviceId("d1");
        when(routeService.findByUser("u1")).thenReturn(List.of(localRoute, remoteRoute));

        KickoffCommand command = new KickoffCommand();
        command.setUserId("u1");
        command.setDeviceId("d1");
        command.setReason("kick");

        when(publisher.publishKickoff("gw-2", command)).thenReturn(true);
        service.kickoffByDevice(command);
        verify(connectionManager).kickDeviceConnections("u1", "d1", "kick");
        verify(publisher).publishKickoff("gw-2", command);

        when(publisher.publishKickoff("gw-2", command)).thenReturn(false);
        assertThrows(IllegalStateException.class, () -> service.kickoffByDevice(command));
    }

    @Test
    void localKickoffExecutorShouldDispatchAllFourGranularities() {
        ConnectionManager connectionManager = mock(ConnectionManager.class);

        KickoffCommand byConn = new KickoffCommand();
        byConn.setConnectionId("c1");
        byConn.setLoginLeaseGeneration(3L);
        byConn.setReason("dup");
        LocalKickoffExecutor.execute(connectionManager, byConn);
        verify(connectionManager).kickConnectionById("c1", 3L, "dup");

        KickoffCommand byDevice = new KickoffCommand();
        byDevice.setUserId("u1");
        byDevice.setDeviceId("d1");
        byDevice.setReason("dev");
        LocalKickoffExecutor.execute(connectionManager, byDevice);
        verify(connectionManager).kickDeviceConnections("u1", "d1", "dev");

        KickoffCommand bySession = new KickoffCommand();
        bySession.setSessionId("s1");
        bySession.setReason("sess");
        LocalKickoffExecutor.execute(connectionManager, bySession);
        verify(connectionManager).kickSessionConnections("s1", "sess");

        KickoffCommand byUser = new KickoffCommand();
        byUser.setUserId("u2");
        byUser.setReason("user");
        LocalKickoffExecutor.execute(connectionManager, byUser);
        verify(connectionManager).kickUserConnections("u2", "user");
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(value);
        return provider;
    }
}
