package com.cheeseocean.im.common.core.queue;

/**
 * 队列事件生产者统一接口。
 *
 * @author xxxcrel
 */
public interface QueueProducer<T> {

    /**
     * 按分区 key 发布队列事件。
     */
    void publish(String key, T data);
}
