package com.cheeseocean.im.postdesk.model.request;

import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * 修改本人在群内群昵称的请求体。
 *
 * @author xxxcrel
 */
@Data
public class UpdateGroupNicknameRequest {

    @Size(max = 64, message = "群昵称长度不能超过 64")
    private String nickname;
}
