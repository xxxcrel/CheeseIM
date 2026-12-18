package com.cheeseocean.im.common.ops.dto;

import lombok.Data;

/**
 * 消息内容过滤规则 DTO（用于控制面管理与快照下发）。
 *
 * @author xxxcrel
 */
@Data
public class OpsFilterRuleDTO {

    private Long ruleId;
    private String ruleName;
    /** 1=KEYWORD, 2=REGEX。 */
    private int ruleType;
    private String pattern;
    /** 1=BLOCK, 2=MARK。 */
    private int action;
    private boolean enabled;
    private String updatedBy;
    private long updatedAt;
}
