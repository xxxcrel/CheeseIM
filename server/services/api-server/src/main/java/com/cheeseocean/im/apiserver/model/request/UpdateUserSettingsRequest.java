package com.cheeseocean.im.apiserver.model.request;

import jakarta.validation.constraints.NotNull;
import lombok.Data;

/**
 * 更新用户接收偏好配置请求参数。
 *
 * @author xxxcrel
 */
@Data
public class UpdateUserSettingsRequest {
    @NotNull
    private Integer receiveOpt;
}
