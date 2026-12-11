package com.cheeseocean.im.postoffice.handler;

import com.cheeseocean.im.common.api.protocol.ClientEnvelope;
import com.cheeseocean.im.postoffice.connection.UserConnection;

import java.util.concurrent.CompletableFuture;

/**
 * 异步消息处理器扩展接口。
 *
 * <p>仅需要非阻塞外部 I/O（如 Kafka 异步发送等待 broker ACK）的命令处理器实现此接口，
 * 避免普通同步命令每次分配 {@link CompletableFuture}，并使网关仅对显式异步处理器挂接回调。</p>
 *
 * @author xxxcrel
 */
public interface AsyncMessageHandler extends MessageHandler {

    /**
     * 异步处理消息并在外部 I/O 完成后交付 {@link HandleResult}。
     */
    CompletableFuture<HandleResult> handleAsync(UserConnection connection, ClientEnvelope envelope);
}
