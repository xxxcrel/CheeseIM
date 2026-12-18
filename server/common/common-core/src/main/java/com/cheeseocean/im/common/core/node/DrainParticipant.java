package com.cheeseocean.im.common.core.node;

import java.time.Duration;

/**
 * 进程内排空参与者 SPI，由各模块按需注册至 {@code LifecycleController} 统一显式编排停机顺序。
 *
 * @author xxxcrel
 */
public interface DrainParticipant {

    /** 参与者名称（用于日志与停机顺序测试断言） */
    String name();

    /** 排序权重，数值越小越先执行 */
    default int order() {
        return 100;
    }

    /**
     * Step 2：进入 {@code DRAINING} 后立即触发（如网关广播 {@code SERVER_GOAWAY}、停止新连接准入）。
     */
    default void onDrainStart(Duration deadline) {
    }

    /**
     * Step 5：在队列消费暂停且在途批次归零后，等待进程内异步 Writer / 缓存失效队列刷空。
     */
    default void awaitFlush(Duration timeout) {
    }

    /**
     * Step 7：消费位点已提交，执行最终资源收尾（如注销直推端点、关闭残余连接）。
     */
    default void onStop() {
    }
}
