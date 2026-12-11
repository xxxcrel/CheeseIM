package com.cheeseocean.im.common.api.dto.user;

import lombok.Data;

import java.io.Serial;
import java.io.Serializable;

/**
 * 用户注册请求。
 * 由管理员接口或服务内部批量调用。
 *
 * @author xxxcrel
 */
@Data
public class RegisterUserRequest implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    /** 用户 ID，不能为空且不能包含冒号 */
    private String userId;

    /** 昵称 */
    private String nickname;

    /** 头像 URL */
    private String faceUrl;

    /** 扩展字段（JSON 字符串） */
    private String ex;

    /**
     * 管理员级别，普通注册传 0。
     * 通知账号注册传对应级别 code。
     */
    private int appManagerLevel;
}
