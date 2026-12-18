package com.cheeseocean.im.common.ops.dto;

import lombok.Data;

import java.util.List;

/**
 * 过滤规则编译下发快照 DTO。
 *
 * @author xxxcrel
 */
@Data
public class OpsFilterSnapshotDTO {

    private long version;
    private long updatedAtMs;
    private List<OpsFilterRuleDTO> rules;
}
