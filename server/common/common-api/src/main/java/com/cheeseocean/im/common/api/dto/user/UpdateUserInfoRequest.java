package com.cheeseocean.im.common.api.dto.user;

import lombok.Data;

import java.io.Serial;
import java.io.Serializable;

/**
 * 用户信息更新请求。
 * 所有字段均为可选，null 表示不修改该字段（可选字段更新语义）。
 *
 * @author xxxcrel
 */
@Data
public class UpdateUserInfoRequest implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    /** 新昵称，null 表示不修改 */
    private String nickname;

    /** 新头像 URL，null 表示不修改 */
    private String faceUrl;

    /** 扩展字段，null 表示不修改 */
    private String ex;
}
