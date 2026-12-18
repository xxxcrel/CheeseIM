package com.cheeseocean.im.common.ops.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import lombok.Data;

import java.io.Serializable;

/**
 * 节点临时日志调级请求（{@code PUT /ops/log-level}），强制携带自动回滚 TTL。
 *
 * @author xxxcrel
 */
@Data
public class OpsLogLevelRequest implements Serializable {

    private static final long serialVersionUID = 1L;

    @NotBlank
    private String loggerName;

    @NotBlank
    private String level;

    @Min(60)
    @Max(3600)
    private int ttlSeconds = 600;

    private String reason;
}
