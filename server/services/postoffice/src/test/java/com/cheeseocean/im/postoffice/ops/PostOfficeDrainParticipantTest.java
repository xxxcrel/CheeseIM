package com.cheeseocean.im.postoffice.ops;

import com.cheeseocean.im.postoffice.connection.UserConnection;
import com.cheeseocean.im.postoffice.connection.ConnectionManager;
import com.cheeseocean.im.common.api.protocol.ServerEnvelope;
import com.cheeseocean.im.common.core.ops.OpsConstants;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link PostOfficeDrainParticipant} 单元测试，覆盖优雅排空广播与停机残余连接清理。
 *
 * @author xxxcrel
 */
class PostOfficeDrainParticipantTest {

    @Test
    void drainParticipantShouldBroadcastGoawayAndCloseRemainingOnStop() {
        ConnectionManager connectionManager = mock(ConnectionManager.class);
        PostOfficeDrainParticipant participant = new PostOfficeDrainParticipant(connectionManager);

        assertEquals(OpsConstants.DRAIN_POSTOFFICE_CONNECTIONS, participant.name());
        assertEquals(10, participant.order());

        EmbeddedChannel activeChannel = new EmbeddedChannel();
        UserConnection activeConn = new UserConnection();
        activeConn.setConnectionId("c-active");
        activeConn.setChannel(activeChannel);

        UserConnection inactiveConn = new UserConnection();
        inactiveConn.setConnectionId("c-inactive");

        when(connectionManager.snapshotConnections()).thenReturn(List.of(activeConn, inactiveConn));

        participant.onDrainStart(Duration.ofSeconds(12));
        verify(connectionManager).sendMessageToConnection(eq(activeConn), any(ServerEnvelope.class));
        verify(connectionManager, never()).sendMessageToConnection(eq(inactiveConn), any(ServerEnvelope.class));

        participant.onStop();
        verify(connectionManager).closeConnectionSilently(eq(activeConn), any());
        verify(connectionManager).closeConnectionSilently(eq(inactiveConn), any());

        activeChannel.close();
    }
}
