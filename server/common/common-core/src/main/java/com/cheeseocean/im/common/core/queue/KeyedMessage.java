package com.cheeseocean.im.common.core.queue;

/**
 * 携带分区键的队列消息封装。
 *
 * @author xxxcrel
 */
public record KeyedMessage<T>(String key, T payload) {
}
