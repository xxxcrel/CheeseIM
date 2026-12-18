package com.cheeseocean.im.common.core.queue;

import java.time.Duration;
import java.util.List;

/**
 * 进程内 {@code @QueueListener} 消费控制门面，由 {@code QueueListenerBeanPostProcessor} 直接实现。
 *
 * @author xxxcrel
 */
public interface QueueListenerControl {

    /**
     * 列出本进程全部已注册队列监听器的运行状态快照。
     */
    List<ListenerSnapshot> list();

    /**
     * 暂停指定 {@code listenerId}（不退出消费组、不触发分区重平衡）。
     */
    ListenerSnapshot pause(String listenerId);

    /**
     * 恢复指定 {@code listenerId} 拉取。
     */
    ListenerSnapshot resume(String listenerId);

    /**
     * 暂停本进程全部支持暂停的队列监听器。
     */
    void pauseAll();

    /**
     * 等待本进程全部队列监听器的在途批次处理完毕。
     */
    boolean awaitAllInFlight(Duration timeout);

    /**
     * 停止全部监听器并同步提交最终位点。
     */
    void stopAll();

    /**
     * 单个队列监听器的运行状态快照。
     *
     * @param listenerId    进程内唯一监听器标识
     * @param topic         订阅的队列 Topic 名称
     * @param backend       底层队列后端类型（如 {@code kafka}、{@code chronicle}）
     * @param supportsPause 是否支持在线暂停/恢复
     * @param paused        当前是否已暂停拉取
     * @param inFlight      当前正在处理中的在途任务数
     */
    record ListenerSnapshot(
            String listenerId,
            String topic,
            String backend,
            boolean supportsPause,
            boolean paused,
            int inFlight) {
    }
}
