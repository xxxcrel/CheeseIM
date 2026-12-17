package com.cheeseocean.im.postdesk.model.request;

import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * 更新群资料请求体（仅群主或管理员可调用，null 字段不修改）。
 *
 * @author xxxcrel
 */
@Data
public class UpdateGroupRequest {

    @Size(max = 64, message = "群名称长度不能超过 64")
    private String groupName;

    @Size(max = 512, message = "群公告长度不能超过 512")
    private String notification;

    @Size(max = 256, message = "群简介长度不能超过 256")
    private String introduction;

    @Size(max = 512, message = "群头像地址过长")
    private String avatarUrl;
}
