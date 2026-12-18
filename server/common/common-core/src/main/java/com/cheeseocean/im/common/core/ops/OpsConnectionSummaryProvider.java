package com.cheeseocean.im.common.core.ops;

import java.util.Map;

/**
 * 网关在线连接统计只读 SPI，由 {@code postoffice} 实现，供 {@code ops-agent} 暴露本节点内存聚合结果。
 *
 * @author xxxcrel
 */
public interface OpsConnectionSummaryProvider {

    /**
     * 获取当前节点内存中的实时连接与平台分布快照，禁止访问远端 Redis。
     */
    ConnectionSummarySnapshot capture();

    record ConnectionSummarySnapshot(
            long totalConnections,
            long onlineUsers,
            Map<String, Long> byPlatform,
            Map<String, Long> byTransport) {
    }
}
