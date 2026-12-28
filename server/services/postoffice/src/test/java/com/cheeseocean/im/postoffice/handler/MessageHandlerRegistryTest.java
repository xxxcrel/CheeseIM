package com.cheeseocean.im.postoffice.handler;

import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.api.protocol.ClientEnvelope;
import com.cheeseocean.im.postoffice.connection.UserConnection;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link MessageHandlerRegistry} 单元测试，覆盖正常派发、重复注册快速失败、空命令忽略与未知命令查询。
 *
 * @author xxxcrel
 */
class MessageHandlerRegistryTest {

    @Test
    void shouldDispatchHandlersByCommandType() {
        MessageHandler authHandler = mock(MessageHandler.class);
        MessageHandler heartbeatHandler = mock(MessageHandler.class);
        MessageHandler chatHandler = mock(MessageHandler.class);

        when(authHandler.getSupportedCommand()).thenReturn(CommandType.AUTH);
        when(heartbeatHandler.getSupportedCommand()).thenReturn(CommandType.HEARTBEAT);
        when(chatHandler.getSupportedCommand()).thenReturn(CommandType.CHAT_SEND);

        MessageHandlerRegistry registry = new MessageHandlerRegistry(List.of(authHandler, heartbeatHandler, chatHandler));
        registry.init();

        assertSame(authHandler, registry.getHandler(CommandType.AUTH));
        assertSame(heartbeatHandler, registry.getHandler(CommandType.HEARTBEAT));
        assertSame(chatHandler, registry.getHandler(CommandType.CHAT_SEND));
        assertTrue(registry.isSupported(CommandType.AUTH));
        assertFalse(registry.isSupported(CommandType.CHAT_REVOKE));
        assertNull(registry.getHandler(CommandType.CHAT_REVOKE));
        assertNull(registry.getHandler(null));
        assertFalse(registry.isSupported(null));
    }

    @Test
    void shouldSkipNullCommandHandlerWithoutBlockingValidHandlers() {
        MessageHandler nullHandler = mock(MessageHandler.class);
        MessageHandler authHandler = mock(MessageHandler.class);
        when(nullHandler.getSupportedCommand()).thenReturn(null);
        when(authHandler.getSupportedCommand()).thenReturn(CommandType.AUTH);

        MessageHandlerRegistry registry = new MessageHandlerRegistry(List.of(nullHandler, authHandler));
        registry.init();

        assertSame(authHandler, registry.getHandler(CommandType.AUTH));
        assertNull(registry.getHandler(null));
    }

    @Test
    void shouldFailFastOnDuplicateCommandInForwardAndReverseOrder() {
        MessageHandler first = new FirstChatSendHandler();
        MessageHandler second = new SecondChatSendHandler();

        MessageHandlerRegistry forward = new MessageHandlerRegistry(List.of(first, second));
        IllegalStateException forwardEx = assertThrows(IllegalStateException.class, forward::init);
        assertTrue(forwardEx.getMessage().contains(CommandType.CHAT_SEND.name()));
        assertTrue(forwardEx.getMessage().contains(FirstChatSendHandler.class.getName()));
        assertTrue(forwardEx.getMessage().contains(SecondChatSendHandler.class.getName()));

        MessageHandlerRegistry reverse = new MessageHandlerRegistry(List.of(second, first));
        IllegalStateException reverseEx = assertThrows(IllegalStateException.class, reverse::init);
        assertTrue(reverseEx.getMessage().contains(CommandType.CHAT_SEND.name()));
        assertTrue(reverseEx.getMessage().contains(FirstChatSendHandler.class.getName()));
        assertTrue(reverseEx.getMessage().contains(SecondChatSendHandler.class.getName()));
    }

    private static final class FirstChatSendHandler implements MessageHandler {
        @Override
        public HandleResult handle(UserConnection connection, ClientEnvelope envelope) {
            return HandleResult.success();
        }

        @Override
        public CommandType getSupportedCommand() {
            return CommandType.CHAT_SEND;
        }
    }

    private static final class SecondChatSendHandler implements MessageHandler {
        @Override
        public HandleResult handle(UserConnection connection, ClientEnvelope envelope) {
            return HandleResult.success();
        }

        @Override
        public CommandType getSupportedCommand() {
            return CommandType.CHAT_SEND;
        }
    }
}
