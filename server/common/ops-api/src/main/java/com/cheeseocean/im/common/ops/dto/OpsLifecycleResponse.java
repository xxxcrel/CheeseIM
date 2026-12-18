package com.cheeseocean.im.common.ops.dto;

import lombok.Data;

import java.io.Serializable;

/**
 * 节点生命周期切换响应。
 *
 * @author xxxcrel
 */
@Data
public class OpsLifecycleResponse implements Serializable {

    private static final long serialVersionUID = 1L;

    private String nodeId;
    private String lifecycleState;
    private boolean readinessUp;
    private int deadlineSeconds;
}
