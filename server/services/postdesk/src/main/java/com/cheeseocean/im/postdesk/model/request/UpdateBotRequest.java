package com.cheeseocean.im.postdesk.model.request;

import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * 用户自助更新个人 Agent Bot 信息请求。
 *
 * @author xxxcrel
 */
@Data
public class UpdateBotRequest {

    @Size(max = 64, message = "displayName length must be <= 64")
    private String displayName;

    @Size(max = 32, message = "iconPreset length must be <= 32")
    private String iconPreset;

    /** 可选状态：active 或 paused。 */
    @Size(max = 16, message = "status length must be <= 16")
    private String status;
}
