package com.cheeseocean.im.common.core.queue;

import com.cheeseocean.im.common.core.ops.OpsConstants;

import java.time.Duration;

/**
 * 队列订阅句柄，支持停止消费、暂停/恢复拉取以及在途批次计数与排空等待。
 *
 * <p>保留 {@link #unsubscribe()} 作为唯一抽象方法以兼容函数式/测试用订阅实现；
 * 具备消费控制能力的队列适配器（Kafka / Chronicle）应覆写默认方法提供真实控制语义。</p>
 *
 * @author xxxcrel
 */
@FunctionalInterface
public interface Subscription {

    /** 未命名订阅的默认标识。 */
    String DEFAULT_LISTENER_ID = "anonymous";

    /**
     * 取消订阅并停止底层消费容器；重复调用应保持幂等。
     */
    void unsubscribe();

    /**
     * 返回进程内唯一监听器标识（通常取 {@code @QueueListener.group}）。
     */
    default String listenerId() {
        return DEFAULT_LISTENER_ID;
    }

    /**
     * 返回当前订阅绑定的队列 Topic 名称。
     */
    default String topic() {
        return "";
    }

    /**
     * 返回底层队列后端标识（如 {@code kafka}、{@code chronicle}）。
     */
    default String backend() {
        return OpsConstants.TAG_UNKNOWN;
    }

    /**
     * 是否支持在线暂停/恢复拉取。
     */
    default boolean supportsPause() {
        return false;
    }

    /**
     * 暂停拉取新消息批次；Kafka 实现须保持心跳存活且不退出消费组、不触发分区重平衡，重复调用幂等。
     */
    default void pause() {
        throw new UnsupportedOperationException("pause is not supported by this subscription");
    }

    /**
     * 恢复拉取消息批次；重复调用幂等。
     */
    default void resume() {
        throw new UnsupportedOperationException("resume is not supported by this subscription");
    }

    /**
     * 当前订阅是否处于暂停拉取状态。
     */
    default boolean isPaused() {
        return false;
    }

    /**
     * 当前正在执行消费回调的在途消息/批次数量。
     */
    default int inFlight() {
        return 0;
    }

    /**
     * 阻塞等待当前在途消费回调归零，用于优雅排空期间确保已拉取批次完整落盘并提交位点。
     *
     * @param timeout 最长等待时长
     * @return {@code true} 表示在超时前全部在途任务已归零，{@code false} 表示超时或被中断
     */
    default boolean awaitInFlight(Duration timeout) {
        return true;
    }
}
