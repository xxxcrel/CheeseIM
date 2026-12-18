package com.cheeseocean.im.common.ops.dto;

import lombok.Data;

/**
 * 节点本地内容过滤引擎运行状态。
 *
 * @author xxxcrel
 */
@Data
public class OpsFilterStatusDTO {

    private boolean enabled;
    private long activeVersion;
    private int keywordRuleCount;
    private int regexRuleCount;
    private int markQueueSize;
    private long markDroppedTotal;
}
