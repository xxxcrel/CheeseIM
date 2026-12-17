package com.cheeseocean.im.postdesk.model.request;

import jakarta.validation.constraints.NotBlank;
import lombok.Data;

/**
 * 群主转让请求体。
 *
 * @author xxxcrel
 */
@Data
public class TransferGroupOwnerRequest {

    @NotBlank(message = "新群主用户 ID 不能为空")
    private String newOwnerUserId;
}
