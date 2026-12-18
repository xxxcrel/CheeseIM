package com.cheeseocean.im.common.ops.dto;

import lombok.Data;

import java.util.Map;

/**
 * 动态配置下发/更新请求。
 *
 * @author xxxcrel
 */
@Data
public class OpsRuntimeConfigUpdateRequest {

    private long version;
    private Map<String, Object> values;
    private String reason;
}
