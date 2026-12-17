package com.cheeseocean.im.postdesk.model.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.util.List;

/**
 * 客户端自助创建群聊请求体。
 *
 * @author xxxcrel
 */
@Data
public class CreateGroupRequest {

    /** 群名称 */
    @NotBlank(message = "群名称不能为空")
    @Size(max = 64, message = "群名称长度不能超过 64")
    private String groupName;

    /** 群简介（可选） */
    @Size(max = 256, message = "群简介长度不能超过 256")
    private String introduction;

    /** 群头像 URL 或 media: 引用（可选） */
    @Size(max = 512, message = "群头像地址过长")
    private String avatarUrl;

    /** 初始邀请成员 ID 列表（创建人自动作为群主加入） */
    private List<String> memberUserIds;
}
