package com.cheeseocean.im.common.ops.dto;

import lombok.Data;

import java.io.Serializable;

/**
 * 控制台节点目录与状态视图（含管理地址与探测状态）。
 *
 * @author xxxcrel
 */
@Data
public class OpsNodeViewDTO implements Serializable {

    private static final long serialVersionUID = 1L;

    private String nodeId;
    private String module;
    private String applicationName;
    private String clusterId;
    private String managementHost;
    private int managementPort;
    private String discoverySource;
    private boolean reachable;
    private String probeError;
    private OpsNodeInfoDTO info;
}
