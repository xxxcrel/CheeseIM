package com.cheeseocean.im.common.core.queue;

/**
 * 队列订阅句柄，用于停止消费并释放资源。
 *
 * @author xxxcrel
 */
@FunctionalInterface
public interface Subscription {

    void unsubscribe();
}
