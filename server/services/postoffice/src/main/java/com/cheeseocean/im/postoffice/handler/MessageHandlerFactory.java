package com.cheeseocean.im.postoffice.handler;

import com.cheeseocean.im.common.api.enums.CommandType;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.springframework.stereotype.Component;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * 客户端命令处理器注册表，按 {@link CommandType} 路由到对应 {@link MessageHandler}。
 *
 * @author xxxcrel
 */
@Component
@RequiredArgsConstructor
public class MessageHandlerFactory {

    private static final Logger log = CommonLoggers.POSTOFFICE;

    private final List<MessageHandler> messageHandlers;

    private final Map<CommandType, MessageHandler> handlerMap = new EnumMap<>(CommandType.class);

    @PostConstruct
    public void init() {
        for (MessageHandler handler : messageHandlers) {
            CommandType commandType = handler.getSupportedCommand();
            if (commandType == null) {
                log.debug("event=message_handler_skipped handler={}", handler.getClass().getSimpleName());
                continue;
            }
            handlerMap.put(commandType, handler);

            log.info("event=command_handler_registered command={} handler={}",
                    commandType,
                    handler.getClass().getSimpleName());
        }

        log.info("event=message_handler_factory_initialized count={}", handlerMap.size());
    }

    public MessageHandler getHandler(CommandType commandType) {
        return handlerMap.get(commandType);
    }

    public boolean isSupported(CommandType commandType) {
        return handlerMap.containsKey(commandType);
    }
}
