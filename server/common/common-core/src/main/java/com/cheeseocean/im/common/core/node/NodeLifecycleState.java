package com.cheeseocean.im.common.core.node;

/**
 * 节点本地生命周期状态枚举。
 *
 * <p>展示/本地枚举，不作为持久化或 wire code；仅表达当前 JVM 进程的启停阶段。</p>
 *
 * @author xxxcrel
 */
public enum NodeLifecycleState {

    STARTING("启动中"),
    SERVING("服务中"),
    DRAINING("排空中"),
    STOPPING("停止中");

    private final String desc;

    NodeLifecycleState(String desc) {
        this.desc = desc;
    }

    public String getDesc() {
        return desc;
    }
}
