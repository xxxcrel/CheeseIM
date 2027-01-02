package com.cheeseocean.im.postdesk.model.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * 用户自助创建个人 Agent Bot 请求。
 *
 * @author xxxcrel
 */
@Data
public class CreateBotRequest {

    @NotBlank(message = "displayName must not be blank")
    @Size(max = 64, message = "displayName length must be <= 64")
    private String displayName;

    @Size(max = 32, message = "iconPreset length must be <= 32")
    private String iconPreset;

    /** 可选 Token 有效期（秒），未传默认 30 天。 */
    private Long ttlSeconds;
}
