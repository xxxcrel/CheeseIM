package com.cheeseocean.im.common.ops.dto;

import lombok.Data;

import java.io.Serializable;

/**
 * 节点临时日志调级响应。
 *
 * @author xxxcrel
 */
@Data
public class OpsLogLevelResponse implements Serializable {

    private static final long serialVersionUID = 1L;

    private String nodeId;
    private String loggerName;
    private String previousLevel;
    private String appliedLevel;
    private long expiresAtMs;
}
