package com.cheeseocean.im.common.ops.dto;

import lombok.Data;

import java.io.Serializable;
import java.util.List;
import java.util.Map;

/**
 * 节点运行态信息快照（{@code GET /ops/node} 返回模型）。
 *
 * @author xxxcrel
 */
@Data
public class OpsNodeInfoDTO implements Serializable {

    private static final long serialVersionUID = 1L;

    private String nodeId;
    private String module;
    private String applicationName;
    private String clusterId;
    private String version;
    private String gitSha;
    private long startedAtMs;
    private String lifecycleState;
    private boolean readinessUp;
    private long runtimeConfigVersion;
    private long filterRuleVersion;
    private long activeConnections;
    private long onlineUsers;
    private Map<String, String> activeLogOverrides;
    private List<OpsListeningPortDTO> listeningPorts;
}
