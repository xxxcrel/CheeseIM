package com.cheeseocean.im.postdesk.model.request;

import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * 当前登录用户自助更新基础资料（昵称、头像）请求体，字段为 null 表示不修改。
 *
 * @author xxxcrel
 */
@Data
public class UpdateUserProfileRequest {

    @Size(max = 64, message = "昵称长度不能超过 64")
    private String nickname;

    @Size(max = 512, message = "头像地址长度不能超过 512")
    private String avatarUrl;
}
