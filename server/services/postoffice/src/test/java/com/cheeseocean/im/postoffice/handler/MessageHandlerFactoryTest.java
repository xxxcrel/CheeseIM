package com.cheeseocean.im.postoffice.handler;

import com.cheeseocean.im.common.api.enums.CommandType;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * @author xxxcrel
 */
class MessageHandlerFactoryTest {

    @Test
    void shouldDispatchHandlersByCommandType() {
        MessageHandler authHandler = mock(MessageHandler.class);
        MessageHandler heartbeatHandler = mock(MessageHandler.class);
        MessageHandler chatHandler = mock(MessageHandler.class);

        when(authHandler.getSupportedCommand()).thenReturn(CommandType.AUTH);
        when(heartbeatHandler.getSupportedCommand()).thenReturn(CommandType.HEARTBEAT);
        when(chatHandler.getSupportedCommand()).thenReturn(CommandType.CHAT_SEND);

        MessageHandlerFactory factory = new MessageHandlerFactory(List.of(authHandler, heartbeatHandler, chatHandler));
        factory.init();

        assertSame(authHandler, factory.getHandler(CommandType.AUTH));
        assertSame(heartbeatHandler, factory.getHandler(CommandType.HEARTBEAT));
        assertSame(chatHandler, factory.getHandler(CommandType.CHAT_SEND));
        assertTrue(factory.isSupported(CommandType.AUTH));
        assertFalse(factory.isSupported(CommandType.CHAT_REVOKE));
    }
}
