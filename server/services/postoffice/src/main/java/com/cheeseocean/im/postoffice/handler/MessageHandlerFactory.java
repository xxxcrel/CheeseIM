package com.cheeseocean.im.postoffice.handler;

import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import org.slf4j.Logger;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 客户端命令处理器注册表，按 {@link CommandType} 路由到对应 {@link MessageHandler}。
 *
 * @author xxxcrel
 */
@Component
public class MessageHandlerFactory {

    private static final Logger logger = CommonLoggers.POSTOFFICE;

    private final List<MessageHandler> messageHandlers;

    private final Map<CommandType, MessageHandler> handlerMap = new EnumMap<>(CommandType.class);

    public MessageHandlerFactory(List<MessageHandler> messageHandlers) {
        this.messageHandlers = messageHandlers;
    }

    @PostConstruct
    public void init() {
        for (MessageHandler handler : messageHandlers) {
            CommandType commandType = handler.getSupportedCommand();
            if (commandType == null) {
                logger.debug("Skipping message handler without command binding: {}", handler.getClass().getSimpleName());
                continue;
            }
            handlerMap.put(commandType, handler);

            logger.info("Registered command handler: {} -> {}",
                    commandType,
                    handler.getClass().getSimpleName());
        }

        logger.info("MessageHandlerFactory initialized with {} handlers", handlerMap.size());
    }

    public MessageHandler getHandler(CommandType commandType) {
        return handlerMap.get(commandType);
    }

    public boolean isSupported(CommandType commandType) {
        return handlerMap.containsKey(commandType);
    }

    public Set<CommandType> getSupportedCommands() {
        return handlerMap.keySet();
    }

    public int getHandlerCount() {
        return handlerMap.size();
    }
}
