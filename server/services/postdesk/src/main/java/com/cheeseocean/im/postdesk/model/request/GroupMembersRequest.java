package com.cheeseocean.im.postdesk.model.request;

import jakarta.validation.constraints.NotEmpty;
import lombok.Data;

import java.util.List;

/**
 * 群成员批量操作（邀请 / 移除）请求体。
 *
 * @author xxxcrel
 */
@Data
public class GroupMembersRequest {

    @NotEmpty(message = "成员列表不能为空")
    private List<String> userIds;
}
