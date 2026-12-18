package com.cheeseocean.im.common.ops.dto;

import lombok.Data;

import java.io.Serializable;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 网关单节点或集群汇总在线连接分布（{@code GET /ops/connections/summary}）。
 *
 * @author xxxcrel
 */
@Data
public class OpsConnectionSummaryDTO implements Serializable {

    private static final long serialVersionUID = 1L;

    private String nodeId;
    private long totalConnections;
    private long onlineUsers;
    private Map<String, Long> byPlatform = new LinkedHashMap<>();
    private Map<String, Long> byTransport = new LinkedHashMap<>();
}
