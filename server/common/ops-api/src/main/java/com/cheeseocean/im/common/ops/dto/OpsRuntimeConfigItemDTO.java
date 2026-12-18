package com.cheeseocean.im.common.ops.dto;

import lombok.Data;

import java.util.List;

/**
 * 单个 {@code @RuntimeTunable} 动态配置项的 Schema 与当前运行时值。
 *
 * @author xxxcrel
 */
@Data
public class OpsRuntimeConfigItemDTO {

    private String key;
    private String module;
    private String group;
    private String groupDesc;
    private String description;
    private String valueType;
    private Object currentValue;
    private Object defaultValue;
    private boolean confirmRequired;
    private Long minValue;
    private Long maxValue;
    private List<String> allowedValues;
}
