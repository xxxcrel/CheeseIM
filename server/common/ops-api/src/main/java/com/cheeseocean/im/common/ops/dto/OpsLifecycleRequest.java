package com.cheeseocean.im.common.ops.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import lombok.Data;

import java.io.Serializable;

/**
 * 节点生命周期目标态切换请求（{@code PUT /ops/lifecycle}）。
 *
 * @author xxxcrel
 */
@Data
public class OpsLifecycleRequest implements Serializable {

    private static final long serialVersionUID = 1L;

    @NotBlank
    private String targetState = "DRAINING";

    @Min(5)
    @Max(600)
    private int deadlineSeconds = 60;

    private String reason;
}
