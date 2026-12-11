package com.cheeseocean.im.common.core.queue;

/**
 * 队列单条消息消费回调接口。
 *
 * @author xxxcrel
 */
@FunctionalInterface
public interface QueueMessageHandler<T> {

    void handle(T message);
}
