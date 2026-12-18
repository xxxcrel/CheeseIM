package com.cheeseocean.im.common.core.node;

/**
 * 进程内只读生命周期状态查询 SPI，供 {@code postoffice} 等业务模块感知当前是否处于 {@code DRAINING}。
 *
 * @author xxxcrel
 */
public interface LifecycleStateProvider {

    NodeLifecycleState getLifecycleState();

    default boolean isDrainingOrStopping() {
        NodeLifecycleState state = getLifecycleState();
        return state == NodeLifecycleState.DRAINING || state == NodeLifecycleState.STOPPING;
    }
}
