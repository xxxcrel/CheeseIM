package com.cheeseocean.im.common.ops.dto;

import lombok.Data;

/**
 * 动态配置版本历史视图 DTO。
 *
 * @author xxxcrel
 */
@Data
public class OpsRuntimeConfigVersionDTO {

    private String moduleKey;
    private long version;
    private String snapshotJson;
    private int publishStatus;
    private String operatorName;
    private String reason;
    private long createdAt;
    private Long publishedAt;
}
