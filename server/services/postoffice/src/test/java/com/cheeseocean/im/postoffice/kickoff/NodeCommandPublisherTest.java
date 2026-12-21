package com.cheeseocean.im.postoffice.kickoff;

import com.cheeseocean.im.common.api.dto.user.KickoffCommand;
import com.cheeseocean.im.common.core.gateway.GatewayPushFailureReason;
import com.cheeseocean.im.common.core.gateway.GatewayPushResult;
import com.cheeseocean.im.common.core.gateway.GatewayPushTransport;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * @author xxxcrel
 */
class NodeCommandPublisherTest {

    @Test
    void publishKickoffRoutesThroughGatewayPushTransport() {
        GatewayPushTransport transport = mock(GatewayPushTransport.class);
        KickoffCommand command = new KickoffCommand();
        command.setUserId("u1");
        command.setSessionId("s1");
        when(transport.isAvailable()).thenReturn(true);
        when(transport.pushKickoff("gw-2", command)).thenReturn(GatewayPushResult.delivered());

        NodeCommandPublisher publisher = new NodeCommandPublisher(provider(transport));

        assertTrue(publisher.publishKickoff("gw-2", command));
        verify(transport).pushKickoff("gw-2", command);
    }

    @Test
    void publishKickoffReturnsFalseWhenTransportUnavailableOrFailed() {
        GatewayPushTransport transport = mock(GatewayPushTransport.class);
        KickoffCommand command = new KickoffCommand();
        command.setUserId("u1");
        when(transport.isAvailable()).thenReturn(true);
        when(transport.pushKickoff("gw-2", command))
                .thenReturn(GatewayPushResult.fallback(GatewayPushFailureReason.TIMEOUT));

        NodeCommandPublisher publisher = new NodeCommandPublisher(provider(transport));
        assertFalse(publisher.publishKickoff("gw-2", command));

        NodeCommandPublisher noTransport = new NodeCommandPublisher(provider(null));
        assertFalse(noTransport.publishKickoff("gw-2", command));
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(value);
        return provider;
    }
}
