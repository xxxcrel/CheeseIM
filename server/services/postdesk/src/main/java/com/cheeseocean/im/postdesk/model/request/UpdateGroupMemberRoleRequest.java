package com.cheeseocean.im.postdesk.model.request;

import jakarta.validation.constraints.NotNull;
import lombok.Data;

/**
 * 修改群成员角色请求体（1=普通成员，3=管理员）。
 *
 * @author xxxcrel
 */
@Data
public class UpdateGroupMemberRoleRequest {

    @NotNull(message = "角色等级不能为空")
    private Integer roleLevel;
}
