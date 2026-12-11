package com.cheeseocean.im.apiserver.model.response;

import lombok.Data;

/**
 * 用户公开基础资料 HTTP 响应模型，用于展示当前账号与会话/群成员昵称头像。
 *
 * @author xxxcrel
 */
@Data
public class UserProfileResponse {
    private String userId;
    private String nickname;
    private String avatarUrl;
}
